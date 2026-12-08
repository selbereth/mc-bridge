package dev.mcbridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.Util;
import net.minecraft.server.MinecraftServer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * The channel between the client mod and the optional server mod. Both sides accept the other not
 * having it, so a client can join any server and a server accepts clients without the mod.
 * This class is loaded on dedicated servers: it must not use client-only classes.
 */
final class BridgeNet {
    private static final String PROTOCOL = "1";
    private static final int MAX_READ_REQUEST_CHARS = 4000;
    /** File changes carry text. A packet to the server holds under 32767 bytes in all. */
    static final int MAX_REQUEST_BYTES = 32_000;
    private static final int MAX_REPLY_CHARS = 262_144;

    static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(McBridge.MODID, "main"),
            () -> PROTOCOL,
            NetworkRegistry.acceptMissingOr(PROTOCOL),
            NetworkRegistry.acceptMissingOr(PROTOCOL));

    private static final Executor UPLOADS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "mcbridge-upload-writer");
        t.setDaemon(true);
        return t;
    });

    /** Client side: requests waiting for the server's reply. */
    static final Map<Integer, CompletableFuture<String>> PENDING = new ConcurrentHashMap<>();
    static final AtomicInteger NEXT_ID = new AtomicInteger();

    record Request(int id, String op, String args) {}

    record Reply(int id, String json) {}

    private BridgeNet() {}

    static void register() {
        CHANNEL.registerMessage(0, Request.class,
                (m, buf) -> {
                    buf.writeVarInt(m.id());
                    buf.writeUtf(m.op(), 64);
                    buf.writeUtf(m.args(), MAX_REQUEST_BYTES);
                },
                (FriendlyByteBuf buf) -> new Request(buf.readVarInt(), buf.readUtf(64), buf.readUtf(MAX_REQUEST_BYTES)),
                BridgeNet::onRequest,
                Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(1, Reply.class,
                (m, buf) -> {
                    buf.writeVarInt(m.id());
                    buf.writeUtf(m.json(), MAX_REPLY_CHARS);
                },
                (FriendlyByteBuf buf) -> new Reply(buf.readVarInt(), buf.readUtf(MAX_REPLY_CHARS)),
                BridgeNet::onReply,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }

    /** Runs on the server. The sender comes from the connection, never from the packet. */
    private static void onRequest(Request m, Supplier<NetworkEvent.Context> context) {
        NetworkEvent.Context ctx = context.get();
        ctx.enqueueWork(() -> {
            ServerPlayer player = ctx.getSender();
            if (player == null) return;
            if (!ServerApi.isEditorOp(m.op()) && !ServerApi.isUploadOp(m.op()) && m.args().length() > MAX_READ_REQUEST_CHARS) {
                reply(player, m.id(), error("request too large"));
                return;
            }
            String who = player.getGameProfile().getName() + " (" + player.getUUID() + ")";
            if (ServerApi.isFileOp(m.op())) {
                // Check permission here on the server thread, then use the file off it.
                JsonObject refused = answer(() -> {
                    ServerApi.checkFileAccess(player, m.op());
                    return new JsonObject();
                });
                if (!refused.get("ok").getAsBoolean()) {
                    // Not the pieces: one refused upload would fill the log.
                    if (ServerApi.isEditorOp(m.op())
                            || ServerApi.isUploadOp(m.op()) && !m.op().equals("upload_chunk")) {
                        audit(who, m.op(), m.args(), refused);
                    }
                    reply(player, m.id(), refused);
                    return;
                }
                MinecraftServer server = player.server;
                boolean fullOp = player.hasPermissions(4);
                boolean mayChangeMods = ServerApi.mayUploadMods(player);
                String owner = player.getUUID().toString();
                // Upload pieces must be handled in the order they came.
                Executor worker = ServerApi.isUploadOp(m.op()) ? UPLOADS : Util.ioPool();
                worker.execute(() -> {
                    JsonObject out = answer(() -> {
                        JsonObject args = JsonParser.parseString(m.args()).getAsJsonObject();
                        Path root = FMLPaths.GAMEDIR.get();
                        return switch (m.op()) {
                            case "log" -> ServerFiles.log(args);
                            case "crash_list" -> ServerFiles.crashList();
                            case "crash_read" -> ServerFiles.crashRead(args);
                            case "file_list" -> ServerEditor.list(root, args);
                            case "file_read" -> ServerEditor.read(root, args);
                            case "file_edit" -> ServerEditor.edit(root, args, fullOp);
                            case "file_write" -> ServerEditor.write(root, args, fullOp);
                            case "file_delete" -> ServerEditor.delete(root, args, fullOp, mayChangeMods);
                            case "upload_begin" -> ModUpload.begin(root, owner, args);
                            case "upload_chunk" -> ModUpload.chunk(owner, args);
                            case "upload_finish" -> ModUpload.finish(root, owner, args);
                            case "upload_abort" -> ModUpload.abort(owner);
                            default -> throw new IllegalArgumentException("unknown operation");
                        };
                    });
                    // Pieces that arrive are not worth a line each.
                    if (ServerApi.isEditorOp(m.op()) || ServerApi.isUploadOp(m.op())
                            && !(m.op().equals("upload_chunk") && out.get("ok").getAsBoolean())) {
                        audit(who, m.op(), m.args(), out);
                    }
                    server.execute(() -> reply(player, m.id(), out));
                });
                return;
            }
            JsonObject out = answer(() ->
                    ServerApi.handle(player, m.op(), JsonParser.parseString(m.args()).getAsJsonObject()));
            boolean restart = m.op().equals("restart");
            if (restart) audit(who, m.op(), m.args(), out);
            reply(player, m.id(), out);
            // After the reply, so that the player hears of it before being disconnected.
            if (restart && out.get("ok").getAsBoolean()) {
                RestartCountdown.start(player.server, out.get("countdown_seconds").getAsInt());
            }
        });
        ctx.setPacketHandled(true);
    }

    /** Every file request goes in the server log: who, what, which path and how it ended. */
    private static void audit(String who, String op, String args, JsonObject out) {
        String path = out.has("path") ? out.get("path").getAsString() : "?";
        try {
            JsonObject a = JsonParser.parseString(args).getAsJsonObject();
            if (a.has("path")) path = a.get("path").getAsString();
            if (a.has("name")) path = "mods/" + a.get("name").getAsString();
        } catch (RuntimeException ignored) {
            // the error reply already says the request was bad
        }
        String result = out.get("ok").getAsBoolean()
                ? "ok" + (op.startsWith("upload_") && out.has("sha256")
                        ? ", sha256 " + out.get("sha256").getAsString() : "") + (out.has("backup") ? ", backup " + out.get("backup").getAsString() : "")
                : "failed: " + out.get("error").getAsString();
        McBridge.LOGGER.info("MC Bridge {} by {} on '{}': {}", oneLine(op), who, oneLine(path), oneLine(result));
    }

    /** Text from the client must not start a new log line, also not through an error that repeats it. */
    private static String oneLine(String text) {
        return text.replaceAll("[\\p{C}\\p{Zl}\\p{Zp}]", "?");
    }

    /** Runs one operation and turns any failure into an error reply. */
    private static JsonObject answer(Callable<JsonObject> work) {
        try {
            JsonObject out = work.call();
            out.addProperty("ok", true);
            return out;
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        } catch (Throwable t) {
            McBridge.LOGGER.warn("MC Bridge server request failed", t);
            return error("server error: " + t.getClass().getSimpleName());
        }
    }

    private static void reply(ServerPlayer player, int id, JsonObject out) {
        String json = out.toString();
        if (json.length() > MAX_REPLY_CHARS) {
            json = error("reply too large: use a lower limit, a filter or a data path").toString();
        }
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new Reply(id, json));
    }

    /** Runs on the client. Only completes the waiting request. */
    private static void onReply(Reply m, Supplier<NetworkEvent.Context> context) {
        CompletableFuture<String> waiting = PENDING.remove(m.id());
        if (waiting != null) waiting.complete(m.json());
        context.get().setPacketHandled(true);
    }

    private static JsonObject error(String message) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", message == null ? "error" : message);
        return o;
    }
}
