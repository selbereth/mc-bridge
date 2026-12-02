package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Sends commands as the logged-in player and returns the chat replies. Known read-only commands are
 * sent directly. Every other command is treated as a cheat. It is sent directly too, and it is the AI,
 * told so by the tool description, that has to be careful with it, unless the player set askInGame =
 * true in their client config: then it is sent only after they click Yes on an in-game confirmation
 * screen. No HTTP request can give that approval or change that setting.
 */
final class CommandRunner {
    /** Longest command the 1.20.1 command packet carries. */
    private static final int MAX_LENGTH = 256;
    /**
     * Vanilla kicks players for chat spam when commands arrive faster than roughly one per second
     * sustained (I have not verified the exact numbers, so stay far below them). One command per
     * 3 seconds and at most 10 per minute leaves a wide margin.
     */
    private static final long MIN_GAP_MS = 3000;
    private static final int MAX_PER_MINUTE = 10;
    private static final long QUIET_MS = 400;
    private static final long MAX_WAIT_MS = 2500;
    private static final long APPROVAL_WAIT_MS = 60_000;
    /** The buttons stay disabled this long, so a click already in progress cannot approve. */
    private static final int BUTTON_DELAY_TICKS = 30;

    /** Command shapes that are never asked about. Anything else counts as a cheat. */
    private static final Pattern READ_ONLY = Pattern.compile(
            "^(data get (block|entity|storage) \\S.*"
                    + "|execute (if|unless) \\S.*"
                    + "|forge tps( \\S+)?"
                    + "|time query (daytime|gametime|day)"
                    + "|scoreboard players get \\S+ \\S+"
                    + "|help( .*)?"
                    + "|list)$");

    /** Tokens that would turn an otherwise read-only command into a write. */
    private static final Pattern WRITE_TOKENS =
            Pattern.compile("(^|\\s)(run|store|merge|modify|remove)(\\s|$)", Pattern.CASE_INSENSITIVE);

    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static long lastSentAt = 0;
    private static final java.util.ArrayDeque<Long> RECENT = new java.util.ArrayDeque<>();

    private CommandRunner() {}

    /** Throws IllegalArgumentException unless the command can be sent. Returns the cleaned command. */
    static String validate(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("missing parameter: cmd");
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            // Control characters and the section sign get players kicked; invisible format
            // characters could make the confirmation screen show something misleading.
            if (ch < 0x20 || ch == 0x7f || ch == '§' || Character.getType(ch) == Character.FORMAT) {
                throw new IllegalArgumentException("command contains control or formatting characters");
            }
        }
        String cmd = raw.trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1).trim();
        if (cmd.isEmpty()) throw new IllegalArgumentException("missing parameter: cmd");
        if (cmd.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("command too long (max " + MAX_LENGTH + " characters)");
        }
        return cmd;
    }

    static boolean needsApproval(String cmd) {
        return !READ_ONLY.matcher(cmd).matches() || WRITE_TOKENS.matcher(cmd).find();
    }

    static JsonObject run(String raw) throws Exception {
        String cmd = validate(raw);
        // Refuse instead of queueing: one command, and one question to the player, at a time.
        if (!BUSY.compareAndSet(false, true)) {
            throw new IllegalArgumentException("another command is still running or waiting for approval");
        }
        try {
            checkRateLimit();
            boolean cheat = needsApproval(cmd);
            boolean ask = cheat && BridgeConfig.ASK_IN_GAME.get();
            if (ask) {
                String refusal = askPlayer("MC Bridge: allow this cheat command?", "/" + cmd);
                if (refusal != null) {
                    JsonObject o = new JsonObject();
                    o.addProperty("command", "/" + cmd);
                    o.addProperty("sent", false);
                    o.addProperty("note", refusal);
                    return o;
                }
            }
            JsonObject o = send(cmd);
            o.addProperty("approved_in_game", ask);
            return o;
        } finally {
            BUSY.set(false);
        }
    }

    /** Sends a chat message as the player, after they approve it on screen if askInGame is on. */
    static JsonObject chat(String raw) throws Exception {
        String message = validate(raw == null ? null : raw.trim());
        if (raw.trim().startsWith("/")) {
            throw new IllegalArgumentException("use the command tool for commands");
        }
        message = raw.trim();
        if (!BUSY.compareAndSet(false, true)) {
            throw new IllegalArgumentException("another command is still running or waiting for approval");
        }
        try {
            checkRateLimit();
            JsonObject o = new JsonObject();
            o.addProperty("message", message);
            String refusal = ask("MC Bridge: send this chat message?", message);
            o.addProperty("sent", refusal == null);
            if (refusal != null) {
                o.addProperty("note", refusal);
                return o;
            }
            long now = System.currentTimeMillis();
            RECENT.addLast(now);
            lastSentAt = now;
            String text = message;
            BridgeServer.onMain(() -> {
                var player = Minecraft.getInstance().player;
                if (player == null) throw new IllegalArgumentException("not in a world");
                player.connection.sendChat(text);
                return new JsonObject();
            });
            return o;
        } finally {
            BUSY.set(false);
        }
    }

    /** Asks the player about something other than a command. Returns null if approved, otherwise why not. */
    static String approve(String title, String text) throws Exception {
        if (!BUSY.compareAndSet(false, true)) {
            throw new IllegalArgumentException("another command is still running or waiting for approval");
        }
        try {
            return ask(title, text);
        } finally {
            BUSY.set(false);
        }
    }

    /** Like askPlayer, but approves at once unless the player asked to be asked in the game. */
    private static String ask(String title, String text) throws Exception {
        return BridgeConfig.ASK_IN_GAME.get() ? askPlayer(title, text) : null;
    }

    private static void checkRateLimit() {
        long now = System.currentTimeMillis();
        long sinceLast = now - lastSentAt;
        if (sinceLast < MIN_GAP_MS) {
            throw new IllegalArgumentException("rate limited: wait " + ((MIN_GAP_MS - sinceLast + 999) / 1000)
                    + "s before the next command (this protects you from the game's chat-spam kick)");
        }
        while (!RECENT.isEmpty() && now - RECENT.peekFirst() > 60_000) RECENT.pollFirst();
        if (RECENT.size() >= MAX_PER_MINUTE) {
            throw new IllegalArgumentException("rate limited: at most " + MAX_PER_MINUTE
                    + " commands per minute (protects you from the game's chat-spam kick)");
        }
    }

    /** Shows the confirmation screen and waits. Returns null if approved, otherwise why not. */
    private static String askPlayer(String title, String text) throws Exception {
        CompletableFuture<Boolean> answer = new CompletableFuture<>();
        Screen[] shown = new Screen[1];
        BridgeServer.onMain(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null) throw new IllegalArgumentException("not in a world");
            Screen current = mc.screen;
            if (current != null && !(current instanceof PauseScreen) && !(current instanceof ChatScreen)) {
                throw new IllegalArgumentException("close the open menu in the game, then try again");
            }
            ConfirmScreen screen = new ConfirmScreen(
                    yes -> {
                        // Complete before closing: removed() below would otherwise count as No.
                        answer.complete(yes);
                        mc.setScreen(null);
                    },
                    Component.literal(title),
                    Component.literal(text)) {
                @Override
                public void removed() {
                    // Closed or replaced without a click (disconnect, another menu): not approved.
                    answer.complete(false);
                    super.removed();
                }
            };
            mc.setScreen(screen);
            screen.setDelay(BUTTON_DELAY_TICKS);
            shown[0] = screen;
            return new JsonObject();
        });

        try {
            return answer.get(APPROVAL_WAIT_MS, TimeUnit.MILLISECONDS)
                    ? null
                    : "Not sent: the player did not approve it.";
        } catch (TimeoutException e) {
            // If a click wins the race with this timeout, the completed value stands.
            if (!answer.complete(false) && answer.join()) return null;
            return "Not sent: no answer in the game within " + (APPROVAL_WAIT_MS / 1000) + "s.";
        } finally {
            // Never leave a stale prompt up, for example after a timeout.
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                if (shown[0] != null && mc.screen == shown[0]) mc.setScreen(null);
            });
        }
    }

    private static JsonObject send(String cmd) throws Exception {
        long now = System.currentTimeMillis();
        RECENT.addLast(now);
        lastSentAt = now;

        List<String> replies;
        ChatCapture.begin();
        try {
            BridgeServer.onMain(() -> {
                var player = Minecraft.getInstance().player;
                if (player == null) throw new IllegalArgumentException("not in a world");
                player.connection.sendCommand(cmd);
                return new JsonObject();
            });

            long started = System.currentTimeMillis();
            while (System.currentTimeMillis() - started < MAX_WAIT_MS) {
                Thread.sleep(100);
                if (ChatCapture.count() > 0 && ChatCapture.idleMillis() >= QUIET_MS) break;
            }
        } finally {
            replies = ChatCapture.end();
        }

        JsonObject o = new JsonObject();
        o.addProperty("command", "/" + cmd);
        o.addProperty("sent", true);
        JsonArray arr = new JsonArray();
        replies.forEach(arr::add);
        o.add("replies", arr);
        if (replies.isEmpty()) {
            o.addProperty("note", "No reply captured. The command may have produced no output or the server was slow.");
        }
        return o;
    }
}
