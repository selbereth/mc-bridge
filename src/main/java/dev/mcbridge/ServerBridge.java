package dev.mcbridge;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraftforge.network.NetworkDirection;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Client side of the optional server mod. First asks whether the server has it, and says so plainly
 * when it does not, so everything else keeps working. Called from the HTTP thread.
 */
final class ServerBridge {
    private static final long REPLY_WAIT_MS = 5000;
    static final String NO_ANSWER = "the server did not answer";

    private ServerBridge() {}

    static JsonObject status() throws Exception {
        if (!present()) return unavailable();
        JsonObject o = request("status", new JsonObject());
        o.addProperty("available", true);
        return o;
    }

    /** Sends one read operation to the server. ae2 and block default to the block under the crosshair. */
    static JsonObject read(String op, Map<String, String> q) throws Exception {
        if (!present()) return unavailable();
        JsonObject args = new JsonObject();
        q.forEach(args::addProperty);
        boolean needsPosition = op.equals("ae2") || op.equals("block");
        if (needsPosition && !args.has("x") && !args.has("y") && !args.has("z")) {
            JsonObject at = BridgeServer.onMain(ServerBridge::crosshair);
            at.entrySet().forEach(e -> args.add(e.getKey(), e.getValue()));
        }
        JsonObject o = request(op, args);
        o.addProperty("available", true);
        return o;
    }

    /**
     * A file operation. The server decides who may do it. Changes are also shown to the player, who
     * must click Yes before they are sent, unless they switched approval off.
     */
    static JsonObject file(String op, Map<String, String> q) throws Exception {
        if (!present()) return unavailable();
        // Asked first: an older server mod would drop the connection on a large request.
        JsonObject status = request("status", new JsonObject());
        if (!status.has("you_can_edit_files")) {
            throw new IllegalArgumentException("the server's MC Bridge mod is too old for file access: update it");
        }
        if (op.equals("file_delete") && !status.has("you_can_delete_files")) {
            throw new IllegalArgumentException("the server's MC Bridge mod is too old to delete files: update it");
        }
        if (!status.get("you_can_edit_files").getAsBoolean()) {
            throw new IllegalArgumentException("you may not use files on this server: it needs fileAccess = true in "
                    + "mcbridge-server.toml and a high enough op level");
        }
        JsonObject args = new JsonObject();
        q.forEach(args::addProperty);
        if (args.toString().getBytes(StandardCharsets.UTF_8).length > BridgeNet.MAX_REQUEST_BYTES) {
            throw new IllegalArgumentException("too much text for one request (about 30 KB): use smaller edits");
        }
        boolean delete = op.equals("file_delete");
        boolean change = delete || op.equals("file_edit") || op.equals("file_write");
        if (change) {
            String title = "MC Bridge: " + (delete ? "delete" : "change") + " a file on the server?";
            String refusal = CommandRunner.approve(title, preview(op, q));
            if (refusal != null) {
                JsonObject o = new JsonObject();
                o.addProperty("available", true);
                o.addProperty(delete ? "deleted" : "written", false);
                o.addProperty("note", refusal);
                return o;
            }
        }
        JsonObject o;
        try {
            o = request(op, args);
        } catch (IllegalArgumentException e) {
            if (change && e.getMessage().startsWith(NO_ANSWER)) {
                throw new IllegalArgumentException(e.getMessage() + ". The change may still have been made: look at "
                        + "the file before trying again");
            }
            throw e;
        }
        o.addProperty("available", true);
        return o;
    }

    /** Stops the server so that its host starts it again. The server decides who may; the player approves. */
    static JsonObject restart() throws Exception {
        if (!present()) return unavailable();
        JsonObject status = request("status", new JsonObject());
        if (!status.has("you_can_restart")) {
            throw new IllegalArgumentException("the server's MC Bridge mod is too old to restart it: update it");
        }
        if (!status.get("you_can_restart").getAsBoolean()) {
            throw new IllegalArgumentException("you may not restart this server: it must be a dedicated server with "
                    + "serverRestart = true in mcbridge-server.toml, and you need permission level 4");
        }
        String refusal = CommandRunner.approve("MC Bridge: restart the server?",
                "Everyone is disconnected.\nThe server comes back only if\nits host starts it again.");
        if (refusal != null) {
            JsonObject o = new JsonObject();
            o.addProperty("available", true);
            o.addProperty("restarting", false);
            o.addProperty("note", refusal);
            return o;
        }
        JsonObject o;
        try {
            o = request("restart", new JsonObject());
        } catch (IllegalArgumentException e) {
            if (e.getMessage().startsWith(NO_ANSWER)) {
                throw new IllegalArgumentException(e.getMessage() + ". It may still be restarting: check before "
                        + "trying again");
            }
            throw e;
        }
        o.addProperty("available", true);
        return o;
    }

    /** What the confirmation screen shows. Kept short so that the buttons stay on screen. */
    private static String preview(String op, Map<String, String> q) {
        String path = q.get("path");
        if (path == null || path.isBlank() || path.length() > 200 || !path.equals(visible(path))) {
            throw new IllegalArgumentException("path is missing, too long or has hidden characters");
        }
        if (op.equals("file_delete")) return "Delete " + path;
        if (op.equals("file_write")) {
            String how = q.get("expected_sha256") == null ? "Create " : "Replace all of ";
            return how + path + "\n" + excerpt("+ ", q.get("content"), 8);
        }
        return "Edit " + path + "\n" + excerpt("- ", q.get("old_text"), 4) + "\n" + excerpt("+ ", q.get("new_text"), 4);
    }

    private static String excerpt(String mark, String text, int maxLines) {
        if (text == null) throw new IllegalArgumentException("missing the new or old text");
        String[] lines = text.split("\\r?\\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(lines.length, maxLines); i++) {
            String line = visible(lines[i].replace("\t", "  "));
            if (line.length() > 60) line = line.substring(0, 60) + " [+" + (line.length() - 60) + " characters]";
            if (i > 0) sb.append('\n');
            sb.append(mark).append(line);
        }
        if (lines.length > maxLines) sb.append("\n[").append(lines.length - maxLines).append(" more lines not shown]");
        return sb.toString();
    }

    /** Replaces characters that are invisible or could restyle the confirmation screen. */
    static String visible(String s) {
        StringBuilder sb = new StringBuilder();
        s.codePoints().forEach(c -> sb.appendCodePoint(
                c < 0x20 || c == 0x7f || c == 0xa7 || Character.getType(c) == Character.FORMAT ? '?' : c));
        return sb.toString();
    }

    /** True if the server we are connected to registered the MC Bridge channel. */
    private static boolean present() throws Exception {
        return BridgeServer.onMain(() -> {
            ClientPacketListener connection = Minecraft.getInstance().getConnection();
            if (connection == null) throw new IllegalArgumentException("not in a world");
            JsonObject o = new JsonObject();
            o.addProperty("present", BridgeNet.CHANNEL.isRemotePresent(connection.getConnection()));
            return o;
        }).get("present").getAsBoolean();
    }

    static JsonObject unavailable() {
        JsonObject o = new JsonObject();
        o.addProperty("available", false);
        o.addProperty("note", "This server does not have the MC Bridge mod. Everything else still works: use "
                + "the client tools, such as read_ae2, get_block and read_log.");
        return o;
    }

    private static JsonObject crosshair() {
        var player = Minecraft.getInstance().player;
        if (player == null) throw new IllegalArgumentException("not in a world");
        HitResult hit = player.pick(64.0, 1.0F, false);
        if (hit.getType() != HitResult.Type.BLOCK || !(hit instanceof BlockHitResult b)) {
            throw new IllegalArgumentException("give x, y, z or look at a block");
        }
        BlockPos p = b.getBlockPos();
        JsonObject o = new JsonObject();
        o.addProperty("x", String.valueOf(p.getX()));
        o.addProperty("y", String.valueOf(p.getY()));
        o.addProperty("z", String.valueOf(p.getZ()));
        return o;
    }

    static JsonObject request(String op, JsonObject args) throws Exception {
        int id = BridgeNet.NEXT_ID.incrementAndGet();
        CompletableFuture<String> reply = new CompletableFuture<>();
        BridgeNet.PENDING.put(id, reply);
        try {
            BridgeServer.onMain(() -> {
                BridgeNet.CHANNEL.sendToServer(new BridgeNet.Request(id, op, args.toString()));
                return new JsonObject();
            });
        } catch (Exception e) {
            BridgeNet.PENDING.remove(id);
            throw e;
        }
        return await(new Pending(id, reply), REPLY_WAIT_MS);
    }

    /** A request that has been sent and not yet answered. */
    record Pending(int id, CompletableFuture<String> reply) {}

    /** The connection to the server we are on, or null if that server does not have the mod. */
    static Connection connectionWithMod() throws Exception {
        if (!present()) return null;
        Connection[] found = new Connection[1];
        BridgeServer.onMain(() -> {
            ClientPacketListener listener = Minecraft.getInstance().getConnection();
            if (listener == null) throw new IllegalArgumentException("not in a world");
            found[0] = listener.getConnection();
            return new JsonObject();
        });
        return found[0];
    }

    /** Sends to that connection only, so that nothing meant for one server can reach another. */
    static Pending post(Connection server, String op, JsonObject args) {
        if (!server.isConnected()) throw new IllegalArgumentException("disconnected from the server");
        int id = BridgeNet.NEXT_ID.incrementAndGet();
        CompletableFuture<String> reply = new CompletableFuture<>();
        BridgeNet.PENDING.put(id, reply);
        BridgeNet.CHANNEL.sendTo(new BridgeNet.Request(id, op, args.toString()), server,
                NetworkDirection.PLAY_TO_SERVER);
        return new Pending(id, reply);
    }

    static JsonObject await(Pending pending, long waitMs) throws Exception {
        try {
            JsonObject o = JsonParser.parseString(pending.reply().get(waitMs, TimeUnit.MILLISECONDS)).getAsJsonObject();
            if (!o.get("ok").getAsBoolean()) throw new IllegalArgumentException(o.get("error").getAsString());
            return o;
        } catch (TimeoutException e) {
            throw new IllegalArgumentException(NO_ANSWER + " in " + (waitMs / 1000) + "s");
        } finally {
            BridgeNet.PENDING.remove(pending.id());
        }
    }
}
