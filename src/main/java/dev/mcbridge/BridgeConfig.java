package dev.mcbridge;

import net.minecraftforge.common.ForgeConfigSpec;

/**
 * Server settings, written to <world>/serverconfig/mcbridge-server.toml, where the server alone decides,
 * and the player's own settings, written to config/mcbridge-client.toml.
 */
final class BridgeConfig {
    static final ForgeConfigSpec SPEC;
    static final ForgeConfigSpec CLIENT_SPEC;
    static final ForgeConfigSpec.BooleanValue REQUIRE_APPROVAL;
    static final ForgeConfigSpec.BooleanValue SETUP_CLAUDE;
    static final ForgeConfigSpec.BooleanValue ENABLED;
    static final ForgeConfigSpec.BooleanValue ALLOW_NON_OPS;
    static final ForgeConfigSpec.IntValue NON_OP_RANGE;
    static final ForgeConfigSpec.IntValue OP_LEVEL;
    static final ForgeConfigSpec.BooleanValue NON_OP_BLOCK_DATA;
    static final ForgeConfigSpec.BooleanValue NON_OP_LOGS;
    static final ForgeConfigSpec.BooleanValue FILE_ACCESS;
    static final ForgeConfigSpec.IntValue FILE_ACCESS_LEVEL;
    static final ForgeConfigSpec.BooleanValue MOD_UPLOAD;
    static final ForgeConfigSpec.BooleanValue SERVER_RESTART;

    static {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        ENABLED = b.comment("Answer MC Bridge requests at all.")
                .define("enabled", true);
        ALLOW_NON_OPS = b.comment("Let players who are not op read through MC Bridge. They can never change anything through it.")
                .define("allowNonOps", true);
        NON_OP_RANGE = b.comment("0 lets non-ops read any loaded block in any dimension.",
                        "A higher number limits them to blocks that close to them, in their own dimension.")
                .defineInRange("nonOpRange", 0, 0, 1024);
        OP_LEVEL = b.comment("Permission level that counts as op. The limits below do not apply to ops.")
                .defineInRange("opLevel", 2, 1, 4);
        NON_OP_BLOCK_DATA = b.comment("Let non-ops read the saved data (contents, settings) of blocks.",
                        "Vanilla only lets ops do this, with /data.")
                .define("nonOpBlockData", true);
        NON_OP_LOGS = b.comment("Let non-ops read the server logs and crash reports. These can show other players'",
                        "chat, names, commands and positions. IPv4 addresses are masked.")
                .define("nonOpLogs", true);
        FILE_ACCESS = b.comment("Let ops list, read, create, change and delete files in the server folder through MC Bridge.",
                        "This includes configs, scripts and server.properties with its passwords. Whoever can change",
                        "these files can in effect run code on the server, so only switch it on if you trust every op",
                        "at the level below.")
                .define("fileAccess", false);
        FILE_ACCESS_LEVEL = b.comment("Permission level needed for fileAccess. Never lower than opLevel.")
                .defineInRange("fileAccessLevel", 4, 2, 4);
        MOD_UPLOAD = b.comment("Let players with permission level 4 upload mod jars into the server's mods folder, and replace",
                        "ones there, including MC Bridge itself. With fileAccess they may also delete mod jars. A mod can",
                        "run any code on the server machine, so only switch it on if you trust every such player with",
                        "that machine.")
                .define("modUpload", false);
        SERVER_RESTART = b.comment("Let players with permission level 4 restart a dedicated server through MC Bridge. MC Bridge",
                        "only stops it: something else must start it again, such as a Docker restart policy, a hosting",
                        "panel or a loop in the start script. Without that the server stays down.")
                .define("serverRestart", false);
        SPEC = b.build();

        ForgeConfigSpec.Builder c = new ForgeConfigSpec.Builder();
        REQUIRE_APPROVAL = c.comment("Ask with a Yes/No screen before MC Bridge sends a cheat command or a chat message, changes",
                        "or deletes a file on a server, uploads a mod to it or restarts it. false lets the AI do all of these at once, with your permissions,",
                        "for example to run a bot.")
                .define("requireApproval", true);
        SETUP_CLAUDE = c.comment("Add the MC Bridge MCP server to <instance>/.mcp.json (used by Claude Code) when the game",
                        "starts. false leaves that file alone.")
                .define("setUpClaude", true);
        CLIENT_SPEC = c.build();
    }

    private BridgeConfig() {}
}
