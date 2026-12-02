# MC Bridge

An MCP server and Forge mod that let Claude see a running Minecraft 1.20.1 game:
blocks, entities, inventory, recipes, quests, AE2 screens, screenshots, logs and
crash reports. It can also highlight blocks and, when asked, control the player.
On servers that switch it on, ops can also read, change and delete files in the
server folder and upload mod jars (including a new MC Bridge). Level 4 players can
restart a dedicated server.

## Install

1. Download the `mc-bridge-<version>.zip` file from the
   [latest release](../../releases/latest) and unzip it.
2. Close Minecraft and double-click `Install.cmd` (or copy the jar in `mod/` into
   your `mods` folder yourself), or tell your Claude agent: "Read
   SETUP_FOR_CLAUDE.md and set up MC Bridge for me."
3. Start the game once, then start Claude. The jar contains the MCP server; the
   mod sets it up when the game starts.

Requirements: Windows, Minecraft 1.20.1 with Forge 47, and Claude Code or Claude
Desktop.

**Read [installer/README.txt](installer/README.txt) first.** It covers what the
tools can do to your game (op commands run without an in-game question), what is sent to
Claude, the permissive defaults of the optional server mod, and the risks of its
file access and mod upload.

## Layout

| Path | Contents |
|---|---|
| `src/` | Forge mod (Java) |
| `src/main/java/dev/mcbridge/mcp/` | MCP server. Runs outside the game: JDK and Gson only |
| `src/main/resources/mcbridge-mcp/tools.json` | Names, descriptions and schemas of the tools |
| `installer/` | Installer and instructions shipped in the release zip |

## Build

With JDK 17:

```powershell
.\gradlew.bat build
```

The jar is written to `build\libs\`.

To make the release zip, run `python scripts/package.py` after the build. The
`installer/` scripts run from that unzipped package, not from the repository.

## Releases

Every push to `main` builds the mod and publishes a new release tagged
`v<version>-build.<number>` (see `.github/workflows/release.yml`). To change the
version, update `mod_version` in `gradle.properties` and `VERSION` in
`McBridge.java`; packaging fails if they differ.
