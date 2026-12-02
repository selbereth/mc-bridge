package dev.mcbridge.mcp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.mcbridge.McBridge;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

/**
 * The MCP server that Claude starts: newline-delimited JSON-RPC 2.0 on stdin and stdout (the MCP
 * stdio transport). It runs on its own, outside the game, from the copy of the mod jar that the mod
 * puts in the instance's mcbridge folder. It forwards tool calls to the mod's local HTTP endpoint and
 * reads some files of the instance itself. Commands run with the player's permissions; the tool
 * descriptions tell the model to be careful with those that change something.
 *
 * <p>The instance is found from where this jar lies; the MCBRIDGE_DIR environment variable (the
 * instance's mcbridge folder) overrides that.
 */
public final class McpServer {
    private static final String DEFAULT_PROTOCOL = "2024-11-05";
    /** MCP versions this server can speak, newest first. It uses only tools, which all of them share. */
    private static final List<String> PROTOCOLS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    private static final Gson COMPACT = new GsonBuilder().disableHtmlEscaping().serializeNulls().create();
    private static final Gson PRETTY =
            new GsonBuilder().disableHtmlEscaping().serializeNulls().setPrettyPrinting().create();

    private final Tools tools;
    private final PrintStream out;
    /** While a batch is handled, its replies collect here instead of going out one by one. */
    private JsonArray batch;

    private McpServer(Tools tools, PrintStream out) {
        this.tools = tools;
        this.out = out;
    }

    public static void main(String[] args) throws IOException, URISyntaxException {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        // Only protocol messages may go to stdout.
        System.setOut(System.err);
        McpServer server = new McpServer(new Tools(bridgeDir()), out);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            if (line.startsWith("﻿")) line = line.substring(1);
            if (!line.isBlank()) server.receive(line.strip());
        }
    }

    private static Path bridgeDir() throws URISyntaxException {
        String override = System.getenv("MCBRIDGE_DIR");
        if (override != null && !override.isEmpty()) return Path.of(override).toAbsolutePath();
        return Path.of(McpServer.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                .toAbsolutePath().getParent();
    }

    private void receive(String line) {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(line);
        } catch (JsonParseException e) {
            replyError(JsonNull.INSTANCE, -32700, "parse error");
            return;
        }
        if (parsed.isJsonObject()) {
            handle(parsed.getAsJsonObject());
            return;
        }
        if (!parsed.isJsonArray() || parsed.getAsJsonArray().isEmpty()) {
            replyError(JsonNull.INSTANCE, -32600, "invalid request");
            return;
        }
        // A batch, which MCP 2025-03-26 requires: the replies go out as one array, and nothing goes
        // out when every message in it was a notification.
        JsonArray replies = new JsonArray();
        batch = replies;
        try {
            for (JsonElement e : parsed.getAsJsonArray()) {
                if (e.isJsonObject()) handle(e.getAsJsonObject());
                else replyError(JsonNull.INSTANCE, -32600, "invalid request");
            }
        } finally {
            batch = null;
        }
        if (!replies.isEmpty()) print(replies);
    }

    private void handle(JsonObject message) {
        String method = text(message.get("method"));
        JsonElement id = message.get("id");
        // A message without an id is a notification, such as notifications/initialized: JSON-RPC
        // allows no reply to it, so it is not carried out either.
        if (id == null || id.isJsonNull()) return;
        JsonObject params = message.get("params") instanceof JsonObject p ? p : new JsonObject();

        switch (method == null ? "" : method) {
            case "initialize" -> {
                JsonObject result = new JsonObject();
                // The client's version when this server speaks it, else the newest this server
                // speaks; the client then decides whether it can go on.
                String asked = text(params.get("protocolVersion"));
                String protocol = asked == null ? DEFAULT_PROTOCOL : PROTOCOLS.contains(asked) ? asked : PROTOCOLS.get(0);
                result.addProperty("protocolVersion", protocol);
                JsonObject capabilities = new JsonObject();
                capabilities.add("tools", new JsonObject());
                result.add("capabilities", capabilities);
                JsonObject info = new JsonObject();
                info.addProperty("name", "mc-bridge");
                info.addProperty("version", McBridge.VERSION); // a constant: the game classes are not loaded
                result.add("serverInfo", info);
                reply(id, result);
            }
            case "ping" -> reply(id, new JsonObject());
            case "tools/list" -> {
                JsonObject result = new JsonObject();
                result.add("tools", tools.definitions());
                reply(id, result);
            }
            case "tools/call" -> callTool(id, params);
            default -> replyError(id, -32601, "method not found: " + method);
        }
    }

    private void callTool(JsonElement id, JsonObject params) {
        String name = text(params.get("name"));
        Tools.Tool tool = tools.find(name);
        if (tool == null) {
            replyError(id, -32602, "unknown tool: " + name);
            return;
        }
        JsonArray content = new JsonArray();
        boolean failed = false;
        // Tool failures are reported to the model and never stop the server.
        try {
            JsonObject args = params.get("arguments") instanceof JsonObject a ? a : new JsonObject();
            JsonObject value = tool.call(args);
            if (value.has("image_base64")) {
                JsonObject image = new JsonObject();
                image.addProperty("type", "image");
                image.add("data", value.remove("image_base64"));
                JsonElement mime = value.remove("image_mime");
                image.addProperty("mimeType", mime == null ? "image/png" : mime.getAsString());
                content.add(image);
            }
            content.add(textContent(PRETTY.toJson(value)));
        } catch (Util.ToolError e) {
            failed = true;
            content.add(textContent("error: " + e.getMessage()));
        } catch (IOException | RuntimeException | StackOverflowError | OutOfMemoryError e) {
            failed = true;
            content.add(textContent("error: " + e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
        JsonObject result = new JsonObject();
        result.add("content", content);
        result.addProperty("isError", failed);
        reply(id, result);
    }

    private static String text(JsonElement e) {
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static JsonObject textContent(String text) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "text");
        o.addProperty("text", text);
        return o;
    }

    private void reply(JsonElement id, JsonObject result) {
        send(id, "result", result);
    }

    private void replyError(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        send(id, "error", error);
    }

    private void send(JsonElement id, String field, JsonObject value) {
        JsonObject message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.add("id", id);
        message.add(field, value);
        if (batch != null) batch.add(message);
        else print(message);
    }

    private void print(JsonElement message) {
        out.print(COMPACT.toJson(message) + "\n");
        out.flush();
    }
}
