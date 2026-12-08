package dev.mcbridge;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.event.TickEvent;

import java.util.concurrent.TimeUnit;

/**
 * Warns everyone in chat before a restart: at 1 minute, every 10 seconds after that, then each second
 * from 10. Counts real time, so a lagging server does not stretch it. Used on the server thread only,
 * apart from {@link #pending()}.
 */
final class RestartCountdown {
    static final int SECONDS = 60;
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    /** The server being counted down, or null. */
    private static volatile MinecraftServer server;
    private static long end;
    /** The seconds left when the tick last looked. */
    private static int last;

    private RestartCountdown() {}

    static boolean pending() {
        return server != null;
    }

    /** Stops the server after the given time; at once when it is 0. */
    static void start(MinecraftServer target, int seconds) {
        if (seconds <= 0) {
            target.halt(false);
            return;
        }
        server = target;
        end = System.nanoTime() + seconds * SECOND;
        last = seconds + 1;
    }

    static void onServerTick(TickEvent.ServerTickEvent event) {
        MinecraftServer target = server;
        if (event.phase != TickEvent.Phase.END || target == null) return;
        if (target != event.getServer()) return;
        int left = (int) Math.max(0, (end - System.nanoTime() + SECOND - 1) / SECOND);
        if (left >= last) return;
        // A slow tick can pass several warnings: send only the latest one.
        for (int s = Math.max(left, 1); s < last; s++) {
            if (s <= 10 || s % 10 == 0) {
                target.getPlayerList().broadcastSystemMessage(Component.literal(message(s)), false);
                break;
            }
        }
        last = left;
        if (left == 0) target.halt(false);
    }

    private static String message(int seconds) {
        if (seconds == 60) return "Server restarting in 1 minute";
        if (seconds >= 10) return "Server restarting in " + seconds + " seconds";
        return "Restarting in " + seconds;
    }
}
