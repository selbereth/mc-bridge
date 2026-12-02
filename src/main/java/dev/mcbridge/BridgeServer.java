package dev.mcbridge;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Local HTTP endpoint for the MCP bridge. Loopback only, bearer-token protected. Commands, chat,
 * server file changes, mod uploads, restarts and /control act with the player's permissions without
 * asking in the game, unless they switched that on (see {@link CommandRunner}; never for /control).
 * Every touch of game state is queued onto the client main thread.
 */
public final class BridgeServer {
    private static final int FIRST_PORT = 25599;
    private static final int LAST_PORT = 25609;
    private static final long MAIN_THREAD_TIMEOUT_MS = 3000;
    private static final int MAX_BODY_BYTES = 256 * 1024;

    private static HttpServer server;
    private static Path dir;
    private static String token;

    private BridgeServer() {}

    public static synchronized void start() throws IOException {
        if (server != null) return;
        dir = FMLPaths.GAMEDIR.get().resolve("mcbridge");
        Files.createDirectories(dir);
        token = loadOrCreateToken(dir.resolve("token.txt"));

        HttpServer s = null;
        int port = -1;
        for (int p = FIRST_PORT; p <= LAST_PORT && s == null; p++) {
            try {
                // Explicit IPv4 loopback so the address matches what the log says.
                s = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), p), 0);
                port = p;
            } catch (IOException ignored) {
                // port busy, try the next one
            }
        }
        if (s == null) {
            McBridge.LOGGER.error("MC Bridge: no free port in {}-{}; bridge disabled", FIRST_PORT, LAST_PORT);
            return;
        }
        s.createContext("/", BridgeServer::handle);
        s.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "mcbridge-http");
            t.setDaemon(true);
            return t;
        }));
        s.start();
        server = s;

        JsonObject info = new JsonObject();
        info.addProperty("port", port);
        info.addProperty("pid", ProcessHandle.current().pid());
        Files.writeString(dir.resolve("info.json"), info.toString(), StandardCharsets.UTF_8);
        McBridge.LOGGER.info("MC Bridge listening on 127.0.0.1:{} (in-game questions: see askInGame in mcbridge-client.toml). Create mcbridge/DISABLE to switch it off.", port);
    }

    private static String loadOrCreateToken(Path file) throws IOException {
        if (Files.exists(file)) {
            String t = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (t.length() >= 32) return t;
        }
        byte[] raw = new byte[24];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format("%02x", b));
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
        return sb.toString();
    }

    private static void handle(HttpExchange ex) throws IOException {
        try {
            if (Files.exists(dir.resolve("DISABLE"))) {
                send(ex, 503, error("MC Bridge is switched off (mcbridge/DISABLE exists)"));
                return;
            }
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            byte[] given = auth == null ? new byte[0] : auth.getBytes(StandardCharsets.UTF_8);
            byte[] want = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(given, want)) {
                send(ex, 401, error("unauthorized"));
                return;
            }
            Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
            // File text is too long for a URL, so it comes as a form body.
            if (ex.getRequestMethod().equals("POST")) {
                byte[] body = ex.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
                if (body.length > MAX_BODY_BYTES) throw new IllegalArgumentException("request body too large");
                q.putAll(parseQuery(new String(body, StandardCharsets.UTF_8)));
            }
            String path = ex.getRequestURI().getPath();
            JsonObject out;
            switch (path) {
                case "/ping" -> {
                    out = new JsonObject();
                    out.addProperty("pong", true);
                    out.addProperty("version", McBridge.VERSION);
                }
                case "/ae2" -> out = onMain(() -> Ae2Screens.read(q));
                // These wait for the game server, so they must not run on the client main thread.
                case "/highlight" -> out = onMain(() -> Highlighter.request(q));
                case "/entities" -> out = onMain(() -> Inspector.entities(q));
                case "/performance" -> out = onMain(Inspector::performance);
                case "/server_entities" -> out = ServerBridge.read("entities", q);
                case "/server_performance" -> out = ServerBridge.read("performance", q);
                case "/server_status" -> out = ServerBridge.status();
                case "/server_ae2" -> out = ServerBridge.read("ae2", q);
                case "/server_block" -> out = ServerBridge.read("block", q);
                case "/server_region" -> out = ServerBridge.read("region", q);
                case "/server_log" -> out = ServerBridge.read("log", q);
                case "/server_crash_list" -> out = ServerBridge.read("crash_list", q);
                case "/server_crash" -> out = ServerBridge.read("crash_read", q);
                case "/server_file_list" -> out = ServerBridge.file("file_list", q);
                case "/server_file_read" -> out = ServerBridge.file("file_read", q);
                case "/server_file_edit" -> out = ServerBridge.file("file_edit", q);
                case "/server_file_write" -> out = ServerBridge.file("file_write", q);
                case "/server_file_delete" -> out = ServerBridge.file("file_delete", q);
                case "/server_restart" -> out = ServerBridge.restart();
                case "/server_mod_upload" -> out = ModSender.start(q);
                case "/server_mod_upload_status" -> out = ModSender.status();
                case "/player" -> out = onMain(Inspector::player);
                case "/block" -> out = onMain(() -> Inspector.block(q));
                case "/region" -> out = onMain(() -> Inspector.region(q));
                case "/recipes" -> out = onMain(() -> Inspector.recipes(q));
                case "/search_items" -> out = onMain(() -> Inspector.searchItems(q));
                case "/how_to_make" -> out = onMain(() -> Inspector.howToMake(q));
                case "/what_uses" -> out = onMain(() -> Inspector.whatUses(q));
                case "/inventory" -> out = onMain(() -> Inspector.inventory(q));
                case "/item_info" -> out = onMain(() -> Inspector.itemInfo(q));
                case "/command" -> out = CommandRunner.run(q.get("cmd"));
                case "/control" -> out = Controller.run(q);
                case "/screenshot" -> out = ScreenCapture.take(q);
                case "/chat" -> out = CommandRunner.chat(q.get("message"));
                default -> {
                    send(ex, 404, error("unknown endpoint " + path));
                    return;
                }
            }
            out.addProperty("ok", true);
            send(ex, 200, out);
        } catch (IllegalArgumentException e) {
            send(ex, 400, error(e.getMessage()));
        } catch (java.util.concurrent.TimeoutException e) {
            // Expected while a world is loading or the client is frozen; not worth a stack trace.
            send(ex, 503, error("game busy: the client main thread did not answer in 3s (is a world loading?)"));
        } catch (Throwable t) {
            McBridge.LOGGER.warn("MC Bridge request failed", t);
            send(ex, 500, error(t.getClass().getSimpleName() + ": " + t.getMessage()));
        } finally {
            ex.close();
        }
    }

    /** Run a read on the client main thread and wait for it, with a timeout. */
    static JsonObject onMain(Supplier<JsonObject> task) throws Exception {
        try {
            return Minecraft.getInstance().submit(task).get(MAIN_THREAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof IllegalArgumentException iae) throw iae;
            throw e;
        }
    }

    private static JsonObject error(String msg) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", msg == null ? "error" : msg);
        return o;
    }

    private static void send(HttpExchange ex, int code, JsonObject body) throws IOException {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null || raw.isEmpty()) return m;
        for (String pair : raw.split("&")) {
            int i = pair.indexOf('=');
            String k = i < 0 ? pair : pair.substring(0, i);
            String v = i < 0 ? "" : pair.substring(i + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }
}
