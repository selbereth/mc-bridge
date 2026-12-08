package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;

import it.unimi.dsi.fastutil.objects.Object2LongMap;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the server answers. Nothing here changes the world, a network or a crafting job, and no command
 * is run. By default every player may read everything; the server config can limit non-ops. The only
 * writes are the file operations in ServerEditor and the mod upload in ModUpload, and the only other
 * action is the restart. All of these are off by default and for ops only. Must only be called on the server thread.
 */
final class ServerApi {
    private static final long MIN_GAP_MS = 500;
    private static final int MAX_DATA_CHARS = 60_000;
    private static final int MAX_REGION_VOLUME = 4096;
    private static final int MAX_REGION_ENTITIES = 200;
    private static final Map<UUID, Long> LAST_REQUEST = new HashMap<>();

    private ServerApi() {}

    static JsonObject handle(ServerPlayer player, String op, JsonObject args) {
        boolean isOp = player.hasPermissions(BridgeConfig.OP_LEVEL.get());
        if (op.equals("status")) {
            return status(isOp, mayEditFiles(player), mayUploadMods(player), mayRestart(player));
        }
        if (op.equals("restart")) return restart(player);
        checkAccess(player, isOp);
        return switch (op) {
            case "ae2" -> ae2(player, isOp, args);
            case "block" -> block(player, isOp, args);
            case "region" -> region(player, isOp, args);
            case "entities" -> entities(player, isOp, args);
            case "performance" -> performance(player);
            default -> throw new IllegalArgumentException("unknown operation");
        };
    }

    /** True for operations that use server files; those run off the server thread. */
    static boolean isFileOp(String op) {
        return op.equals("log") || op.equals("crash_list") || op.equals("crash_read") || isEditorOp(op)
                || isUploadOp(op);
    }

    /** True for the steps of putting a jar in the server's mods folder. */
    static boolean isUploadOp(String op) {
        return op.equals("upload_begin") || op.equals("upload_chunk") || op.equals("upload_finish")
                || op.equals("upload_abort");
    }

    /** Always level 4: a mod can do anything on the server. */
    static boolean mayUploadMods(ServerPlayer player) {
        return BridgeConfig.ENABLED.get() && BridgeConfig.MOD_UPLOAD.get() && player.hasPermissions(4);
    }

    private static boolean mayRestart(ServerPlayer player) {
        return BridgeConfig.ENABLED.get() && player.server.isDedicatedServer()
                && player.hasPermissions(4);
    }

    /** Only checks and answers: the caller stops the server once the reply is on its way. */
    private static JsonObject restart(ServerPlayer player) {
        if (!BridgeConfig.ENABLED.get()) throw new IllegalArgumentException("MC Bridge is switched off on this server");
        if (!player.server.isDedicatedServer()) {
            throw new IllegalArgumentException("only a dedicated server can be restarted");
        }
        if (!player.hasPermissions(4)) throw new IllegalArgumentException("restart needs permission level 4");
        if (ModUpload.busy()) throw new IllegalArgumentException("a mod upload is running: wait until it ends");
        if (RestartCountdown.pending()) throw new IllegalArgumentException("a restart is already counting down");
        boolean others = player.server.getPlayerList().getPlayers().stream()
                .anyMatch(p -> !p.getUUID().equals(player.getUUID()));
        JsonObject o = new JsonObject();
        o.addProperty("restarting", true);
        o.addProperty("countdown_seconds", others ? RestartCountdown.SECONDS : 0);
        o.addProperty("note", (others
                ? "Other players are on: they are warned in chat, and the server saves and stops in 1 minute. "
                : "The server is saving and stopping. ")
                + "It comes back only if its host starts it again. "
                + "Players are disconnected: wait a few minutes, then rejoin.");
        return o;
    }

    /** True for the op-only operations on any file in the server folder. */
    static boolean isEditorOp(String op) {
        return op.equals("file_list") || op.equals("file_read") || op.equals("file_edit") || op.equals("file_write")
                || op.equals("file_delete");
    }

    private static boolean mayEditFiles(ServerPlayer player) {
        return BridgeConfig.ENABLED.get() && BridgeConfig.FILE_ACCESS.get()
                && player.hasPermissions(Math.max(BridgeConfig.OP_LEVEL.get(), BridgeConfig.FILE_ACCESS_LEVEL.get()));
    }

    /** Permission check for file operations. */
    static void checkFileAccess(ServerPlayer player, String op) {
        if (isUploadOp(op)) {
            // No rate limit: one upload is thousands of requests.
            if (!BridgeConfig.ENABLED.get()) throw new IllegalArgumentException("MC Bridge is switched off on this server");
            if (!BridgeConfig.MOD_UPLOAD.get()) {
                throw new IllegalArgumentException("mod upload is switched off on this server (modUpload in "
                        + "mcbridge-server.toml)");
            }
            if (!mayUploadMods(player)) {
                throw new IllegalArgumentException("mod upload needs permission level 4");
            }
            // The server would stop in the middle of it.
            if (op.equals("upload_begin") && RestartCountdown.pending()) {
                throw new IllegalArgumentException("a restart is counting down: upload after it");
            }
            return;
        }
        if (isEditorOp(op)) {
            if (!BridgeConfig.ENABLED.get()) throw new IllegalArgumentException("MC Bridge is switched off on this server");
            if (!BridgeConfig.FILE_ACCESS.get()) {
                throw new IllegalArgumentException("file access is switched off on this server (fileAccess in "
                        + "mcbridge-server.toml)");
            }
            if (!mayEditFiles(player)) {
                throw new IllegalArgumentException("your permission level is too low for file access on this server");
            }
            checkAccess(player, true);
            return;
        }
        boolean isOp = player.hasPermissions(BridgeConfig.OP_LEVEL.get());
        if (!isOp && !BridgeConfig.NON_OP_LOGS.get()) {
            throw new IllegalArgumentException("only ops may read logs and crash reports on this server");
        }
        checkAccess(player, isOp);
    }

    /** One block: state for anyone allowed to read it, saved block entity data for ops by default. */
    private static JsonObject block(ServerPlayer player, boolean isOp, JsonObject args) {
        BlockPos pos = new BlockPos(requiredInt(args, "x"), requiredInt(args, "y"), requiredInt(args, "z"));
        ServerLevel level = level(player, isOp, args);
        checkReach(player, isOp, level, pos);
        checkLoaded(level, pos);

        BlockState state = level.getBlockState(pos);
        JsonObject o = new JsonObject();
        o.addProperty("dimension", level.dimension().location().toString());
        o.addProperty("pos", pos.toShortString());
        o.addProperty("block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        JsonObject properties = new JsonObject();
        state.getValues().forEach((p, v) -> properties.addProperty(p.getName(), String.valueOf(v)));
        o.add("properties", properties);
        o.addProperty("redstone_signal", level.getBestNeighborSignal(pos));
        o.addProperty("entity_ticking", level.isPositionEntityTicking(pos));

        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return o;
        o.addProperty("block_entity", String.valueOf(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType())));
        if (!isOp && !BridgeConfig.NON_OP_BLOCK_DATA.get()) {
            o.addProperty("data_note", "Only ops may read block entity data on this server.");
            return o;
        }
        CompoundTag tag = be.saveWithFullMetadata();
        JsonArray keys = new JsonArray();
        tag.getAllKeys().stream().sorted().forEach(keys::add);
        o.add("data_keys", keys);

        String path = string(args, "path");
        String snbt;
        if (path == null || path.isBlank()) {
            snbt = tag.toString();
        } else {
            try {
                snbt = NbtPathArgument.nbtPath().parse(new StringReader(path.trim())).get(tag).toString();
            } catch (CommandSyntaxException e) {
                throw new IllegalArgumentException("nothing at that data path: " + e.getMessage());
            }
        }
        int offset = optionalInt(args, "offset", 0, 0, snbt.length());
        int end = Math.min(snbt.length(), offset + MAX_DATA_CHARS);
        o.addProperty("data_total_chars", snbt.length());
        o.addProperty("data_offset", offset);
        o.addProperty("data_truncated", end < snbt.length());
        o.addProperty("data", snbt.substring(offset, end));
        return o;
    }

    /** Block counts and block entities in a box. Unloaded chunks are skipped. */
    private static JsonObject region(ServerPlayer player, boolean isOp, JsonObject args) {
        BlockPos a = new BlockPos(requiredInt(args, "x1"), requiredInt(args, "y1"), requiredInt(args, "z1"));
        BlockPos b = new BlockPos(requiredInt(args, "x2"), requiredInt(args, "y2"), requiredInt(args, "z2"));
        BoundingBox box = BoundingBox.fromCorners(a, b);
        // Spans in long: getXSpan() is an int and goes negative for a box wider than 2^31,
        // which passed this check and let BlockPos.betweenClosed walk up to ~2^31 positions.
        long xSpan = (long) box.maxX() - box.minX() + 1;
        long ySpan = (long) box.maxY() - box.minY() + 1;
        long zSpan = (long) box.maxZ() - box.minZ() + 1;
        if (xSpan > MAX_REGION_VOLUME || ySpan > MAX_REGION_VOLUME
                || zSpan > MAX_REGION_VOLUME || xSpan * ySpan * zSpan > MAX_REGION_VOLUME) {
            throw new IllegalArgumentException("region too large: max " + MAX_REGION_VOLUME + " blocks");
        }
        ServerLevel level = level(player, isOp, args);
        // Both ends of every axis must be in reach, so the whole box is.
        for (BlockPos corner : new BlockPos[] {
                new BlockPos(box.minX(), box.minY(), box.minZ()), new BlockPos(box.maxX(), box.maxY(), box.maxZ())}) {
            checkReach(player, isOp, level, corner);
        }

        Map<String, Integer> counts = new java.util.TreeMap<>();
        JsonArray entities = new JsonArray();
        int unloaded = 0;
        boolean truncated = false;
        // Own loop with long counters, not BlockPos.betweenClosed: mods replace that iterator
        // (Collections of Optimizations 5.4 uses ++x > maxX, which never ends at Integer.MAX_VALUE).
        BlockPos.MutableBlockPos p = new BlockPos.MutableBlockPos();
        for (long x = box.minX(); x <= box.maxX(); x++) {
            for (long y = box.minY(); y <= box.maxY(); y++) {
                for (long z = box.minZ(); z <= box.maxZ(); z++) {
                    p.set((int) x, (int) y, (int) z);
                    if (level.isOutsideBuildHeight(p) || !level.hasChunk(p.getX() >> 4, p.getZ() >> 4)) {
                        unloaded++;
                        continue;
                    }
                    BlockState state = level.getBlockState(p);
                    if (state.isAir()) continue;
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    counts.merge(id, 1, Integer::sum);
                    if (level.getBlockEntity(p) != null) {
                        if (entities.size() < MAX_REGION_ENTITIES) entities.add(id + " at " + p.toShortString());
                        else truncated = true;
                    }
                }
            }
        }
        JsonObject o = new JsonObject();
        o.addProperty("dimension", level.dimension().location().toString());
        JsonObject c = new JsonObject();
        counts.forEach(c::addProperty);
        o.add("block_counts", c);
        o.add("block_entities", entities);
        o.addProperty("block_entities_truncated", truncated);
        o.addProperty("unloaded_positions", unloaded);
        return o;
    }

    /** Loaded entities in one dimension. Their saved data follows the same setting as block data. */
    private static JsonObject entities(ServerPlayer player, boolean isOp, JsonObject args) {
        ServerLevel level = level(player, isOp, args);
        if (!isOp && BridgeConfig.NON_OP_RANGE.get() > 0) {
            throw new IllegalArgumentException("this server limits non-ops to nearby blocks, so entity search is for ops");
        }
        JsonObject o = Probe.entities(level.getAllEntities(), args, isOp || BridgeConfig.NON_OP_BLOCK_DATA.get());
        o.addProperty("dimension", level.dimension().location().toString());
        return o;
    }

    /** Tick time overall and per dimension, with what each dimension has loaded. */
    private static JsonObject performance(ServerPlayer player) {
        MinecraftServer server = player.server;
        JsonObject o = new JsonObject();
        addTickTimes(o, server.tickTimes);
        o.addProperty("players", server.getPlayerCount());
        o.add("memory", Probe.memory());
        List<JsonObject> dimensions = new ArrayList<>();
        for (ServerLevel level : server.getAllLevels()) {
            JsonObject d = new JsonObject();
            d.addProperty("dimension", level.dimension().location().toString());
            long[] times = server.getTickTime(level.dimension());
            if (times != null) addTickTimes(d, times);
            d.addProperty("loaded_chunks", level.getChunkSource().getLoadedChunksCount());
            d.addProperty("forced_chunks", level.getForcedChunks().size());
            Map<String, Integer> types = new HashMap<>();
            int count = 0;
            for (Entity e : level.getAllEntities()) {
                count++;
                types.merge(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString(), 1, Integer::sum);
            }
            d.addProperty("entities", count);
            JsonObject top = new JsonObject();
            types.entrySet().stream()
                    .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                    .limit(8)
                    .forEach(t -> top.addProperty(t.getKey(), t.getValue()));
            d.add("most_common_entities", top);
            dimensions.add(d);
        }
        // Slowest dimension first.
        dimensions.sort(Comparator.comparingDouble(
                (JsonObject d) -> d.has("mean_tick_ms") ? d.get("mean_tick_ms").getAsDouble() : 0).reversed());
        JsonArray list = new JsonArray();
        dimensions.forEach(list::add);
        o.add("dimensions", list);
        return o;
    }

    /** Mean and worst of the recent ticks. A server keeps up while a tick takes under 50 ms. */
    private static void addTickTimes(JsonObject o, long[] nanos) {
        long total = 0;
        long worst = 0;
        for (long n : nanos) {
            total += n;
            worst = Math.max(worst, n);
        }
        double mean = nanos.length == 0 ? 0 : total / 1e6 / nanos.length;
        o.addProperty("mean_tick_ms", Math.round(mean * 100) / 100.0);
        o.addProperty("worst_tick_ms", Math.round(worst / 1e4) / 100.0);
        o.addProperty("tps_estimate", Math.round(Math.min(20.0, mean > 0 ? 1000 / mean : 20.0) * 10) / 10.0);
    }

    /** Applies the server's range limit for non-ops, if it set one. */
    private static void checkReach(ServerPlayer player, boolean isOp, ServerLevel level, BlockPos pos) {
        double range = BridgeConfig.NON_OP_RANGE.get();
        if (isOp || range == 0) return;
        if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > range * range) {
            throw new IllegalArgumentException("too far away: non-ops must be within " + (int) range + " blocks");
        }
        if (!level.mayInteract(player, pos)) throw new IllegalArgumentException("you may not interact with that block");
    }

    /** Never load or generate a chunk for a read. */
    private static void checkLoaded(ServerLevel level, BlockPos pos) {
        if (level.isOutsideBuildHeight(pos)) throw new IllegalArgumentException("outside the build height");
        if (!level.hasChunk(pos.getX() >> 4, pos.getZ() >> 4)) {
            throw new IllegalArgumentException("that chunk is not loaded");
        }
    }

    private static JsonObject status(boolean isOp, boolean canEdit, boolean canUpload, boolean canRestart) {
        JsonObject o = new JsonObject();
        o.addProperty("version", McBridge.VERSION);
        o.addProperty("enabled", BridgeConfig.ENABLED.get());
        o.addProperty("you_are_op", isOp);
        o.addProperty("you_can_read", BridgeConfig.ENABLED.get() && (isOp || BridgeConfig.ALLOW_NON_OPS.get()));
        if (!isOp && BridgeConfig.NON_OP_RANGE.get() > 0) {
            o.addProperty("range_limit_blocks", BridgeConfig.NON_OP_RANGE.get());
        }
        o.addProperty("you_can_read_logs",
                BridgeConfig.ENABLED.get() && (isOp || (BridgeConfig.ALLOW_NON_OPS.get() && BridgeConfig.NON_OP_LOGS.get())));
        o.addProperty("you_can_read_block_data",
                BridgeConfig.ENABLED.get() && (isOp || (BridgeConfig.ALLOW_NON_OPS.get() && BridgeConfig.NON_OP_BLOCK_DATA.get())));
        o.addProperty("you_can_edit_files", canEdit);
        o.addProperty("you_can_upload_mods", canUpload);
        o.addProperty("you_can_delete_files", canEdit);
        o.addProperty("you_can_restart", canRestart);
        return o;
    }

    private static void checkAccess(ServerPlayer player, boolean isOp) {
        if (!BridgeConfig.ENABLED.get()) throw new IllegalArgumentException("MC Bridge is switched off on this server");
        if (!isOp && !BridgeConfig.ALLOW_NON_OPS.get()) {
            throw new IllegalArgumentException("only ops may read through MC Bridge on this server");
        }
        long now = System.currentTimeMillis();
        Long last = LAST_REQUEST.get(player.getUUID());
        if (last != null && now - last < MIN_GAP_MS) {
            throw new IllegalArgumentException("rate limited: wait a moment before the next request");
        }
        LAST_REQUEST.put(player.getUUID(), now);
    }

    /** Reads the AE2 network that the block at x,y,z belongs to. */
    private static JsonObject ae2(ServerPlayer player, boolean isOp, JsonObject args) {
        BlockPos pos = new BlockPos(requiredInt(args, "x"), requiredInt(args, "y"), requiredInt(args, "z"));
        ServerLevel level = level(player, isOp, args);
        checkReach(player, isOp, level, pos);
        checkLoaded(level, pos);
        Object grid = grid(level, pos);

        Ae2Reader.Query q = Ae2Reader.query(
                string(args, "section"), string(args, "filter"), string(args, "offset"), string(args, "limit"));
        String section = q.section() == null ? "network" : q.section();
        JsonObject o = new JsonObject();
        o.addProperty("dimension", level.dimension().location().toString());
        switch (section) {
            case "storage" -> o.add(section, storage(grid, q));
            case "crafting" -> o.add(section, crafting(grid, q));
            case "patterns" -> o.add(section, patterns(grid, q, level));
            case "network" -> o.add(section, network(grid, q));
            default -> throw new IllegalArgumentException("section must be storage, crafting, patterns or network");
        }
        return o;
    }

    private static ServerLevel level(ServerPlayer player, boolean isOp, JsonObject args) {
        String name = string(args, "dimension");
        ServerLevel own = player.serverLevel();
        if (name == null || name.equals(own.dimension().location().toString())) return own;
        if (!isOp && BridgeConfig.NON_OP_RANGE.get() > 0) {
            throw new IllegalArgumentException("only ops may read another dimension on this server");
        }
        ResourceLocation id = ResourceLocation.tryParse(name);
        if (id == null) throw new IllegalArgumentException("bad dimension id");
        ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, id);
        ServerLevel level = player.server.getLevel(key);
        if (level == null) throw new IllegalArgumentException("no such dimension");
        return level;
    }

    private static Object grid(ServerLevel level, BlockPos pos) {
        Class<?> host = Ae2Reader.type("appeng.api.networking.IInWorldGridNodeHost");
        if (host == null) throw new IllegalArgumentException("Applied Energistics 2 is not installed on the server");
        BlockEntity be = level.getBlockEntity(pos);
        if (host.isInstance(be)) {
            for (Direction d : Direction.values()) {
                Object node = Ae2Reader.invoke(be, "getGridNode", new Class<?>[] {Direction.class}, d);
                if (node == null) continue;
                Object grid = Ae2Reader.call(node, "getGrid");
                if (grid != null) return grid;
            }
        }
        throw new IllegalArgumentException("no AE2 network at that block; give the position of a cable or ME device");
    }

    private static JsonObject storage(Object grid, Ae2Reader.Query q) {
        Object storage = Ae2Reader.call(grid, "getStorageService");
        Object crafting = Ae2Reader.call(grid, "getCraftingService");
        Map<Object, Long> amounts = new LinkedHashMap<>();
        for (Object entry : (Iterable<?>) Ae2Reader.call(storage, "getCachedInventory")) {
            Object2LongMap.Entry<?> e = (Object2LongMap.Entry<?>) entry;
            amounts.put(e.getKey(), e.getLongValue());
        }
        // Keys that can be crafted but have nothing stored.
        Class<?> filterType = Ae2Reader.type("appeng.api.storage.AEKeyFilter");
        Object everything = Proxy.newProxyInstance(filterType.getClassLoader(), new Class<?>[] {filterType},
                (proxy, method, a) -> switch (method.getName()) {
                    case "matches" -> true;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == a[0];
                    default -> "MC Bridge key filter";
                });
        Set<?> craftable = (Set<?>) Ae2Reader.invoke(crafting, "getCraftables", new Class<?>[] {filterType}, everything);
        for (Object key : craftable) amounts.putIfAbsent(key, 0L);

        List<JsonObject> matched = new ArrayList<>();
        amounts.forEach((key, amount) -> {
            if (amount == 0 && !craftable.contains(key)) return;
            JsonObject e = Ae2Reader.key(key);
            if (!q.matches(Ae2Reader.text(e))) return;
            e.addProperty("stored", amount);
            e.addProperty("craftable", craftable.contains(key));
            matched.add(e);
        });
        matched.sort(Comparator.comparing((JsonObject e) -> e.get("id").getAsString()));
        return Ae2Reader.page(matched, q);
    }

    private static JsonObject crafting(Object grid, Ae2Reader.Query q) {
        Object service = Ae2Reader.call(grid, "getCraftingService");
        JsonArray cpus = new JsonArray();
        int index = 0;
        int idle = 0;
        for (Object cpu : (Iterable<?>) Ae2Reader.call(service, "getCpus")) {
            index++;
            Object status = Ae2Reader.call(cpu, "getJobStatus");
            if (status == null) {
                idle++;
                continue;
            }
            JsonObject c = new JsonObject();
            c.addProperty("cpu", index);
            Object name = Ae2Reader.call(cpu, "getName");
            if (name instanceof Component n) c.addProperty("name", n.getString());
            c.addProperty("storage_bytes", (Long) Ae2Reader.call(cpu, "getAvailableStorage"));
            c.addProperty("co_processors", (Integer) Ae2Reader.call(cpu, "getCoProcessors"));
            c.add("current_job", Ae2Reader.stack(Ae2Reader.call(status, "crafting")));
            c.addProperty("progress_items", (Long) Ae2Reader.call(status, "progress"));
            c.addProperty("total_items", (Long) Ae2Reader.call(status, "totalItems"));
            c.addProperty("elapsed_seconds", (Long) Ae2Reader.call(status, "elapsedTimeNanos") / 1_000_000_000L);
            if (Ae2Reader.hasField(cpu, "craftingLogic")) {
                c.add("job", jobItems(Ae2Reader.field(cpu, "craftingLogic"), c, q));
            }
            cpus.add(c);
        }
        JsonObject o = new JsonObject();
        o.addProperty("cpus_total", index);
        o.addProperty("cpus_idle", idle);
        o.add("busy_cpus", cpus);
        return o;
    }

    /** The same per-item numbers the crafting status screen shows. */
    private static JsonObject jobItems(Object logic, JsonObject cpu, Ae2Reader.Query q) {
        cpu.addProperty("cannot_store_items", (Boolean) Ae2Reader.call(logic, "isCantStoreItems"));
        Class<?> counterType = Ae2Reader.type("appeng.api.stacks.KeyCounter");
        Class<?> keyType = Ae2Reader.type("appeng.api.stacks.AEKey");
        Object counter;
        try {
            counter = counterType.getConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        Ae2Reader.invoke(logic, "getAllItems", new Class<?>[] {counterType}, counter);
        List<JsonObject> matched = new ArrayList<>();
        for (Object entry : (Iterable<?>) counter) {
            Object key = ((Object2LongMap.Entry<?>) entry).getKey();
            JsonObject e = Ae2Reader.key(key);
            if (!q.matches(Ae2Reader.text(e))) continue;
            Class<?>[] types = {keyType};
            long stored = (Long) Ae2Reader.invoke(logic, "getStored", types, key);
            long active = (Long) Ae2Reader.invoke(logic, "getWaitingFor", types, key);
            long pending = (Long) Ae2Reader.invoke(logic, "getPendingOutputs", types, key);
            if (stored == 0 && active == 0 && pending == 0) continue;
            e.addProperty("stored", stored);
            e.addProperty("crafting", active);
            e.addProperty("scheduled", pending);
            matched.add(e);
        }
        matched.sort(Comparator.comparing((JsonObject e) -> e.get("id").getAsString()));
        return Ae2Reader.page(matched, q);
    }

    /** Every pattern a pattern access terminal on this network would list. */
    private static JsonObject patterns(Object grid, Ae2Reader.Query q, ServerLevel level) {
        Class<?> container = Ae2Reader.type("appeng.helpers.patternprovider.PatternContainer");
        List<Ae2Reader.Found> found = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        long id = 0;
        for (Object node : (Iterable<?>) Ae2Reader.call(grid, "getNodes")) {
            Object owner = Ae2Reader.call(node, "getOwner");
            if (!container.isInstance(owner) || !(Boolean) Ae2Reader.call(owner, "isVisibleInTerminal")) continue;
            Object inventory = Ae2Reader.call(owner, "getTerminalPatternInventory");
            if (!seen.add(inventory)) continue;
            Object group = Ae2Reader.call(owner, "getTerminalGroup");
            String holder = ((Component) Ae2Reader.call(group, "name")).getString();
            if (owner instanceof BlockEntity be) holder += " at " + be.getBlockPos().toShortString();
            Ae2Reader.collect(found, holder, id++, 0, inventory);
        }
        JsonObject o = Ae2Reader.patterns(found, q, level);
        o.addProperty("pattern_holders", id);
        return o;
    }

    private static JsonObject network(Object grid, Ae2Reader.Query q) {
        Object energy = Ae2Reader.call(grid, "getEnergyService");
        Object pathing = Ae2Reader.call(grid, "getPathingService");
        JsonObject o = new JsonObject();
        o.addProperty("powered", (Boolean) Ae2Reader.call(energy, "isNetworkPowered"));
        o.addProperty("booting", (Boolean) Ae2Reader.call(pathing, "isNetworkBooting"));
        o.addProperty("controller_state", String.valueOf(Ae2Reader.call(pathing, "getControllerState")));
        o.addProperty("channels_used", (Integer) Ae2Reader.call(pathing, "getUsedChannels"));
        o.addProperty("average_power_injection", (Double) Ae2Reader.call(energy, "getAvgPowerInjection"));
        o.addProperty("average_power_usage", (Double) Ae2Reader.call(energy, "getAvgPowerUsage"));
        o.addProperty("stored_power", (Double) Ae2Reader.call(energy, "getStoredPower"));
        o.addProperty("max_stored_power", (Double) Ae2Reader.call(energy, "getMaxStoredPower"));

        // Count devices by what they look like, and how many of them lack a channel.
        Map<String, JsonObject> machines = new java.util.TreeMap<>();
        for (Object node : (Iterable<?>) Ae2Reader.call(grid, "getNodes")) {
            Object display = Ae2Reader.call(node, "getVisualRepresentation");
            if (display == null) continue;
            JsonObject key = Ae2Reader.key(display);
            if (!q.matches(Ae2Reader.text(key))) continue;
            JsonObject m = machines.computeIfAbsent(key.get("id").getAsString(), k -> {
                key.addProperty("count", 0);
                key.addProperty("missing_channel", 0);
                return key;
            });
            m.addProperty("count", m.get("count").getAsInt() + 1);
            if (!(Boolean) Ae2Reader.call(node, "meetsChannelRequirements")) {
                m.addProperty("missing_channel", m.get("missing_channel").getAsInt() + 1);
            }
        }
        o.add("machines", Ae2Reader.page(new ArrayList<>(machines.values()), q));
        return o;
    }

    static String string(JsonObject args, String name) {
        return args.has(name) && !args.get(name).isJsonNull() ? args.get(name).getAsString() : null;
    }

    static int optionalInt(JsonObject args, String name, int fallback, int min, int max) {
        String v = string(args, name);
        if (v == null || v.isBlank()) return fallback;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(v.trim())));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + name + " must be an integer");
        }
    }

    private static int requiredInt(JsonObject args, String name) {
        String v = string(args, name);
        if (v == null) throw new IllegalArgumentException("missing parameter: " + name);
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + name + " must be an integer");
        }
    }
}
