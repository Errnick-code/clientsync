package dev.errnicraft.clientsync.server;

import dev.errnicraft.clientsync.net.SyncProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

public class SyncTcpServer {

    private static final Logger LOGGER = LoggerFactory.getLogger("ClientSync/TCP");

    private static final int MAX_CONNECTIONS = Integer.getInteger("clientsync.server.maxConnections", 2048);
    private static final int MAX_CONNECTIONS_PER_IP = Integer.getInteger("clientsync.server.maxConnectionsPerIp", 384);
    private static final long SLOT_WAIT_MS = 500;
    private static final long PING_LOG_INTERVAL_MS = 5000;

    private final int port;
    private final Path serverDir;
    private final ServerConfig config;

    private final Semaphore connectionSlots = new Semaphore(MAX_CONNECTIONS, true);
    private final ConcurrentHashMap<String, Integer> connectionsPerIp = new ConcurrentHashMap<>();
    private volatile long lastPingLogMs;

    private ServerSocket serverSocket;
    private ExecutorService acceptExecutor;
    private ExecutorService workerExecutor;
    private volatile boolean running;

    public SyncTcpServer(int port, Path serverDir, ServerConfig config) {
        this.port = port;
        this.serverDir = serverDir;
        this.config = config;
    }

    public int getPort() {
        if (serverSocket != null && serverSocket.isBound()) {
            return serverSocket.getLocalPort();
        }
        return port;
    }

    public void start() throws IOException {
        serverSocket = new ServerSocket(port);
        workerExecutor = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "clientsync-tcp-worker");
            t.setDaemon(true);
            return t;
        });
        acceptExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "clientsync-tcp-accept");
            t.setDaemon(true);
            return t;
        });

        running = true;
        acceptExecutor.submit(this::acceptLoop);
        LOGGER.info("[ClientSync] TCP server started on port {}", port);
    }

    private void acceptLoop() {
        while (running) {
            Socket socket = null;
            String ip = null;
            try {
                socket = serverSocket.accept();
                ip = clientIp(socket);
                if (!tryAcquireSlot(ip)) {
                    closeQuietly(socket);
                    continue;
                }
                final Socket client = socket;
                final String slotIp = ip;
                workerExecutor.submit(() -> {
                    try {
                        handleClient(client);
                    } finally {
                        releaseSlot(slotIp);
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                if (ip != null) releaseSlot(ip);
                closeQuietly(socket);
            } catch (IOException e) {
                if (running) {
                    LOGGER.error("[ClientSync] Accept failed", e);
                }
            }
        }
    }

    private boolean tryAcquireSlot(String ip) {
        boolean[] ipOk = {false};
        connectionsPerIp.compute(ip, (k, v) -> {
            int current = v == null ? 0 : v;
            if (current >= MAX_CONNECTIONS_PER_IP) {
                ipOk[0] = false;
                return current;
            }
            ipOk[0] = true;
            return current + 1;
        });
        if (!ipOk[0]) {
            LOGGER.debug("[ClientSync] Per-IP connection limit hit for {}", ip);
            return false;
        }
        try {
            if (connectionSlots.tryAcquire(SLOT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        releaseIpSlot(ip);
        LOGGER.debug("[ClientSync] Global connection limit hit ({} slots)", MAX_CONNECTIONS);
        return false;
    }

    private void releaseSlot(String ip) {
        connectionSlots.release();
        releaseIpSlot(ip);
    }

    private void releaseIpSlot(String ip) {
        connectionsPerIp.computeIfPresent(ip, (k, v) -> v > 1 ? v - 1 : null);
    }

    private static String clientIp(Socket socket) {
        return socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "unknown";
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {}
    }

    public void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        if (acceptExecutor != null) acceptExecutor.shutdownNow();
        if (workerExecutor != null) workerExecutor.shutdownNow();
        LOGGER.info("[ClientSync] TCP server stopped.");
    }

    private void handleClient(Socket socket) {
        try (socket;
             DataInputStream in = new DataInputStream(socket.getInputStream());
             DataOutputStream out = new DataOutputStream(socket.getOutputStream())) {

            socket.setTcpNoDelay(true);
            socket.setSoTimeout(SyncProtocol.IDLE_TIMEOUT_MS);

            while (running) {
                int magic;
                try {
                    magic = in.readInt();
                } catch (IOException eof) {
                    break;
                }
                if (magic != SyncProtocol.MAGIC) break;
                int version = in.readInt();
                if (version != SyncProtocol.VERSION) break;

                byte op = in.readByte();
                switch (op) {
                    case SyncProtocol.OP_PING -> handlePing(out, socket);
                    case SyncProtocol.OP_GET_INDEX -> handleGetIndex(out);
                    case SyncProtocol.OP_GET_MANIFEST -> handleGetManifest(in, out);
                    case SyncProtocol.OP_GET_BATCH -> handleGetBatch(in, out);
                    case SyncProtocol.OP_GET_CHUNK -> handleGetChunk(in, out);
                    default -> {
                        writeStatus(out, SyncProtocol.STATUS_ERROR);
                        return;
                    }
                }
                out.flush();
            }
        } catch (IOException e) {
            if (running) {
                LOGGER.debug("[ClientSync] Client connection ended: {}", e.toString());
            }
        }
    }

    private void handlePing(DataOutputStream out, Socket socket) throws IOException {
        writeStatus(out, SyncProtocol.STATUS_OK);
        writeString(out, "clientsync");
        writeString(out, config.mc_version);
        out.writeInt(config.max_concurrent_tasks);
        out.writeInt(config.chunk_size_mb);
        writeString(out, config.loader);
        writeString(out, config.loader_version);
        writeString(out, config.pack_version == null ? "" : config.pack_version);
        String clientIp = clientIp(socket);
        long now = System.currentTimeMillis();
        if (now - lastPingLogMs >= PING_LOG_INTERVAL_MS) {
            lastPingLogMs = now;
            LOGGER.info("[ClientSync] Ping from {} (mc {}, loader {} {})",
                    clientIp, config.mc_version, config.loader, config.loader_version);
        }
    }

    private void handleGetIndex(DataOutputStream out) throws IOException {
        ManifestBuilder.ensureFresh(serverDir);
        Path manifestsDir = serverDir.resolve("clientsync/manifests");
        if (!Files.exists(manifestsDir)) {
            writeStatus(out, SyncProtocol.STATUS_OK);
            out.writeInt(0);
            return;
        }
        java.util.List<String> names = new java.util.ArrayList<>();
        try (var stream = Files.list(manifestsDir)) {
            for (Path p : stream.toList()) {
                if (p.getFileName().toString().endsWith(".msgpack")) {
                    names.add(p.getFileName().toString());
                }
            }
        }
        writeStatus(out, SyncProtocol.STATUS_OK);
        out.writeInt(names.size());
        for (String name : names) writeString(out, name);
    }

    private void handleGetManifest(DataInputStream in, DataOutputStream out) throws IOException {
        String name = readString(in);
        Path base = serverDir.resolve("clientsync/manifests").normalize();
        Path file = name.isEmpty() ? null : base.resolve(name).normalize();
        if (file == null || !file.startsWith(base) || !Files.isRegularFile(file)) {
            writeStatus(out, SyncProtocol.STATUS_NOT_FOUND);
            return;
        }
        long size = Files.size(file);
        if (size > SyncProtocol.MAX_MANIFEST_BYTES) {
            writeStatus(out, SyncProtocol.STATUS_ERROR);
            return;
        }
        byte[] bytes = Files.readAllBytes(file);
        writeStatus(out, SyncProtocol.STATUS_OK);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private void handleGetBatch(DataInputStream in, DataOutputStream out) throws IOException {
        int count = in.readInt();
        if (count < 0 || count > SyncProtocol.MAX_BATCH_FILES) {
            writeStatus(out, SyncProtocol.STATUS_ERROR);
            return;
        }
        String[] rels = new String[count];
        for (int i = 0; i < count; i++) rels[i] = readString(in);

        writeStatus(out, SyncProtocol.STATUS_OK);
        out.writeInt(count);
        for (String rel : rels) {
            Path file = resolveClientFile(rel);
            if (file == null || !Files.isRegularFile(file)) {
                out.writeByte(SyncProtocol.STATUS_NOT_FOUND);
                writeString(out, rel);
                out.writeLong(0);
                continue;
            }
            long size = Files.size(file);
            if (size > SyncProtocol.MAX_BATCH_FILE_BYTES) {
                out.writeByte(SyncProtocol.STATUS_ERROR);
                writeString(out, rel);
                out.writeLong(0);
                continue;
            }
            out.writeByte(SyncProtocol.STATUS_OK);
            writeString(out, rel);
            out.writeLong(size);
            try (var raf = new java.io.RandomAccessFile(file.toFile(), "r")) {
                byte[] buf = new byte[64 * 1024];
                long remaining = size;
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int read = raf.read(buf, 0, toRead);
                    if (read < 0) break;
                    out.write(buf, 0, read);
                    remaining -= read;
                }
            }
        }
    }

    private void handleGetChunk(DataInputStream in, DataOutputStream out) throws IOException {
        String rel = readString(in);
        long offset = in.readLong();
        long length = in.readLong();

        Path file = resolveClientFile(rel);
        if (file == null || !Files.isRegularFile(file)) {
            writeStatus(out, SyncProtocol.STATUS_NOT_FOUND);
            return;
        }

        long fileSize = Files.size(file);
        if (offset < 0 || length < 0 || offset > fileSize || length > fileSize - offset) {
            writeStatus(out, SyncProtocol.STATUS_ERROR);
            return;
        }

        writeStatus(out, SyncProtocol.STATUS_OK);
        out.writeLong(length);

        try (var raf = new java.io.RandomAccessFile(file.toFile(), "r")) {
            raf.seek(offset);
            byte[] buf = new byte[64 * 1024];
            long remaining = length;
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int read = raf.read(buf, 0, toRead);
                if (read < 0) break;
                out.write(buf, 0, read);
                remaining -= read;
            }
        }
    }

    private Path resolveClientFile(String rel) {
        if (rel == null || rel.isEmpty()) return null;
        Path base = serverDir.resolve("clientsync/client").normalize();
        Path file = base.resolve(rel).normalize();
        if (!file.startsWith(base)) return null;
        return file;
    }

    private static void writeStatus(DataOutputStream out, byte status) throws IOException {
        out.writeByte(status);
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > SyncProtocol.MAX_STRING_BYTES) {
            throw new IOException("Invalid string length: " + len);
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
