package dev.mcbridge;

import com.google.gson.JsonObject;
import net.minecraft.network.Connection;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Client side of a mod upload: reads a jar from this computer, asks the player if they want that, and sends it to the
 * server in pieces on its own thread. One upload at a time. Called from the HTTP thread.
 */
final class ModSender {
    private static final int PIECES_IN_FLIGHT = 8;
    private static final long PIECE_WAIT_MS = 30_000;
    /** The server reads every jar in its mods folder before installing. */
    private static final long FINISH_WAIT_MS = 60_000;
    private static final long START_WAIT_MS = 20_000;
    private static final AtomicBoolean BUSY = new AtomicBoolean();

    private static volatile Progress last;

    private static final class Progress {
        final String name;
        final long size;
        final CountDownLatch ended = new CountDownLatch(1);
        volatile long sent;
        volatile String state = "uploading";
        volatile String error;
        volatile JsonObject result;

        Progress(String name, long size) {
            this.name = name;
            this.size = size;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("available", true);
            o.addProperty("file", name);
            o.addProperty("state", state);
            o.addProperty("sent_bytes", sent);
            o.addProperty("size_bytes", size);
            if (error != null) o.addProperty("error", error);
            if (result != null) o.add("result", result);
            return o;
        }
    }

    private ModSender() {}

    static JsonObject status() {
        Progress p = last;
        if (p != null) return p.toJson();
        JsonObject o = new JsonObject();
        o.addProperty("state", "no upload since the game started");
        return o;
    }

    /** Starts an upload and waits a short while for it; a longer one carries on and is asked about later. */
    static JsonObject start(Map<String, String> q) throws Exception {
        if (!BUSY.compareAndSet(false, true)) {
            throw new IllegalArgumentException("another mod upload is running or waiting for approval");
        }
        boolean handedOver = false;
        try {
            Connection server = ServerBridge.connectionWithMod();
            if (server == null) return ServerBridge.unavailable();
            JsonObject status = ServerBridge.request("status", new JsonObject());
            if (!status.has("you_can_upload_mods")) {
                throw new IllegalArgumentException("the server's MC Bridge mod is too old for mod uploads: update it");
            }
            if (!status.get("you_can_upload_mods").getAsBoolean()) {
                throw new IllegalArgumentException("you may not upload mods to this server: it needs modUpload = true "
                        + "in mcbridge-server.toml and permission level 4");
            }

            Path file = localJar(q.get("path"));
            String name = ModUpload.checkName(file.getFileName().toString());
            String old = q.get("replaces");
            if (old != null && old.isEmpty()) old = null;
            if (old != null) ModUpload.checkName(old);
            long size = Files.size(file);
            if (size < 1 || size > ModUpload.MAX_BYTES) {
                throw new IllegalArgumentException("a mod must be between 1 byte and "
                        + (ModUpload.MAX_BYTES >> 20) + " MB");
            }
            // The server installs nothing that differs from this, which is what the player is shown.
            String sha256 = ModUpload.hash(file);

            String text = "Upload " + shorten(name) + (old == null ? "" : "\nReplacing " + shorten(old))
                    + "\n" + String.format("%.1f MB", size / 1048576.0) + ", SHA-256 " + sha256.substring(0, 16)
                    + "\nfrom " + shorten(ServerBridge.visible(String.valueOf(file.getParent())))
                    + "\nA mod can run any code on the server.";
            String refusal = CommandRunner.approve("MC Bridge: upload a mod to the server?", text);
            if (refusal != null) {
                JsonObject o = new JsonObject();
                o.addProperty("available", true);
                o.addProperty("state", "not sent");
                o.addProperty("note", refusal);
                return o;
            }

            Progress progress = new Progress(name, size);
            last = progress;
            JsonObject begin = new JsonObject();
            begin.addProperty("name", name);
            if (old != null) begin.addProperty("replaces", old);
            begin.addProperty("size", String.valueOf(size));
            begin.addProperty("sha256", sha256);
            Thread sender = new Thread(() -> {
                try {
                    send(server, file, begin, progress);
                } finally {
                    BUSY.set(false);
                    progress.ended.countDown();
                }
            }, "mcbridge-upload");
            sender.setDaemon(true);
            sender.start();
            handedOver = true;
            progress.ended.await(START_WAIT_MS, TimeUnit.MILLISECONDS);
            return progress.toJson();
        } finally {
            if (!handedOver) BUSY.set(false);
        }
    }

    private static void send(Connection server, Path file, JsonObject begin, Progress progress) {
        String upload = null;
        boolean finishing = false;
        try {
            upload = ServerBridge.await(ServerBridge.post(server, "upload_begin", begin), PIECE_WAIT_MS)
                    .get("upload").getAsString();
            Deque<ServerBridge.Pending> waiting = new ArrayDeque<>();
            byte[] buffer = new byte[ModUpload.CHUNK_BYTES];
            long offset = 0;
            try (InputStream in = Files.newInputStream(file)) {
                for (int n = in.readNBytes(buffer, 0, buffer.length); n > 0;
                        n = in.readNBytes(buffer, 0, buffer.length)) {
                    JsonObject piece = new JsonObject();
                    piece.addProperty("upload", upload);
                    piece.addProperty("offset", String.valueOf(offset));
                    piece.addProperty("data", Base64.getEncoder().encodeToString(Arrays.copyOf(buffer, n)));
                    waiting.add(ServerBridge.post(server, "upload_chunk", piece));
                    offset += n;
                    if (waiting.size() >= PIECES_IN_FLIGHT) arrived(waiting.poll(), progress);
                }
            }
            while (!waiting.isEmpty()) arrived(waiting.poll(), progress);
            JsonObject end = new JsonObject();
            end.addProperty("upload", upload);
            finishing = true;
            JsonObject result = ServerBridge.await(ServerBridge.post(server, "upload_finish", end), FINISH_WAIT_MS);
            result.remove("ok");
            progress.result = result;
            progress.state = "installed";
        } catch (Exception e) {
            String why = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (finishing && why.startsWith(ServerBridge.NO_ANSWER)) {
                why += ". The mod may still have been installed: check the server's mods folder before trying again";
            } else if (upload != null) {
                abort(server, upload);
            }
            progress.error = why;
            progress.state = "failed";
            McBridge.LOGGER.warn("MC Bridge mod upload of {} failed: {}", progress.name, why);
        }
    }

    private static void arrived(ServerBridge.Pending piece, Progress progress) throws Exception {
        progress.sent = ServerBridge.await(piece, PIECE_WAIT_MS).get("received").getAsLong();
    }

    private static void abort(Connection server, String upload) {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("upload", upload);
            ServerBridge.await(ServerBridge.post(server, "upload_abort", o), 2000);
        } catch (Exception ignored) {
            // the server drops an upload that goes quiet
        }
    }

    /** A jar on this computer, given by its full path. */
    private static Path localJar(String given) {
        if (given == null || given.isBlank()) throw new IllegalArgumentException("path is required");
        // Network paths would make Windows sign in to another computer.
        if (given.startsWith("\\\\") || given.startsWith("//")) {
            throw new IllegalArgumentException("give a jar on this computer, not a network path");
        }
        Path file;
        try {
            file = Path.of(given);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("not a usable path: " + e.getReason());
        }
        if (!file.isAbsolute()) throw new IllegalArgumentException("give the jar's full path on this computer");
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("no such file on this computer");
        return file;
    }

    /** Keeps the start and the end, so that the confirmation screen stays readable. */
    private static String shorten(String s) {
        return s.length() <= 56 ? s : s.substring(0, 26) + "..." + s.substring(s.length() - 27);
    }
}
