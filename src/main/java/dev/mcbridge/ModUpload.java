package dev.mcbridge;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Receives a mod jar in pieces and puts it in the server's mods folder. The permission check is done by
 * the caller (ServerApi). The jar is collected in a file that Forge ignores and only becomes a mod once
 * all of it has arrived with the announced SHA-256. A jar it replaces is moved to the backup folder.
 * Nothing is loaded until the server restarts. MC Bridge's own jar can be replaced too, but only by
 * another MC Bridge jar. Uses no Minecraft classes. Runs off the server thread.
 */
final class ModUpload {
    static final long MAX_BYTES = 128L * 1024 * 1024;
    /** One piece, small enough that its base64 text fits in one packet to the server. */
    static final int CHUNK_BYTES = 22_500;
    private static final int MAX_SESSIONS = 2;
    private static final long IDLE_MS = 120_000;
    private static final long SPARE_DISK_BYTES = 64L * 1024 * 1024;
    private static final int MAX_TOML_BYTES = 1024 * 1024;
    static final String PART_PREFIX = ".mcbridge-upload-";
    private static final String PART_SUFFIX = ".part";
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DEVICE = Pattern.compile("(?i)(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?");
    /** One upload per player. */
    private static final Map<String, Session> SESSIONS = new HashMap<>();

    private static final class Session {
        String id;
        String name;
        String replaces;
        long size;
        long received;
        long touched;
        String sha256;
        Path part;
        OutputStream out;
    }

    private ModUpload() {}

    /** A plain file name of a mod jar that may be uploaded or replaced; throws if it is anything else. */
    static String checkName(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("a jar file name is required");
        boolean bad = name.length() > 150 || !name.equals(name.strip()) || name.startsWith(".")
                || !name.toLowerCase(Locale.ROOT).endsWith(".jar") || DEVICE.matcher(name).matches()
                || name.codePoints().anyMatch(c -> "/\\:*?\"<>|§".indexOf(c) >= 0
                        || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT);
        if (bad) throw new IllegalArgumentException("not a usable jar file name: it must be a plain name ending in .jar");
        return name;
    }

    static synchronized JsonObject begin(Path root, String owner, JsonObject args) throws IOException {
        String name = checkName(text(args, "name"));
        String old = text(args, "replaces");
        if (old != null) checkName(old);
        String sha256 = String.valueOf(text(args, "sha256")).toLowerCase(Locale.ROOT);
        if (!SHA256.matcher(sha256).matches()) throw new IllegalArgumentException("sha256 is required");
        long size = number(args, "size");
        if (size < 1 || size > MAX_BYTES) {
            throw new IllegalArgumentException("a mod must be between 1 byte and " + (MAX_BYTES >> 20) + " MB");
        }
        Path base = base(root);
        Path mods = modsFolder(base);
        checkTargets(base, name, old);

        drop(owner);
        expire(mods);
        if (SESSIONS.size() >= MAX_SESSIONS) {
            throw new IllegalArgumentException("too many uploads are running: try again later");
        }
        if (Files.getFileStore(mods).getUsableSpace() < size + SPARE_DISK_BYTES) {
            throw new IllegalArgumentException("not enough disk space on the server");
        }
        Session s = new Session();
        s.id = UUID.randomUUID().toString();
        s.name = name;
        s.replaces = old;
        s.size = size;
        s.sha256 = sha256;
        s.part = mods.resolve(PART_PREFIX + s.id + PART_SUFFIX);
        s.out = Files.newOutputStream(s.part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        s.touched = System.currentTimeMillis();
        SESSIONS.put(owner, s);

        JsonObject o = new JsonObject();
        o.addProperty("upload", s.id);
        o.addProperty("path", "mods/" + name);
        if (old != null) o.addProperty("replaces", "mods/" + old);
        o.addProperty("size_bytes", size);
        o.addProperty("sha256", sha256);
        return o;
    }

    /** The next piece. Pieces come in order; any mistake ends the upload. */
    static synchronized JsonObject chunk(String owner, JsonObject args) throws IOException {
        Session s = session(owner, args);
        boolean kept = false;
        try {
            String data = text(args, "data");
            if (data == null || data.length() > (CHUNK_BYTES + 2) / 3 * 4) {
                throw new IllegalArgumentException("bad upload piece for " + s.name);
            }
            byte[] bytes = Base64.getDecoder().decode(data);
            if (number(args, "offset") != s.received || bytes.length == 0 || s.received + bytes.length > s.size) {
                throw new IllegalArgumentException("upload piece of " + s.name + " is out of order or too long");
            }
            s.out.write(bytes);
            s.received += bytes.length;
            s.touched = System.currentTimeMillis();
            kept = true;
            JsonObject o = new JsonObject();
            o.addProperty("received", s.received);
            return o;
        } finally {
            if (!kept) drop(owner);
        }
    }

    /** Checks the whole jar and installs it. */
    static synchronized JsonObject finish(Path root, String owner, JsonObject args) throws IOException {
        Session s = session(owner, args);
        try {
            s.out.close();
            if (s.received != s.size) {
                throw new IllegalArgumentException(s.name + " is incomplete: " + s.received + " of " + s.size + " bytes");
            }
            // Of the file as it now is on disk, not of the pieces as they came.
            if (!hash(s.part).equals(s.sha256)) {
                throw new IllegalArgumentException(s.name + " arrived damaged: its SHA-256 differs");
            }
            Path base = base(root);
            Path mods = modsFolder(base);
            // Checked again: the folder may have changed while the pieces arrived.
            checkTargets(base, s.name, s.replaces);
            Path target = ServerEditor.resolve(base, "mods/" + s.name);
            Path old = s.replaces == null ? null : ServerEditor.resolve(base, "mods/" + s.replaces);

            Jar jar = inspect(s.part);
            if (jar == null) throw new IllegalArgumentException(s.name + " is not a readable jar file");
            // Replacing MC Bridge with anything else would cut off every client, with no way back from here.
            Jar replaced = old == null ? null : inspect(old);
            if ((jar.isBridge || replaced != null && replaced.isBridge) && !jar.isWholeBridge) {
                throw new IllegalArgumentException("the MC Bridge mod can only be replaced by a complete MC Bridge jar");
            }
            checkDuplicates(mods, old, jar.modIds);

            Path backup = null;
            if (old != null) {
                backup = ServerEditor.resolve(base, ServerEditor.BACKUPS + "/" + LocalDateTime.now().format(STAMP)
                        + "/mods/" + s.replaces);
                Files.createDirectories(backup.getParent());
                moveAway(old, backup, "mods/" + s.replaces);
            }
            boolean installed = false;
            try {
                // An atomic move can overwrite on some systems, so look first.
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalArgumentException("mods/" + s.name + " already exists");
                }
                move(s.part, target);
                installed = true;
            } finally {
                if (!installed && backup != null) move(backup, old);
            }

            JsonObject o = new JsonObject();
            o.addProperty("path", "mods/" + s.name);
            o.addProperty("installed", true);
            o.addProperty("size_bytes", s.size);
            o.addProperty("sha256", s.sha256);
            if (backup != null) {
                o.addProperty("replaced", "mods/" + s.replaces);
                o.addProperty("backup", base.relativize(backup).toString().replace('\\', '/'));
            }
            JsonArray ids = new JsonArray();
            jar.modIds.forEach(ids::add);
            o.add("mod_ids", ids);
            if (jar.isBridge) o.addProperty("mc_bridge_update", true);
            o.addProperty("note", jar.isBridge
                    ? "This is MC Bridge itself. The new version runs after a server restart. If the server does not "
                            + "start or MC Bridge is missing then, restore the backup by hand."
                    : jar.modIds.isEmpty()
                    ? "This jar names no Forge mod (no META-INF/mods.toml): check that it is meant for this server. "
                            + "It takes effect after a server restart."
                    : "It takes effect after a server restart. Required dependencies and versions were not checked.");
            return o;
        } finally {
            drop(owner);
        }
    }

    static synchronized JsonObject abort(String owner) {
        drop(owner);
        JsonObject o = new JsonObject();
        o.addProperty("aborted", true);
        return o;
    }

    /** The name may only be taken by the jar being replaced, and that jar must be an ordinary mod. */
    private static void checkTargets(Path base, String name, String old) throws IOException {
        Path target = ServerEditor.resolve(base, "mods/" + name);
        Path replaced = null;
        if (old != null) {
            replaced = ServerEditor.resolve(base, "mods/" + old);
            if (!Files.isRegularFile(base.resolve("mods").resolve(old), LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("there is no ordinary file mods/" + old + " to replace");
            }
            // The real name, in case the one given was a short or differently written form of it.
            checkName(replaced.getFileName().toString());
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (replaced == null || !Files.isSameFile(target, replaced))) {
            throw new IllegalArgumentException("mods/" + name + " already exists: to replace it, give it as replaces");
        }
    }

    /** Forge refuses to start with two jars that provide the same mod. */
    private static void checkDuplicates(Path mods, Path replaced, Set<String> ids) throws IOException {
        if (ids.isEmpty()) return;
        List<Path> jars;
        try (Stream<Path> files = Files.list(mods)) {
            jars = files.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .filter(Files::isRegularFile).sorted().toList();
        }
        for (Path other : jars) {
            if (replaced != null && Files.isSameFile(other, replaced)) continue;
            Jar jar = inspect(other);
            if (jar == null) continue;
            for (String id : jar.modIds) {
                if (ids.contains(id)) {
                    throw new IllegalArgumentException("mod " + id + " is already in mods/" + other.getFileName()
                            + ": upload again with that file as replaces");
                }
            }
        }
    }

    private record Jar(Set<String> modIds, boolean isBridge, boolean isWholeBridge) {}

    /** True for a part file that an upload is still writing. */
    static synchronized boolean isLive(Path file) {
        return SESSIONS.values().stream().anyMatch(s -> s.part.getFileName().equals(file.getFileName()));
    }

    /** True while an upload is still sending. */
    static synchronized boolean busy() {
        long old = System.currentTimeMillis() - IDLE_MS;
        return SESSIONS.values().stream().anyMatch(s -> s.touched >= old);
    }

    /** True if this is an MC Bridge jar and no complete one lies beside it. */
    static boolean isOnlyBridge(Path file) throws IOException {
        Jar jar = inspect(file);
        if (jar == null || !jar.isBridge) return false;
        List<Path> beside;
        try (Stream<Path> files = Files.list(file.getParent())) {
            beside = files.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar"))
                    .filter(Files::isRegularFile).toList();
        }
        for (Path other : beside) {
            if (Files.isSameFile(other, file)) continue;
            Jar found = inspect(other);
            if (found != null && found.isWholeBridge) return false;
        }
        return true;
    }

    /** The mods a jar names, or null if it cannot be read as a jar. */
    private static Jar inspect(Path file) {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Set<String> ids = new LinkedHashSet<>();
            ZipEntry toml = zip.getEntry("META-INF/mods.toml");
            if (toml != null) {
                try (InputStream in = zip.getInputStream(toml)) {
                    byte[] bytes = in.readNBytes(MAX_TOML_BYTES);
                    UnmodifiableConfig config = new TomlParser().parse(
                            new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8));
                    Object mods = config.get("mods");
                    if (mods instanceof List<?> list) {
                        for (Object mod : new ArrayList<Object>(list)) {
                            if (mod instanceof UnmodifiableConfig m && m.get("modId") instanceof String id) ids.add(id);
                        }
                    }
                } catch (RuntimeException e) {
                    // A broken mods.toml names no mods.
                }
            }
            boolean id = ids.contains("mcbridge");
            boolean code = zip.getEntry("dev/mcbridge/McBridge.class") != null;
            return new Jar(ids, id || code, id && code);
        } catch (IOException e) {
            return null;
        }
    }

    /** Windows keeps a loaded jar locked, so it cannot be replaced while the server runs there. */
    static void moveAway(Path old, Path backup, String name) throws IOException {
        try {
            try {
                Files.move(old, backup, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.copy(old, backup);
                boolean removed = false;
                try {
                    Files.delete(old);
                    removed = true;
                } finally {
                    if (!removed) Files.delete(backup);
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("could not move " + name + " away, so nothing was changed. A "
                    + "server on Windows locks the files it has open, such as loaded jars: stop it and do this "
                    + "by hand");
        }
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to);
        }
    }

    private static Session session(String owner, JsonObject args) {
        Session s = SESSIONS.get(owner);
        if (s == null || !s.id.equals(text(args, "upload"))) {
            throw new IllegalArgumentException("no such upload: it failed, expired or was replaced");
        }
        return s;
    }

    private static void drop(String owner) {
        Session s = SESSIONS.remove(owner);
        if (s == null) return;
        try {
            s.out.close();
            Files.deleteIfExists(s.part);
        } catch (IOException e) {
            // A leftover is removed by a later upload; Forge ignores it.
        }
    }

    /** Ends uploads that stopped sending, and removes files left by an earlier run of the server. */
    private static void expire(Path mods) throws IOException {
        long old = System.currentTimeMillis() - IDLE_MS;
        for (String owner : List.copyOf(SESSIONS.keySet())) {
            if (SESSIONS.get(owner).touched < old) drop(owner);
        }
        Set<Path> live = new java.util.HashSet<>();
        SESSIONS.values().forEach(s -> live.add(s.part.getFileName()));
        List<Path> parts;
        try (Stream<Path> files = Files.list(mods)) {
            parts = files.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith(PART_PREFIX) && n.endsWith(PART_SUFFIX);
            }).toList();
        }
        for (Path p : parts) {
            FileTime changed = Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS);
            if (!live.contains(p.getFileName()) && changed.toMillis() < old) Files.deleteIfExists(p);
        }
    }

    private static Path base(Path root) throws IOException {
        return root.toAbsolutePath().normalize().toRealPath();
    }

    private static Path modsFolder(Path base) throws IOException {
        Path mods = ServerEditor.resolve(base, "mods");
        if (!Files.isDirectory(mods)) throw new IllegalArgumentException("the server has no mods folder");
        return mods;
    }

    static String hash(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        byte[] buffer = new byte[65536];
        try (InputStream in = Files.newInputStream(file)) {
            for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String text(JsonObject args, String name) {
        return args.has(name) && !args.get(name).isJsonNull() ? args.get(name).getAsString() : null;
    }

    private static long number(JsonObject args, String name) {
        try {
            return Long.parseLong(String.valueOf(text(args, name)));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("parameter " + name + " must be an integer");
        }
    }
}
