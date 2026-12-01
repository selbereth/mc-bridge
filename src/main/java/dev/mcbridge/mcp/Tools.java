package dev.mcbridge.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.mcbridge.McBridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What each tool does. Their names, descriptions and argument schemas are in the resource
 * mcbridge-mcp/tools.json; every tool listed there needs an entry here.
 */
final class Tools {
    private static final String[] BOX = {"x1", "y1", "z1", "x2", "y2", "z2"};
    private static final String[] ENTITY = {"filter", "x", "y", "z", "radius", "offset", "limit"};

    interface Tool {
        JsonObject call(JsonObject args) throws IOException;
    }

    private final Map<String, Tool> tools = new LinkedHashMap<>();
    private final JsonArray definitions;
    private final ModClient mod;

    /** @param bridgeDir the instance's mcbridge folder; its parent is the instance */
    Tools(Path bridgeDir) throws IOException {
        definitions = loadDefinitions();
        mod = new ModClient(bridgeDir);
        Path instance = bridgeDir.toAbsolutePath().getParent();
        InstanceFiles files = new InstanceFiles(instance);
        PackFiles pack = new PackFiles(instance);

        tools.put("game_status", a -> status());
        simple("get_player_view", "/player", 10);
        tools.put("get_block", a -> mod.get("/block", required(a, "x", "y", "z"), 10));
        tools.put("scan_region", a -> mod.get("/region", required(a, BOX), 10));
        copying("find_recipes", "/recipes", 10, "output", "input", "type", "limit");
        tools.put("recipe_type_summary", a -> mod.get("/recipes", params().put("summary", "1"), 10));
        copying("search_items", "/search_items", 10, "query", "tag", "mod", "limit", "offset");
        tools.put("how_to_make", a -> mod.get("/how_to_make", required(a, "item"), 10));
        tools.put("what_uses", a -> mod.get("/what_uses", required(a, "item").copy(a, "offset", "limit"), 10));
        copying("read_ae2", "/ae2", 10, "section", "filter", "offset", "limit");

        simple("server_status", "/server_status", 10);
        copying("read_ae2_network", "/server_ae2", 20,
                "x", "y", "z", "dimension", "section", "filter", "offset", "limit");
        copying("server_block", "/server_block", 20, "x", "y", "z", "dimension", "path", "offset");
        tools.put("server_scan_region",
                a -> mod.get("/server_region", required(a, BOX).copy(a, "dimension"), 20));
        copying("server_read_log", "/server_log", 20, "file", "lines", "contains", "level");
        simple("server_list_crash_reports", "/server_crash_list", 20);
        copying("server_read_crash_report", "/server_crash", 20, "name", "offset");
        copying("server_list_files", "/server_file_list", 25, "path", "offset");
        copying("server_read_file", "/server_file_read", 25, "path", "offset");
        // The two changes wait longer than the mod's 60s approval wait plus its reply wait.
        tools.put("server_edit_file",
                a -> mod.post("/server_file_edit", required(a, "path", "old_text", "new_text"), 90));
        tools.put("server_write_file", a -> {
            ModClient.Params p = required(a, "path", "content");
            if (Util.isOn(a, "expected_sha256")) p.copy(a, "expected_sha256");
            return mod.post("/server_file_write", p, 90);
        });
        tools.put("server_delete_file", a -> mod.post("/server_file_delete", required(a, "path"), 90));
        tools.put("server_restart", a -> mod.post("/server_restart", params(), 90));
        // Longer than the mod's 60s approval wait plus the 20s it waits for the upload.
        tools.put("server_upload_mod", a -> {
            ModClient.Params p = required(a, "path");
            if (Util.isOn(a, "replaces")) p.copy(a, "replaces");
            return mod.post("/server_mod_upload", p, 120);
        });
        simple("server_upload_status", "/server_mod_upload_status", 10);

        tools.put("highlight_blocks", this::highlight);
        copying("get_entities", "/entities", 10, ENTITY);
        tools.put("server_entities", a -> mod.get("/server_entities",
                params().copy(a, ENTITY).copy(a, "dimension", "uuid", "data_offset"), 20));
        simple("client_performance", "/performance", 10);
        simple("server_performance", "/server_performance", 20);
        tools.put("control_player", this::control);
        tools.put("stop_player", a -> mod.post("/control", params().put("stop", "1"), 10));
        tools.put("send_chat", a -> mod.post("/chat", required(a, "message"), 80));
        copying("take_screenshot", "/screenshot", 20, "width");
        tools.put("read_block_entity_full", a -> mod.post("/command", params().put("cmd", "data get block "
                + whole(a, "x") + " " + whole(a, "y") + " " + whole(a, "z")), 15));
        // Longer than the mod's 60s approval wait plus its reply wait.
        tools.put("run_command", a -> mod.post("/command", required(a, "cmd"), 80));
        copying("get_inventory", "/inventory", 10);
        tools.put("get_held_item", a -> mod.get("/inventory", params().put("held_only", "1"), 10));
        tools.put("item_info", a -> mod.get("/item_info",
                params().copy(a, "item").put("held", Util.isOn(a, "held") ? "1" : null), 10));

        tools.put("read_log", files::readLog);
        tools.put("list_crash_reports", a -> files.listCrashReports());
        tools.put("read_crash_report", files::readCrashReport);
        tools.put("read_recipe_source", pack::readRecipeSource);
        tools.put("search_pack_files", pack::searchPackFiles);
        tools.put("read_pack_file", pack::readPackFile);
        tools.put("search_quests", pack::searchQuests);

        List<String> listed = new ArrayList<>();
        for (JsonElement d : definitions) listed.add(d.getAsJsonObject().get("name").getAsString());
        if (listed.size() != tools.size() || !tools.keySet().containsAll(listed)) {
            throw new IllegalStateException("tools.json and the tool table differ");
        }
    }

    JsonArray definitions() {
        return definitions;
    }

    /** The tool with this name, or null. */
    Tool find(String name) {
        return tools.get(name);
    }

    private static JsonArray loadDefinitions() throws IOException {
        try (InputStream in = Tools.class.getResourceAsStream("/mcbridge-mcp/tools.json")) {
            if (in == null) throw new IOException("mcbridge-mcp/tools.json is missing from the jar");
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                return JsonParser.parseReader(reader).getAsJsonArray();
            }
        }
    }

    private static ModClient.Params params() {
        return new ModClient.Params();
    }

    private static ModClient.Params required(JsonObject args, String... names) {
        for (String name : names) {
            if (!args.has(name)) throw new Util.ToolError("missing argument: " + name);
        }
        return params().copy(args, names);
    }

    private static long whole(JsonObject args, String name) {
        if (!args.has(name)) throw new Util.ToolError("missing argument: " + name);
        return Util.wholeNumber(args.get(name), name);
    }

    private void simple(String name, String path, int timeout) {
        tools.put(name, a -> mod.get(path, params(), timeout));
    }

    private void copying(String name, String path, int timeout, String... arguments) {
        tools.put(name, a -> mod.get(path, params().copy(a, arguments), timeout));
    }

    private JsonObject status() throws IOException {
        JsonObject o = mod.get("/ping", params(), 10);
        JsonElement running = o.get("version");
        if (running != null && !running.getAsString().equals(McBridge.VERSION)) {
            o.addProperty("warning", "This MCP server is version " + McBridge.VERSION + " but the game runs "
                    + running.getAsString() + ". Tell the user to restart Claude.");
        }
        return o;
    }

    private JsonObject highlight(JsonObject args) throws IOException {
        List<String> blocks = new ArrayList<>();
        JsonElement given = Util.get(args, "blocks");
        if (given != null) {
            if (!given.isJsonArray()) throw new Util.ToolError("blocks must be a list");
            for (JsonElement block : given.getAsJsonArray()) {
                if (!block.isJsonObject()) throw new Util.ToolError("each block needs x, y and z");
                JsonObject b = block.getAsJsonObject();
                blocks.add(whole(b, "x") + "," + whole(b, "y") + "," + whole(b, "z"));
            }
        }
        ModClient.Params p = params()
                .put("blocks", blocks.isEmpty() ? null : String.join(";", blocks))
                .copy(args, "seconds", "dimension")
                .put("clear", Util.isOn(args, "clear") ? "1" : null);
        return mod.post("/highlight", p, 10);
    }

    private JsonObject control(JsonObject args) throws IOException {
        List<String> keys = new ArrayList<>();
        JsonElement given = Util.get(args, "keys");
        if (given != null) {
            if (!given.isJsonArray()) throw new Util.ToolError("keys must be a list");
            for (JsonElement key : given.getAsJsonArray()) {
                if (!key.isJsonPrimitive()) throw new Util.ToolError("keys must be a list of names");
                keys.add(key.getAsString());
            }
        }
        ModClient.Params p = params()
                .put("keys", keys.isEmpty() ? null : String.join(",", keys))
                .copy(args, "click", "ticks", "yaw", "pitch", "slot");
        point(p, args, "look_at", "look_", "x", "y", "z");
        point(p, args, "walk_to", "walk_", "x", "z");
        return mod.post("/control", p, 75);
    }

    private static void point(ModClient.Params p, JsonObject args, String name, String prefix, String... axes) {
        JsonElement point = Util.get(args, name);
        if (point == null) return;
        if (!point.isJsonObject()) throw new Util.ToolError(name + " must be an object");
        for (String axis : axes) p.put(prefix + axis, point.getAsJsonObject().get(axis));
    }
}
