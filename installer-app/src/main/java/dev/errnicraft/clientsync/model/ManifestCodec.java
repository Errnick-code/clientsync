package dev.errnicraft.clientsync.model;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.msgpack.core.MessageFormat;
import org.msgpack.core.MessagePack;
import org.msgpack.core.MessagePacker;
import org.msgpack.core.MessageUnpacker;

public final class ManifestCodec {

    private static final String FILES = "files";
    private static final String REMOVED = "removed";
    private static final String FOLDER = "folder";
    private static final String MODS = "mods";
    private static final String PATH = "path";
    private static final String HASH = "hash";
    private static final String SIZE = "size";
    private static final String MOD_ID = "mod_id";
    private static final String VERSION = "version";
    private static final String FILE_NAME = "file_name";
    private static final String CATEGORY = "category";
    private static final String KEY = "key";

    private static final class RawMod {
        final String modId;
        final String version;
        final String hash;
        final String path;
        final String fileName;
        final long size;

        RawMod(String modId, String version, String hash, String path, String fileName, long size) {
            this.modId = modId;
            this.version = version;
            this.hash = hash;
            this.path = path;
            this.fileName = fileName;
            this.size = size;
        }
    }

    private static final class RawFile {
        final String path;
        final String hash;
        final long size;

        RawFile(String path, String hash, long size) {
            this.path = path;
            this.hash = hash;
            this.size = size;
        }
    }

    private ManifestCodec() {}

    public static byte[] global(List<ManifestFile> files) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePacker packer = MessagePack.newDefaultPacker(out);
        packer.packMapHeader(1);
        packer.packString(FILES);
        packFiles(packer, files);
        packer.close();
        return out.toByteArray();
    }

    public static byte[] manifest(String folder, List<ManifestMod> mods, List<ManifestFile> files) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePacker packer = MessagePack.newDefaultPacker(out);
        packer.packMapHeader(3);
        packer.packString(FOLDER);
        if (folder == null) packer.packNil(); else packer.packString(folder);
        packer.packString(MODS);
        if (mods == null) {
            packer.packNil();
        } else {
            packer.packArrayHeader(mods.size());
            for (ManifestMod mod : mods) packMod(packer, mod);
        }
        packer.packString(FILES);
        packFiles(packer, files);
        packer.close();
        return out.toByteArray();
    }

    public static byte[] removed(List<ManifestRemoved> removed) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessagePacker packer = MessagePack.newDefaultPacker(out);
        packer.packMapHeader(1);
        packer.packString(REMOVED);
        if (removed == null) {
            packer.packNil();
        } else {
            packer.packArrayHeader(removed.size());
            for (ManifestRemoved entry : removed) {
                packer.packMapHeader(3);
                packer.packString(CATEGORY);
                if (entry.category == null) packer.packNil(); else packer.packString(entry.category);
                packer.packString(KEY);
                if (entry.key == null) packer.packNil(); else packer.packString(entry.key);
                packer.packString(FILE_NAME);
                if (entry.fileName == null) packer.packNil(); else packer.packString(entry.fileName);
            }
        }
        packer.close();
        return out.toByteArray();
    }

    public static SyncManifest read(byte[] bytes) throws IOException {
        if (looksLikeJson(bytes)) return readJson(bytes);

        try (MessageUnpacker unpacker = MessagePack.newDefaultUnpacker(bytes)) {
            List<RawMod> rawMods = new ArrayList<>();
            List<RawFile> rawFiles = new ArrayList<>();
            List<ManifestRemoved> removed = new ArrayList<>();
            String folder = "";
            boolean removedManifest = false;

            int mapSize = unpacker.unpackMapHeader();
            for (int i = 0; i < mapSize; i++) {
                String key = unpacker.unpackString();
                switch (key) {
                    case REMOVED:
                        removedManifest = true;
                        readRemoved(unpacker, removed);
                        break;
                    case FOLDER:
                        folder = readString(unpacker);
                        break;
                    case MODS:
                        readMods(unpacker, rawMods);
                        break;
                    case FILES:
                        readFiles(unpacker, rawFiles);
                        break;
                    default:
                        unpacker.skipValue();
                }
            }

            if (removedManifest) return new SyncManifest(new ArrayList<>(), new ArrayList<>(), removed);

            List<ManifestMod> mods = new ArrayList<>(rawMods.size());
            for (RawMod m : rawMods) {
                mods.add(new ManifestMod(m.modId, m.version, m.hash, m.path, m.fileName, m.size, folder));
            }
            List<ManifestFile> files = new ArrayList<>(rawFiles.size());
            for (RawFile f : rawFiles) {
                files.add(new ManifestFile(f.path, f.hash, f.path, f.size, folder));
            }
            return new SyncManifest(mods, files, new ArrayList<>());
        }
    }

    private static void packFiles(MessagePacker packer, List<ManifestFile> files) throws IOException {
        if (files == null) {
            packer.packNil();
            return;
        }
        packer.packArrayHeader(files.size());
        for (ManifestFile file : files) {
            packer.packMapHeader(3);
            packer.packString(PATH);
            if (file.path == null) packer.packNil(); else packer.packString(file.path);
            packer.packString(HASH);
            if (file.hash == null) packer.packNil(); else packer.packString(file.hash);
            packer.packString(SIZE);
            packer.packLong(file.size);
        }
    }

    private static void packMod(MessagePacker packer, ManifestMod mod) throws IOException {
        packer.packMapHeader(6);
        packer.packString(MOD_ID);
        if (mod.modId == null) packer.packNil(); else packer.packString(mod.modId);
        packer.packString(VERSION);
        if (mod.version == null) packer.packNil(); else packer.packString(mod.version);
        packer.packString(HASH);
        if (mod.hash == null) packer.packNil(); else packer.packString(mod.hash);
        packer.packString(PATH);
        if (mod.remotePath == null) packer.packNil(); else packer.packString(mod.remotePath);
        packer.packString(FILE_NAME);
        if (mod.fileName == null) packer.packNil(); else packer.packString(mod.fileName);
        packer.packString(SIZE);
        packer.packLong(mod.size);
    }

    private static void readRemoved(MessageUnpacker unpacker, List<ManifestRemoved> out) throws IOException {
        if (isNil(unpacker)) return;
        int count = unpacker.unpackArrayHeader();
        for (int i = 0; i < count; i++) {
            String category = "";
            String key = "";
            String fileName = "";
            int mapSize = unpacker.unpackMapHeader();
            for (int j = 0; j < mapSize; j++) {
                String field = unpacker.unpackString();
                switch (field) {
                    case CATEGORY -> category = readString(unpacker);
                    case KEY -> key = readString(unpacker);
                    case FILE_NAME -> fileName = readString(unpacker);
                    default -> unpacker.skipValue();
                }
            }
            out.add(new ManifestRemoved(category, key, fileName));
        }
    }

    private static void readMods(MessageUnpacker unpacker, List<RawMod> out) throws IOException {
        if (isNil(unpacker)) return;
        int count = unpacker.unpackArrayHeader();
        for (int i = 0; i < count; i++) {
            String modId = "";
            String version = "";
            String hash = "";
            String path = "";
            String fileName = "";
            long size = 0;
            int mapSize = unpacker.unpackMapHeader();
            for (int j = 0; j < mapSize; j++) {
                String field = unpacker.unpackString();
                switch (field) {
                    case MOD_ID -> modId = readString(unpacker);
                    case VERSION -> version = readString(unpacker);
                    case HASH -> hash = readString(unpacker);
                    case PATH -> path = readString(unpacker);
                    case FILE_NAME -> fileName = readString(unpacker);
                    case SIZE -> size = readLong(unpacker);
                    default -> unpacker.skipValue();
                }
            }
            if (fileName.isEmpty()) fileName = modId + ".jar";
            out.add(new RawMod(modId, version, hash, path, fileName, size));
        }
    }

    private static void readFiles(MessageUnpacker unpacker, List<RawFile> out) throws IOException {
        if (isNil(unpacker)) return;
        int count = unpacker.unpackArrayHeader();
        for (int i = 0; i < count; i++) {
            String path = "";
            String hash = "";
            long size = 0;
            int mapSize = unpacker.unpackMapHeader();
            for (int j = 0; j < mapSize; j++) {
                String field = unpacker.unpackString();
                switch (field) {
                    case PATH -> path = readString(unpacker);
                    case HASH -> hash = readString(unpacker);
                    case SIZE -> size = readLong(unpacker);
                    default -> unpacker.skipValue();
                }
            }
            out.add(new RawFile(path, hash, size));
        }
    }

    private static String readString(MessageUnpacker unpacker) throws IOException {
        return isNil(unpacker) ? "" : unpacker.unpackString();
    }

    private static long readLong(MessageUnpacker unpacker) throws IOException {
        if (isNil(unpacker)) return 0;
        return unpacker.unpackLong();
    }

    private static boolean isNil(MessageUnpacker unpacker) throws IOException {
        if (unpacker.getNextFormat() == MessageFormat.NIL) {
            unpacker.unpackNil();
            return true;
        }
        return false;
    }

    private static boolean looksLikeJson(byte[] bytes) {
        for (byte b : bytes) {
            if (b == ' ' || b == '\t' || b == '\r' || b == '\n') continue;
            return b == '{';
        }
        return false;
    }

    private static SyncManifest readJson(byte[] bytes) throws IOException {
        try {
            JsonObject root = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            String folder = jsonStr(root, "folder");

            if (root.has("removed") && root.get("removed").isJsonArray()) {
                List<ManifestRemoved> removed = new ArrayList<>();
                for (JsonElement el : root.getAsJsonArray("removed")) {
                    JsonObject o = el.getAsJsonObject();
                    removed.add(new ManifestRemoved(jsonStr(o, "category"), jsonStr(o, "key"), jsonStr(o, "fileName")));
                }
                return new SyncManifest(new ArrayList<>(), new ArrayList<>(), removed);
            }

            List<ManifestMod> mods = new ArrayList<>();
            if (root.has("mods") && root.get("mods").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("mods")) {
                    JsonObject o = el.getAsJsonObject();
                    String modId = jsonStr(o, "mod_id");
                    String fileName = jsonStr(o, "file_name");
                    if (fileName.isEmpty()) fileName = modId + ".jar";
                    mods.add(new ManifestMod(modId, jsonStr(o, "version"), jsonStr(o, "hash"),
                            jsonStr(o, "path"), fileName, jsonLong(o, "size"), folder));
                }
            }

            List<ManifestFile> files = new ArrayList<>();
            if (root.has("files") && root.get("files").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("files")) {
                    JsonObject o = el.getAsJsonObject();
                    String path = jsonStr(o, "path");
                    files.add(new ManifestFile(path, jsonStr(o, "hash"), path, jsonLong(o, "size"), folder));
                }
            }

            return new SyncManifest(mods, files, new ArrayList<>());
        } catch (RuntimeException e) {
            throw new IOException("Invalid manifest JSON", e);
        }
    }

    private static String jsonStr(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull()) return "";
        JsonElement el = o.get(key);
        return el.isJsonPrimitive() ? el.getAsString() : "";
    }

    private static long jsonLong(JsonObject o, String key) {
        if (!o.has(key) || o.get(key).isJsonNull()) return 0;
        JsonElement el = o.get(key);
        if (!el.isJsonPrimitive() || !el.getAsJsonPrimitive().isNumber()) return 0;
        return el.getAsLong();
    }
}
