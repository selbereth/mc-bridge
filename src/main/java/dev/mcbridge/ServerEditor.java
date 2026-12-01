package dev.mcbridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * Lists, reads, changes and deletes files inside the server folder, for ops. The permission check is
 * done by the caller (ServerApi); this class keeps every path inside the root, refuses the few paths that
 * would let a client change MC Bridge's own limits, and backs up a file before changing it. A deleted
 * file is moved to the backups.
 * Uses no Minecraft classes. Runs off the server thread.
 */
final class ServerEditor {
    static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final int MAX_READ_CHARS = 60_000;
    private static final int MAX_LIST = 500;
    static final String BACKUPS = "mcbridge-backups";
    /** The client side's token folder (single player and LAN hosts share it with the server). */
    private static final String BRIDGE_DIR = "mcbridge";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private ServerEditor() {}

    static JsonObject list(Path root, JsonObject args) throws IOException {
        Path base = realRoot(root);
        String given = text(args, "path");
        Path dir = given == null || given.isBlank() || given.trim().equals(".") ? base : resolve(base, given);
        if (!Files.isDirectory(dir)) throw new IllegalArgumentException("not a folder on the server");
        int offset = number(args, "offset");
        List<Path> all;
        try (Stream<Path> files = Files.list(dir)) {
            all = files.sorted().toList();
        }
        JsonArray entries = new JsonArray();
        for (Path p : all.stream().skip(offset).limit(MAX_LIST).toList()) {
            JsonObject e = new JsonObject();
            e.addProperty("name", p.getFileName().toString());
            boolean folder = Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS);
            e.addProperty("type", Files.isSymbolicLink(p) ? "link" : folder ? "folder" : "file");
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) e.addProperty("size_bytes", Files.size(p));
            entries.add(e);
        }
        JsonObject o = new JsonObject();
        o.addProperty("path", relative(base, dir));
        o.addProperty("total", all.size());
        o.addProperty("offset", offset);
        o.add("entries", entries);
        return o;
    }

    /** Text exactly as stored (nothing masked), so it can be matched when editing. */
    static JsonObject read(Path root, JsonObject args) throws IOException {
        Path base = realRoot(root);
        Path file = resolve(base, text(args, "path"));
        byte[] bytes = load(file);
        String full = decode(bytes);
        int offset = Math.min(number(args, "offset"), full.length());
        int end = Math.min(full.length(), offset + MAX_READ_CHARS);
        JsonObject o = new JsonObject();
        o.addProperty("path", relative(base, file));
        o.addProperty("sha256", sha256(bytes));
        o.addProperty("total_chars", full.length());
        o.addProperty("offset", offset);
        o.addProperty("text_truncated", end < full.length());
        o.addProperty("text", full.substring(offset, end));
        return o;
    }

    /** Replaces one exact piece of text that occurs exactly once. */
    static synchronized JsonObject edit(Path root, JsonObject args, boolean fullOp) throws IOException {
        Path base = realRoot(root);
        Path file = resolve(base, text(args, "path"));
        checkWritable(base, file, fullOp);
        byte[] before = load(file);
        String content = decode(before);
        String oldText = text(args, "old_text");
        String newText = text(args, "new_text");
        if (oldText == null || oldText.isEmpty()) throw new IllegalArgumentException("old_text is required");
        if (newText == null) throw new IllegalArgumentException("new_text is required");
        // Callers usually send \n; match a file that uses Windows line endings.
        if (content.contains("\r\n")) {
            oldText = oldText.replace("\r\n", "\n").replace("\n", "\r\n");
            newText = newText.replace("\r\n", "\n").replace("\n", "\r\n");
        }
        int at = content.indexOf(oldText);
        if (at < 0) throw new IllegalArgumentException("old_text was not found in the file");
        if (content.indexOf(oldText, at + 1) >= 0) {
            throw new IllegalArgumentException("old_text occurs more than once: include more surrounding text");
        }
        String after = content.substring(0, at) + newText + content.substring(at + oldText.length());
        return save(base, file, before, after);
    }

    /** Creates a file, or replaces one whose current sha256 the caller knows. */
    static synchronized JsonObject write(Path root, JsonObject args, boolean fullOp) throws IOException {
        Path base = realRoot(root);
        Path file = resolve(base, text(args, "path"));
        checkWritable(base, file, fullOp);
        String content = text(args, "content");
        if (content == null) throw new IllegalArgumentException("content is required");
        String expected = text(args, "expected_sha256");
        byte[] before = null;
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            before = load(file);
            decode(before); // never overwrite a binary file with text
            if (expected == null || !expected.trim().equalsIgnoreCase(sha256(before))) {
                throw new IllegalArgumentException("the file exists: read it and give its current sha256 as "
                        + "expected_sha256 (it may have changed since you read it)");
            }
        } else if (expected != null && !expected.isBlank()) {
            throw new IllegalArgumentException("expected_sha256 was given but the file does not exist");
        }
        return save(base, file, before, content);
    }

    /**
     * Deletes one file, by moving it to the backup folder, or one empty folder. Mod jars need the same
     * permission as uploading them, and the only MC Bridge jar in the mods folder stays.
     */
    static synchronized JsonObject delete(Path root, JsonObject args, boolean fullOp, boolean mayChangeMods)
            throws IOException {
        Path base = realRoot(root);
        String given = text(args, "path");
        Path file = resolve(base, given);
        // resolve() follows links, so look at the name as given: deleting must not hit the link's target.
        if (Files.isSymbolicLink(base.resolve(given.trim().replace('\\', '/')))) {
            throw new IllegalArgumentException("that is a link: links cannot be deleted");
        }
        checkProtected(base, file, fullOp);
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("no such file on the server");
        }
        String rel = relative(base, file);
        JsonObject o = new JsonObject();
        o.addProperty("path", rel);
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.delete(file);
            } catch (DirectoryNotEmptyException e) {
                throw new IllegalArgumentException("the folder is not empty: delete its files one by one first");
            }
            o.addProperty("deleted", true);
            return o;
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("that is not an ordinary file");
        }
        if (ModUpload.isLive(file)) throw new IllegalArgumentException("a mod upload in progress cannot be changed");
        Path relPath = base.relativize(file);
        boolean modJar = relPath.getNameCount() > 1 && relPath.getName(0).toString().equalsIgnoreCase("mods")
                && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar");
        if (modJar) {
            if (!mayChangeMods) {
                throw new IllegalArgumentException("deleting a mod jar needs modUpload = true and permission level 4");
            }
            if (ModUpload.isOnlyBridge(file)) {
                throw new IllegalArgumentException("that is the only MC Bridge jar there: replace it with a mod "
                        + "upload instead");
            }
        }
        // resolve() also proves that the backup folder has not been linked to somewhere else.
        Path backup = resolve(base, BACKUPS + "/" + LocalDateTime.now().format(STAMP) + "/" + rel);
        Files.createDirectories(backup.getParent());
        ModUpload.moveAway(file, backup, rel);
        o.addProperty("deleted", true);
        o.addProperty("backup", relative(base, backup));
        return o;
    }

    private static JsonObject save(Path base, Path file, byte[] before, String after) throws IOException {
        byte[] bytes = after.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) throw new IllegalArgumentException("the result is over the 1 MB limit");
        String rel = relative(base, file);
        String backup = null;
        if (before != null) {
            // resolve() also proves that the backup folder has not been linked to somewhere else.
            Path copy = resolve(base, BACKUPS + "/" + LocalDateTime.now().format(STAMP) + "/" + rel);
            Files.createDirectories(copy.getParent());
            Files.write(copy, before, java.nio.file.StandardOpenOption.CREATE_NEW);
            backup = relative(base, copy);
        }
        Files.createDirectories(file.getParent());
        // Write beside the target, then swap, so a watcher or a crash never sees half a file.
        Path temp = Files.createTempFile(file.getParent(), ".mcbridge-", ".tmp");
        try {
            keepPermissions(file, temp);
            Files.write(temp, bytes);
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
        JsonObject o = new JsonObject();
        o.addProperty("path", rel);
        o.addProperty("written", true);
        o.addProperty("created", before == null);
        o.addProperty("size_bytes", bytes.length);
        o.addProperty("sha256", sha256(bytes));
        if (backup != null) o.addProperty("backup", backup);
        return o;
    }

    /** A temp file starts private on Linux; give it the target's permissions (or normal ones if new). */
    private static void keepPermissions(Path target, Path temp) throws IOException {
        PosixFileAttributeView view = Files.getFileAttributeView(temp, PosixFileAttributeView.class);
        if (view == null) return; // Windows: the new file inherits the folder's permissions
        if (Files.exists(target)) {
            view.setPermissions(Files.getPosixFilePermissions(target));
        } else {
            view.setPermissions(java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        }
    }

    private static Path realRoot(Path root) throws IOException {
        return root.toAbsolutePath().normalize().toRealPath();
    }

    /**
     * Turns a path relative to the root into a real path, and refuses anything that leaves the root,
     * whether by name or through a link, or that reaches MC Bridge's token folder.
     */
    static Path resolve(Path base, String given) throws IOException {
        if (given == null || given.isBlank()) throw new IllegalArgumentException("path is required");
        String path = given.trim().replace('\\', '/');
        if (path.startsWith("/") || path.startsWith("~")) {
            throw new IllegalArgumentException("give a path relative to the server folder");
        }
        Path current = base;
        for (String part : path.split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            // ':' covers drive letters and NTFS streams; Windows drops trailing dots and spaces.
            if (part.equals("..") || part.indexOf(':') >= 0 || part.indexOf('\0') >= 0
                    || part.endsWith(".") || part.endsWith(" ")) {
                throw new IllegalArgumentException("not allowed in a path: " + part);
            }
            current = current.resolve(part);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                try {
                    current = current.toRealPath(); // follows links, and gives the true spelling
                } catch (IOException e) {
                    throw new IllegalArgumentException("cannot follow the link at " + part);
                }
                if (!current.startsWith(base)) {
                    throw new IllegalArgumentException("that path leads outside the server folder");
                }
            }
        }
        if (current.equals(base)) throw new IllegalArgumentException("path is required");
        String first = base.relativize(current).getName(0).toString();
        if (first.equalsIgnoreCase(BRIDGE_DIR)) {
            throw new IllegalArgumentException("the mcbridge folder holds a secret token and is off limits");
        }
        return current;
    }

    /**
     * What may be read but not changed: MC Bridge's own settings, jar, scripts and backups, the server
     * logs (they hold the record of these changes) and, below permission level 4, the op list.
     */
    private static void checkWritable(Path base, Path file, boolean fullOp) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.startsWith("mcbridge") && name.endsWith(".jar")) {
            throw new IllegalArgumentException("MC Bridge's jar cannot be edited: replace it with a mod upload");
        }
        if (name.startsWith(ModUpload.PART_PREFIX)) {
            throw new IllegalArgumentException("a mod upload in progress cannot be changed");
        }
        checkProtected(base, file, fullOp);
        if (Files.isDirectory(file)) throw new IllegalArgumentException("that is a folder");
    }

    /** What may be neither changed nor deleted. */
    private static void checkProtected(Path base, Path file, boolean fullOp) {
        Path rel = base.relativize(file);
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if ((name.startsWith("mcbridge-server") || name.startsWith("mcbridge-client")) && name.contains(".toml")) {
            throw new IllegalArgumentException("MC Bridge's own settings cannot be changed through MC Bridge");
        }
        if (rel.getName(0).toString().equalsIgnoreCase(BACKUPS)) {
            throw new IllegalArgumentException("backups are read-only");
        }
        String top = rel.getName(0).toString();
        if (top.equalsIgnoreCase("mc-bridge") || top.equalsIgnoreCase(".mcp.json")) {
            throw new IllegalArgumentException("MC Bridge's own scripts and setup cannot be changed through MC Bridge");
        }
        if (top.equalsIgnoreCase("logs")) {
            throw new IllegalArgumentException("server logs are read-only");
        }
        if (!fullOp && rel.getNameCount() == 1 && top.equalsIgnoreCase("ops.json")) {
            throw new IllegalArgumentException("only permission level 4 may change ops.json");
        }
    }

    private static byte[] load(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("no such file on the server");
        if (Files.size(file) > MAX_FILE_BYTES) throw new IllegalArgumentException("the file is over the 1 MB limit");
        return Files.readAllBytes(file);
    }

    /** Strict UTF-8, so that a file in any other form is refused instead of being damaged on save. */
    private static String decode(byte[] bytes) {
        try {
            String s = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (s.indexOf('\0') >= 0) throw new IllegalArgumentException("the file is binary, not text");
            return s;
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("the file is not UTF-8 text");
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String relative(Path base, Path p) {
        return base.relativize(p).toString().replace('\\', '/');
    }

    private static String text(JsonObject args, String name) {
        return args.has(name) && !args.get(name).isJsonNull() ? args.get(name).getAsString() : null;
    }

    private static int number(JsonObject args, String name) {
        String v = text(args, name);
        if (v == null || v.isBlank()) return 0;
        try {
            return Math.max(0, Integer.parseInt(v.trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + name + " must be an integer");
        }
    }
}
