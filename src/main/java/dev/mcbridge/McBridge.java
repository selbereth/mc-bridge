package dev.mcbridge;

import com.mojang.logging.LogUtils;
import dev.mcbridge.mcp.McpSetup;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MC Bridge. On a client it runs the local bridge for the MCP connector. On a server it is optional
 * and answers requests from clients, with permissions checked on the server. They only read, except for
 * the op-only file access, mod upload and restart that the server owner can switch on.
 */
@Mod(McBridge.MODID)
public class McBridge {
    public static final String MODID = "mcbridge";
    public static final String VERSION = "0.16.0";
    public static final Logger LOGGER = LogUtils.getLogger();

    public McBridge() {
        BridgeNet.register();
        MinecraftForge.EVENT_BUS.addListener(RestartCountdown::onServerTick);
        ModLoadingContext.get().registerConfig(ModConfig.Type.SERVER, BridgeConfig.SPEC);
        ModLoadingContext.get().registerConfig(ModConfig.Type.CLIENT, BridgeConfig.CLIENT_SPEC);
        // This event only fires on a client, so client classes are never touched on a server.
        FMLJavaModLoadingContext.get().getModEventBus().addListener(this::clientSetup);
    }

    private void clientSetup(FMLClientSetupEvent event) {
        // Never let a bridge failure take the game down.
        try {
            Highlighter.register();
            Controller.register();
            ScreenInput.register();
            BridgeServer.start();
        } catch (Throwable t) {
            LOGGER.error("MC Bridge failed to start; the game continues without it", t);
        }
        try {
            setUpMcpServer();
        } catch (Throwable t) {
            LOGGER.error("MC Bridge could not set up its MCP server", t);
        }
    }

    /** Puts the MCP server that Claude starts in place. See {@link McpSetup}. */
    private static void setUpMcpServer() {
        Path jar = ModList.get().getModFileById(MODID).getFile().getFilePath();
        if (!Files.isRegularFile(jar)) return; // a development run from class folders
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        // The Java that runs the game; java.exe rather than javaw.exe, which is meant for windows.
        Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java");
        // Only Windows keeps a running program's files from being replaced, so only there it needs a copy.
        for (String message : McpSetup.run(FMLPaths.GAMEDIR.get(), jar, java, windows, BridgeConfig.SETUP_CLAUDE.get())) {
            if (message.startsWith("!")) LOGGER.warn("MC Bridge: {}", message.substring(1));
            else LOGGER.info("MC Bridge: {}", message);
        }
    }
}
