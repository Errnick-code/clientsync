package dev.errnicraft.clientsync.server;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.errnicraft.clientsync.model.ManifestCodec;
import dev.errnicraft.clientsync.model.ManifestFile;
import dev.errnicraft.clientsync.model.ManifestMod;
import dev.errnicraft.clientsync.model.ManifestRemoved;
import dev.errnicraft.clientsync.model.SyncManifest;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ManifestBuilder {

    private static final Logger LOGGER = LoggerFactory.getLogger("ClientSync/Manifest");
    private static final Gson GSON = new Gson();

    public static class ModEntry {
        public String mod_id;
        public String version;
        public String hash;
        public String path;
        public String file_name;
        public long size;
    }

    public static class FileEntry {
        public String path;
        public String hash;
        public long size;
    }

    public static class Manifest {
        public String folder;
        public List<ModEntry> mods;
        public List<FileEntry> files;
    }

    public static class GlobalManifest {
        public List<FileEntry> files = new ArrayList<>();
    }

    public static class RemovedEntry {
        public String category;
        public String key;
        public String fileName;
    }

    public static class RemovedManifest {
        public List<RemovedEntry> removed = new ArrayList<>();
    }

    private final Path serverDir;

    public ManifestBuilder(Path serverDir) {
        this.serverDir = serverDir;
    }

    public Path clientDir() {
        return serverDir.resolve("clientsync/client");
    }

    public Path manifestsDir() {
        return serverDir.resolve("clientsync/manifests");
    }

    private static final Object REBUILD_LOCK = new Object();
    private static String lastFreshKey;

    public static void ensureFresh(Path serverDir) {
        synchronized (REBUILD_LOCK) {
            try {
                String key = freshKey(serverDir);
                if (key.equals(lastFreshKey)) return;
                new ManifestBuilder(serverDir).rebuildLocked(key);
                LOGGER.info("[ClientSync] Client folder changed, manifests rebuilt");
            } catch (Exception e) {
                LOGGER.error("[ClientSync] Manifest auto-rebuild failed", e);
            }
        }
    }

    private static String freshKey(Path serverDir) throws IOException {
        return serverDir + "|" + fingerprint(serverDir.resolve("clientsync/client"));
    }

    private static String fingerprint(Path clientDir) throws IOException {
        if (!Files.isDirectory(clientDir)) return "absent";
        StringBuilder sb = new StringBuilder();
        try (var stream = Files.walk(clientDir)) {
            for (Path f : stream.filter(Files::isRegularFile).sorted().toList()) {
                sb.append(clientDir.relativize(f).toString().replace('\\', '/'))
                        .append('|').append(Files.size(f))
                        .append('|').append(Files.getLastModifiedTime(f).toMillis())
                        .append('\n');
            }
        }
        return sb.toString();
    }

    private static void writeBytes(Path file, byte[] value) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, value);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public void rebuild() throws IOException {
        rebuild(null);
    }

    public void rebuild(ServerConfig config) throws IOException {
        synchronized (REBUILD_LOCK) {
            rebuildLocked(freshKey(serverDir));
        }
    }

    private void rebuildLocked(String freshKey) throws IOException {
        Path clientDir = clientDir();
        Path manifestsDir = manifestsDir();

        if (!Files.exists(clientDir)) {
            Files.createDirectories(clientDir);
        }
        Files.createDirectories(manifestsDir);

        java.util.Map<String, String> previousModIdToFileName = readPreviousModIds(manifestsDir);
        java.util.Map<String, java.util.Set<String>> previousFilesByFolder = readPreviousFilePaths(manifestsDir);

        GlobalManifest global = new GlobalManifest();
        if (Files.exists(clientDir)) {
            try (var stream = Files.list(clientDir)) {
                List<Path> entries = stream.toList();
                for (Path entry : entries) {
                    if (Files.isRegularFile(entry)) {
                        FileEntry fe = new FileEntry();
                        fe.path = entry.getFileName().toString();
                        fe.hash = sha256(entry);
                        fe.size = Files.size(entry);
                        global.files.add(fe);
                    }
                }
            }
        }
        writeBytes(manifestsDir.resolve("global.msgpack"), ManifestCodec.global(toModelFiles(global.files)));

        java.util.Set<String> currentModIds = new java.util.HashSet<>();
        java.util.Map<String, java.util.Set<String>> currentFilesByFolder = new java.util.HashMap<>();
        boolean modsFolderPresent = false;

        if (Files.exists(clientDir)) {
            try (var stream = Files.list(clientDir)) {
                List<Path> dirs = stream.filter(Files::isDirectory).toList();
                for (Path dir : dirs) {
                    String folderName = dir.getFileName().toString();
                    if (folderName.equals("mods")) {
                        modsFolderPresent = true;
                        List<ModEntry> mods = buildModsManifest(dir, manifestsDir);
                        for (ModEntry me : mods) currentModIds.add(me.mod_id);
                    } else {
                        java.util.Set<String> paths = buildFileManifest(folderName, dir, manifestsDir);
                        currentFilesByFolder.put(folderName, paths);
                    }
                }
            }
        }

        if (!modsFolderPresent) {
            writeBytes(manifestsDir.resolve("mods.msgpack"),
                    ManifestCodec.manifest("mods", new ArrayList<>(), new ArrayList<>()));
        }

        try (var stream = Files.list(manifestsDir)) {
            for (Path file : stream.filter(Files::isRegularFile).toList()) {
                String name = file.getFileName().toString();
                if (!isManifestFile(name) || isSpecialName(name)) continue;
                try {
                    String folder = baseName(name);
                    if (currentFilesByFolder.containsKey(folder)) continue;
                    writeBytes(manifestsDir.resolve(folder + ".msgpack"),
                            ManifestCodec.manifest(folder, null, new ArrayList<>()));
                } catch (Exception ignored) {}
            }
        }

        cleanupJsonManifests(manifestsDir);

        java.util.List<RemovedEntry> newlyRemoved = new ArrayList<>();

        if (modsFolderPresent || !previousModIdToFileName.isEmpty()) {
            for (var entry : previousModIdToFileName.entrySet()) {
                if (!currentModIds.contains(entry.getKey())) {
                    RemovedEntry re = new RemovedEntry();
                    re.category = "MOD";
                    re.key = entry.getKey();
                    re.fileName = entry.getValue();
                    newlyRemoved.add(re);
                }
            }
        }

        for (var folderEntry : previousFilesByFolder.entrySet()) {
            String folder = folderEntry.getKey();
            java.util.Set<String> currentPaths = currentFilesByFolder.getOrDefault(folder, java.util.Set.of());
            for (String oldPath : folderEntry.getValue()) {
                if (!currentPaths.contains(oldPath)) {
                    RemovedEntry re = new RemovedEntry();
                    re.category = "FILE";
                    re.key = oldPath;
                    re.fileName = "";
                    newlyRemoved.add(re);
                }
            }
        }

        rewriteRemoved(manifestsDir, newlyRemoved, currentModIds, currentFilesByFolder);
        lastFreshKey = freshKey;
    }

    private java.util.Map<String, String> readPreviousModIds(Path manifestsDir) {
        java.util.Map<String, String> result = new java.util.HashMap<>();
        SyncManifest manifest = readManifestFile(manifestsDir.resolve("mods.msgpack"));
        if (manifest == null) manifest = readManifestFile(manifestsDir.resolve("mods.json"));
        if (manifest != null && manifest.mods != null) {
            for (ManifestMod me : manifest.mods) {
                result.put(me.modId, me.fileName);
            }
        }
        return result;
    }

    private java.util.Map<String, java.util.Set<String>> readPreviousFilePaths(Path manifestsDir) {
        java.util.Map<String, java.util.Set<String>> result = new java.util.HashMap<>();
        if (!Files.isDirectory(manifestsDir)) return result;
        try (var stream = Files.list(manifestsDir)) {
            List<Path> all = stream.toList();
            for (Path file : all) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".msgpack") || isSpecialName(name)) continue;
                try {
                    SyncManifest manifest = readManifestFile(file);
                    if (manifest == null || manifest.files == null) continue;
                    java.util.Set<String> paths = new java.util.HashSet<>();
                    for (ManifestFile fe : manifest.files) paths.add(fe.path);
                    result.put(baseName(name), paths);
                } catch (Exception ignored) {}
            }
            for (Path file : all) {
                String name = file.getFileName().toString();
                if (!name.endsWith(".json") || isSpecialName(name)) continue;
                try {
                    String base = baseName(name);
                    if (result.containsKey(base)) continue;
                    SyncManifest manifest = readManifestFile(file);
                    if (manifest == null || manifest.files == null) continue;
                    java.util.Set<String> paths = new java.util.HashSet<>();
                    for (ManifestFile fe : manifest.files) paths.add(fe.path);
                    result.put(base, paths);
                } catch (Exception ignored) {}
            }
        } catch (IOException ignored) {}
        return result;
    }

    private void rewriteRemoved(Path manifestsDir, List<RemovedEntry> newlyRemoved,
                                 java.util.Set<String> currentModIds,
                                 java.util.Map<String, java.util.Set<String>> currentFilesByFolder) throws IOException {
        RemovedManifest removed = loadRemoved(manifestsDir);

        java.util.Set<String> currentKeys = new java.util.HashSet<>();
        for (String modId : currentModIds) currentKeys.add("MOD:" + modId);
        for (java.util.Set<String> paths : currentFilesByFolder.values()) {
            for (String path : paths) currentKeys.add("FILE:" + path);
        }

        java.util.Set<String> resultKeys = new java.util.HashSet<>();
        java.util.List<RemovedEntry> result = new ArrayList<>();

        java.util.List<RemovedEntry> merged = new ArrayList<>();
        if (removed.removed != null) merged.addAll(removed.removed);
        merged.addAll(newlyRemoved);

        for (RemovedEntry re : merged) {
            String key = re.category + ":" + re.key;
            if (currentKeys.contains(key)) {
                continue;
            }
            if (resultKeys.add(key)) {
                result.add(re);
            }
        }

        RemovedManifest out = new RemovedManifest();
        out.removed = result;
        java.util.List<ManifestRemoved> modelRemoved = new ArrayList<>();
        for (RemovedEntry re : result) modelRemoved.add(new ManifestRemoved(re.category, re.key, re.fileName));
        writeBytes(manifestsDir.resolve("removed.msgpack"), ManifestCodec.removed(modelRemoved));
    }

    private RemovedManifest loadRemoved(Path manifestsDir) {
        RemovedManifest result = new RemovedManifest();
        try {
            Path file = manifestsDir.resolve("removed.msgpack");
            if (!Files.isRegularFile(file)) file = manifestsDir.resolve("removed.json");
            if (!Files.isRegularFile(file)) return result;
            if (file.getFileName().toString().endsWith(".msgpack")) {
                SyncManifest manifest = ManifestCodec.read(Files.readAllBytes(file));
                if (manifest != null && manifest.removed != null) {
                    for (ManifestRemoved re : manifest.removed) result.removed.add(toRemovedEntry(re));
                }
            } else {
                RemovedManifest parsed = GSON.fromJson(Files.readString(file), RemovedManifest.class);
                if (parsed != null && parsed.removed != null) {
                    result.removed.addAll(parsed.removed);
                }
            }
        } catch (Exception ignored) {}
        return result;
    }

    private List<ModEntry> buildModsManifest(Path modsDir, Path manifestsDir) throws IOException {
        Manifest manifest = new Manifest();
        manifest.folder = "mods";
        manifest.mods = new ArrayList<>();
        manifest.files = new ArrayList<>();

        scanMods(modsDir, modsDir, manifest);
        manifest.mods = resolveDuplicateModIds(manifest.mods);
        writeBytes(manifestsDir.resolve("mods.msgpack"),
                ManifestCodec.manifest("mods", toModelMods(manifest.mods, "mods"), toModelFiles(manifest.files)));
        return manifest.mods;
    }

    private List<ModEntry> resolveDuplicateModIds(List<ModEntry> mods) {
        java.util.Map<String, List<ModEntry>> byModId = new java.util.LinkedHashMap<>();
        for (ModEntry me : mods) {
            byModId.computeIfAbsent(me.mod_id, k -> new ArrayList<>()).add(me);
        }

        List<ModEntry> result = new ArrayList<>();
        for (var entry : byModId.entrySet()) {
            List<ModEntry> variants = entry.getValue();
            if (variants.size() == 1) {
                result.add(variants.get(0));
                continue;
            }

            ModEntry best = variants.get(0);
            for (ModEntry candidate : variants) {
                if (compareVersions(candidate.version, best.version) > 0) {
                    best = candidate;
                }
            }

            List<String> skipped = new ArrayList<>();
            for (ModEntry variant : variants) {
                if (variant != best) skipped.add(variant.file_name + " (" + variant.version + ")");
            }
            LOGGER.warn("[ClientSync] Duplicate mod_id '{}' found. Using {} ({}), skipped: {}. It is recommended to remove the extra files from the mods folder manually.",
                    entry.getKey(), best.file_name, best.version, String.join(", ", skipped));

            result.add(best);
        }
        return result;
    }

    private int compareVersions(String v1, String v2) {
        List<Long> a = parseVersionSegments(v1);
        List<Long> b = parseVersionSegments(v2);
        int len = Math.max(a.size(), b.size());
        for (int i = 0; i < len; i++) {
            long x = i < a.size() ? a.get(i) : 0;
            long y = i < b.size() ? b.get(i) : 0;
            if (x != y) return Long.compare(x, y);
        }
        return v1.compareTo(v2);
    }

    private List<Long> parseVersionSegments(String version) {
        List<Long> segments = new ArrayList<>();
        if (version == null) return segments;
        String numericPart = version.split("[+\\-]")[0];
        for (String part : numericPart.split("\\.")) {
            String digits = part.replaceAll("[^0-9]", "");
            if (digits.isEmpty()) continue;
            try {
                segments.add(Long.parseLong(digits));
            } catch (NumberFormatException ignored) {}
        }
        return segments;
    }

    private void scanMods(Path root, Path current, Manifest manifest) throws IOException {
        if (!Files.exists(current)) return;
        try (var stream = Files.list(current)) {
            for (Path entry : stream.toList()) {
                if (Files.isDirectory(entry)) {
                    scanMods(root, entry, manifest);
                } else if (Files.isRegularFile(entry)) {
                    String relPath = root.relativize(entry).toString().replace('\\', '/');
                    String fileName = entry.getFileName().toString();
                    String hash = sha256(entry);
                    if (fileName.endsWith(".jar")) {
                        ModEntry me = readModMeta(entry, hash, relPath);
                        me.size = Files.size(entry);
                        manifest.mods.add(me);
                    } else {
                        FileEntry fe = new FileEntry();
                        fe.path = relPath;
                        fe.hash = hash;
                        fe.size = Files.size(entry);
                        manifest.files.add(fe);
                    }
                }
            }
        }
    }

    private ModEntry readModMeta(Path jar, String hash, String relPath) {
        ModEntry me = new ModEntry();
        me.hash = hash;
        me.path = "mods/" + relPath;
        me.file_name = jar.getFileName().toString();
        try (ZipFile zf = new ZipFile(jar.toFile())) {
            ZipEntry ze = zf.getEntry("fabric.mod.json");
            if (ze != null) {
                try (InputStream is = zf.getInputStream(ze)) {
                    JsonObject obj = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                    me.mod_id = obj.has("id") ? obj.get("id").getAsString() : jar.getFileName().toString();
                    me.version = obj.has("version") ? obj.get("version").getAsString() : "unknown";
                }
            } else {
                me.mod_id = jar.getFileName().toString().replaceAll("\\.jar$", "");
                me.version = "unknown";
            }
        } catch (Exception e) {
            me.mod_id = jar.getFileName().toString().replaceAll("\\.jar$", "");
            me.version = "unknown";
        }
        return me;
    }

    private java.util.Set<String> buildFileManifest(String folderName, Path dir, Path manifestsDir) throws IOException {
        Manifest manifest = new Manifest();
        manifest.folder = folderName;
        manifest.mods = null;
        manifest.files = new ArrayList<>();

        scanFiles(folderName, dir, dir, manifest);
        writeBytes(manifestsDir.resolve(folderName + ".msgpack"),
                ManifestCodec.manifest(folderName, null, toModelFiles(manifest.files)));

        java.util.Set<String> paths = new java.util.HashSet<>();
        for (FileEntry fe : manifest.files) paths.add(fe.path);
        return paths;
    }

    private void scanFiles(String folderName, Path root, Path current, Manifest manifest) throws IOException {
        if (!Files.exists(current)) return;
        try (var stream = Files.list(current)) {
            for (Path entry : stream.toList()) {
                if (Files.isDirectory(entry)) {
                    scanFiles(folderName, root, entry, manifest);
                } else if (Files.isRegularFile(entry)) {
                    String relPath = root.relativize(entry).toString().replace('\\', '/');
                    FileEntry fe = new FileEntry();
                    fe.path = folderName + "/" + relPath;
                    fe.hash = sha256(entry);
                    fe.size = Files.size(entry);
                    manifest.files.add(fe);
                }
            }
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream stream = Files.newInputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = stream.read(buf)) > 0) {
                    digest.update(buf, 0, n);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IOException("sha256 failed", e);
        }
    }

    private static SyncManifest readManifestFile(Path file) {
        try {
            if (file.getFileName().toString().endsWith(".msgpack")) {
                return ManifestCodec.read(Files.readAllBytes(file));
            }
            return readLegacyJson(file);
        } catch (Exception ignored) {}
        return null;
    }

    private static SyncManifest readLegacyJson(Path file) throws IOException {
        String json = Files.readString(file);
        Manifest manifest = GSON.fromJson(json, Manifest.class);
        if (manifest == null) return null;
        return new SyncManifest(
                manifest.mods == null ? new ArrayList<>() : toModelMods(manifest.mods, manifest.folder),
                manifest.files == null ? new ArrayList<>() : toModelFiles(manifest.files),
                new ArrayList<>());
    }

    private static List<ManifestMod> toModelMods(List<ModEntry> mods, String folder) {
        List<ManifestMod> result = new ArrayList<>();
        for (ModEntry me : mods) {
            result.add(new ManifestMod(me.mod_id, me.version, me.hash, me.path, me.file_name, me.size, folder));
        }
        return result;
    }

    private static List<ManifestFile> toModelFiles(List<FileEntry> files) {
        List<ManifestFile> result = new ArrayList<>();
        for (FileEntry fe : files) {
            result.add(new ManifestFile(fe.path, fe.hash, fe.path, fe.size, ""));
        }
        return result;
    }

    private static RemovedEntry toRemovedEntry(ManifestRemoved re) {
        RemovedEntry entry = new RemovedEntry();
        entry.category = re.category;
        entry.key = re.key;
        entry.fileName = re.fileName;
        return entry;
    }

    private static boolean isManifestFile(String name) {
        return name.endsWith(".msgpack") || name.endsWith(".json");
    }

    private static boolean isSpecialName(String name) {
        String base = baseName(name);
        return base.equals("global") || base.equals("mods") || base.equals("removed");
    }

    private static String baseName(String name) {
        if (name.endsWith(".msgpack")) return name.substring(0, name.length() - 8);
        if (name.endsWith(".json")) return name.substring(0, name.length() - 5);
        return name;
    }

    private static void cleanupJsonManifests(Path manifestsDir) {
        if (!Files.isDirectory(manifestsDir)) return;
        try (var stream = Files.list(manifestsDir)) {
            for (Path file : stream.toList()) {
                if (file.getFileName().toString().endsWith(".json")) Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {}
    }
}
