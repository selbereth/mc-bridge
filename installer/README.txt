MC Bridge {{VERSION}}
===============

Lets Claude see your running Minecraft game (blocks, entities, inventory,
recipes, quests, AE2 screens, screenshots, logs and crash reports), highlight
blocks for you and, when you ask, control your character.

It is one file: a Forge mod that also contains the MCP server Claude talks
to. The server runs on a copy of the Java that runs your game; nothing else
is needed.
The mod is optional on servers (see below).

You need
--------
  - Windows
  - Minecraft 1.20.1 with Forge 47 (made with Forge 47.4.28)
  - Claude Code, or the Claude Desktop app

Install or upgrade
------------------
  1. Close Minecraft and Claude.
  2. Put mod\mcbridge-{{VERSION}}.jar in your modpack's mods folder and delete any
     older mcbridge jar there. Or unzip this whole folder and double-click
     Install.cmd, which does the same (it moves an older jar to
     mcbridge\old-mods). If Windows warns about a downloaded file, read
     install.ps1 first if you want to see what it does.
  3. Start the game and join a world or server.

When the game starts, the mod writes these on your computer (never on a
server):
  <instance>\mcbridge\mcp-launcher.jar  what Claude starts
  <instance>\mcbridge\mcp-<version>-<code>.jar
                                        a copy of the mod: the MCP server
  <instance>\mcbridge\gson-<code>.jar   a library it needs
  <instance>\mcbridge\mcp-current.txt   which of these the launcher uses
  <instance>\mcbridge\java\            a copy of the game's Java (about
                                        90 MB) that runs the MCP server, so
                                        the game launcher can update its
                                        own Java while Claude is open; it is
                                        replaced when that Java changes
  <instance>\mcbridge\claude_desktop_config_snippet.json
  <instance>\.mcp.json                  the "mc-bridge" entry (other servers
                                        in it are kept; the old file is saved
                                        as .mcp.json.bak)
You may change the "mc-bridge" entry, for example its memory limit: the mod
only corrects the launcher path, and the Java path if that program is gone
or is one the mod chose (the game's Java or a copy in mcbridge). To
keep the mod away from .mcp.json, set "setUpClaude = false" in
<instance>\config\mcbridge-client.toml. An "mc-bridge" entry that starts
something else is left alone.

Coming from 0.10.0 or older: .mcp.json is updated for you, and the mc-bridge
folder can be deleted. Python is no longer used.

Connect Claude
--------------
Claude Code:
  Start the game once first. Then open Claude Code in your instance folder and
  approve the "mc-bridge" server when asked. Then ask: "check the game status".

Claude Desktop:
  Settings > Developer > Edit Config. Copy the "mc-bridge" entry from
  <instance>\mcbridge\claude_desktop_config_snippet.json into "mcpServers",
  replacing an older one. If the config has no "mcpServers" yet, add the whole
  block inside the outer braces. Save, then quit Claude Desktop completely and
  reopen it.

After an update
---------------
Start the game, then restart Claude. Until then Claude keeps running the old
server; "check the game status" says so. The configuration stays the same, also
for Claude Desktop. Old copies are removed once nothing uses them.

Coming from 0.13.0 or older with Claude Desktop: copy the "mc-bridge" entry
from the snippet again. Its command is now <instance>\mcbridge\java\bin\java.exe
instead of the game's own Java, which the game launcher could not update while
Claude was open.

If the instance path holds a ";" or characters your Windows language cannot
show, the server only works with Claude Code opened in the instance folder.

What it can do to your game
---------------------------
  - Reading changes nothing. Highlight boxes show only on your screen.
  - PLAYER CONTROL: Claude can move and turn your character, use items, attack
    and break blocks. There is no Yes/No screen for this. Press Backspace in the
    game to stop it. Your character can get hurt. If your Claude app asks before
    using a tool, think before always allowing control_player.
  - MENUS: Claude can click, scroll, type and press keys in any screen, so it
    can craft, move or throw away items, change settings or disconnect. There
    is no Yes/No screen for this, and it can also press the buttons of the
    askInGame screen described below. Press Backspace in the game to stop it.
    If your Claude app asks before using a tool, think before always allowing
    use_screen.
  - JAVA: java_reflect lets Claude look into and call any Java code in your
    running game. That means it can do anything the game itself can on your
    PC: read, change and delete files, run programs and reach your Minecraft
    login token. There is no Yes/No screen, and askInGame does not limit it.
    Text other people write in the game could try to trick Claude into misusing
    it. Holding Backspace refuses new calls but cannot interrupt one. If your
    Claude app asks before using a tool, think before always allowing it.
    Readable Minecraft names are optional: put an SRG-to-official TSRG file at
    <instance>\mcbridge
ames.tsrg.
  - COMMANDS, chat messages, changes to and deletion of server files, mod
    uploads and server restarts (see below) happen at once. The mod does not
    ask. Claude is told that a change needs your okay (asking for it counts)
    and to check with you in the chat when it is risky and you did not clearly
    ask for it, but that is an instruction to Claude, not a lock. If your Claude
    app asks before using a tool, think before always allowing these.
  - To get a Yes/No screen in the game before each of them, set
    "askInGame = true" in <instance>\config\mcbridge-client.toml. A short list
    of read-only commands is never asked about. Limits on how often commands and
    chat are sent apply either way.
  - Commands run as you, with your server permissions. read_block_entity_full
    needs op.
  - Check that your server's rules allow this kind of mod. Automating your
    character is often forbidden.

Server mod (optional)
---------------------
  You can join servers without installing anything on them. Tools whose names
  start with "server_", and read_ae2_network, need the same jar in the server's
  mods folder (restart the server). They only read, unless the server owner
  switches on file access, mod upload or restart (below).

  Server owners: by default EVERY player with the mod can read any loaded block's
  contents, and the server's logs and crash reports (these can include other
  players' chat, names, commands and positions). To limit non-ops, edit
  <world>\serverconfig\mcbridge-server.toml: allowNonOps, nonOpRange,
  nonOpBlockData, nonOpLogs. "enabled = false" turns the server part off.

Server mod upload (off by default)
----------------------------------
  Set "modUpload = true" in <world>\serverconfig\mcbridge-server.toml to let
  players with permission level 4 send a mod jar from their computer into the
  server's mods folder, and replace one there.

  - WARNING: a mod can run any code on the server machine. Switch this on only
    if you trust every level 4 player, and whatever AI they connect, with that
    machine.
  - The player is asked in the game only if they set askInGame. The server
    itself relies only on the permission check.
  - Restart the server for the mod to load. Dependencies and versions are not
    checked, so a wrong jar can stop the server from starting.
  - A replaced jar is moved to <server>\mcbridge-backups\. A jar that provides a
    mod already installed is refused unless it replaces that file.
  - A server on Windows locks the jars it has loaded, so replacing one fails
    there and changes nothing. Adding a new mod works.
  - MC Bridge can update itself: upload the new jar with the old one as the file
    it replaces. Only a complete MC Bridge jar is accepted, but it is not checked
    that it works. If the server then fails to start, restore the old jar from
    mcbridge-backups by hand. Up to 128 MB per jar.

Server file access (off by default)
-----------------------------------
  Set "fileAccess = true" in <world>\serverconfig\mcbridge-server.toml to let
  ops list, read, create and change text files anywhere in the server folder, and
  delete files there.
  "fileAccessLevel" is the op level needed (default 4).

  - WARNING: this includes scripts, startup files and server.properties with its
    passwords. Whoever can change them can in effect run code on the server
    machine. Switch it on only if you trust every op at that level, and whatever
    AI they connect.
  - The player making a change is asked in the game only if they set
    askInGame, so the server itself relies only on the op check.
  - The old file is copied to <server>\mcbridge-backups\ first, and every file
    request that reaches the server is written to its log. Delete old backups
    yourself.
  - Off limits: changing MC Bridge's settings, .mcp.json or backups, the logs
    folder, and anything in the mcbridge token folder. Only level 4 may change or
    delete ops.json. Someone who can edit scripts or startup files
    could still get around these limits. Nothing outside the server folder is reachable.
    Links that lead outside it are refused.
  - Reading and editing: text files only (UTF-8, up to 1 MB), about 30 KB of
    text per change. No renaming.
  - Deleting: one file of any kind, or one empty folder, per request. A file is
    moved to mcbridge-backups, so it still uses disk space. Deleting a jar in
    mods also needs modUpload and level 4. The only MC Bridge jar there stays.
  - In single player and LAN worlds the "server folder" is your instance folder.

Server restart
--------------
  Players with permission level 4 can restart a dedicated server.

  - MC Bridge only stops the server (it saves first). Something else must start
    it again: a Docker restart policy such as "unless-stopped" or "always" (not
    "on-failure"), a hosting panel, or a loop in the start script. Without that
    the server stays down.
  - Everyone is disconnected. If anyone besides you is on, they are warned in
    chat 1 minute ahead, every 10 seconds after that, and each second from 10.

Privacy
-------
  - On your computer the mod listens only locally and requires a secret token,
    created on first launch in <instance>\mcbridge\token.txt. Do not share it.
  - Whatever Claude reads is sent to Claude. That includes screenshots (with any
    chat on screen), logs, config files and scripts, which can contain secrets.
    IPv4 addresses are masked in text from files; server host names are not.

Turn off or remove
------------------
  Turn off: create an empty file named DISABLE (no extension) in
  <instance>\mcbridge\. Delete it to turn the bridge back on.

  Remove: close the game and Claude, delete mods\mcbridge-{{VERSION}}.jar, the
  mcbridge folder, and the "mc-bridge" entry in .mcp.json (and in the Claude
  Desktop config if you added it).

Problems
--------
  "MC Bridge files not found"  Start the game once with the mod installed.
  "Cannot reach the game"      The game must be running.
  available=false              The server does not have the mod.
  Server missing in Claude     Start the game once, then restart Claude. Search
                               logs\latest.log for "MC Bridge".
  Moved the instance folder    Start the game once, then restart Claude.
