package dev.errnicraft.clientsync.sync;

import dev.errnicraft.clientsync.model.DiffEntry;
import dev.errnicraft.clientsync.model.SyncManifest;
import dev.errnicraft.clientsync.net.DownloadTask;
import dev.errnicraft.clientsync.net.RemoteFileRef;
import dev.errnicraft.clientsync.net.ServerAddress;
import dev.errnicraft.clientsync.net.SyncProtocol;
import dev.errnicraft.clientsync.net.SyncTcpClient;
import dev.errnicraft.clientsync.net.TaskBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

public class FileInstaller {

    public interface ProgressCallback {
        void onProgress(int done, int total, String currentKey);
        void onError(String key, String message);
        default void onBytesDownloaded(long bytes) {}
    }

    private static final String PART_SUFFIX = ".part";
    private static final DownloadTask POISON = DownloadTask.smallBatch(List.of());

    private final Path gameDir;
    private final Path cacheDir;
    private final SyncManifest manifest;
    private final String host;
    private final int port;
    private final int maxConcurrentTasks;
    private final long chunkBytes;

    private volatile boolean cancelled;

    public FileInstaller(Path gameDir, SyncManifest manifest, String serverAddress) {
        this(gameDir, manifest, serverAddress, SyncProtocol.DEFAULT_MAX_CONCURRENT_TASKS,
                SyncProtocol.DEFAULT_CHUNK_BYTES);
    }

    public FileInstaller(Path gameDir, SyncManifest manifest, String serverAddress,
                          int maxConcurrentTasks, long chunkBytes) {
        this.gameDir  = gameDir;
        this.cacheDir = gameDir.resolve("clientsync/cache");
        this.manifest = manifest;

        ServerAddress addr = ServerAddress.resolve(serverAddress);
        this.host = addr.host;
        this.port = addr.port;
        this.maxConcurrentTasks = maxConcurrentTasks > 0 ? maxConcurrentTasks : SyncProtocol.DEFAULT_MAX_CONCURRENT_TASKS;
        this.chunkBytes = chunkBytes > 0 ? chunkBytes : SyncProtocol.DEFAULT_CHUNK_BYTES;
    }

    public void cancel() {
        cancelled = true;
    }

    public void downloadToCache(List<DiffEntry> diff, ProgressCallback callback) throws IOException {
        Files.createDirectories(cacheDir);

        List<DiffEntry> toDownload = new ArrayList<>();
        List<InstallPlan.PlanEntry> plan = new ArrayList<>();

        int total = diff.size();
        AtomicInteger done = new AtomicInteger(0);

        for (DiffEntry entry : diff) {
            if (entry.type == DiffEntry.Type.STALE) {
                plan.add(InstallPlan.PlanEntry.delete(entry));
                done.incrementAndGet();
                callback.onProgress(done.get(), total, entry.key);
            } else {
                toDownload.add(entry);
            }
        }

        Map<String, Path> cachedPaths = new HashMap<>();
        List<RemoteFileRef> refs = new ArrayList<>();
        for (DiffEntry entry : toDownload) {
            Path cached = cacheDir.resolve(cacheName(entry) + PART_SUFFIX);
            cachedPaths.put(entry.remotePath, cached);
            refs.add(new RemoteFileRef(entry.remotePath, entry.remotePath, entry.size, resolveHash(entry)));
        }

        List<DownloadTask> tasks = TaskBuilder.build(refs, chunkBytes);

        int workerCount = workerCount(tasks.size());
        ExecutorService pool = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "clientsync-download-worker");
            t.setDaemon(true);
            return t;
        });

        try {
            downloadTasks(pool, tasks, workerCount, cachedPaths, callback, done, total);

            List<DiffEntry> failedEntries = verifyAndCollectPlan(toDownload, cachedPaths, plan, callback, pool, false);

            for (int fullAttempt = 1; fullAttempt <= SyncProtocol.MAX_FILE_ATTEMPTS && !failedEntries.isEmpty(); fullAttempt++) {
                if (cancelled) throw new IOException("Download cancelled");

                List<RemoteFileRef> retryRefs = new ArrayList<>();
                for (DiffEntry entry : failedEntries) {
                    retryRefs.add(new RemoteFileRef(entry.remotePath, entry.remotePath, entry.size, resolveHash(entry)));
                }
                List<DownloadTask> retryTasks = TaskBuilder.build(retryRefs, chunkBytes);
                downloadTasks(pool, retryTasks, workerCount, cachedPaths, callback, done, total);

                failedEntries = verifyAndCollectPlan(failedEntries, cachedPaths, plan, callback, pool, true);
            }
        } finally {
            pool.shutdownNow();
        }

        if (cancelled) throw new IOException("Download cancelled");

        callback.onProgress(total, total, "");
        InstallPlan.write(gameDir, plan);
    }

    private void downloadTasks(ExecutorService pool, List<DownloadTask> tasks, int workerCount,
                               Map<String, Path> cachedPaths, ProgressCallback callback,
                               AtomicInteger done, int total) throws IOException {
        if (tasks.isEmpty()) return;

        int workers = Math.min(workerCount, tasks.size());
        BlockingQueue<DownloadTask> queue = new LinkedBlockingQueue<>(tasks.size() + workers);
        queue.addAll(tasks);
        for (int i = 0; i < workers; i++) queue.add(POISON);

        CountDownLatch latch = new CountDownLatch(workers);
        for (int i = 0; i < workers; i++) {
            pool.submit(() -> workerLoop(queue, cachedPaths, callback, done, total, latch));
        }

        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelled = true;
            throw new IOException("Download cancelled");
        }
        if (cancelled) throw new IOException("Download cancelled");
    }

    private void workerLoop(BlockingQueue<DownloadTask> queue, Map<String, Path> cachedPaths,
                            ProgressCallback callback, AtomicInteger done, int total,
                            CountDownLatch latch) {
        SyncTcpClient client = null;
        try {
            while (!cancelled) {
                DownloadTask task;
                try {
                    task = queue.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                if (task == POISON) break;

                for (int attempt = 1; attempt <= SyncProtocol.MAX_TASK_ATTEMPTS; attempt++) {
                    if (cancelled) break;
                    try {
                        if (client == null || !client.isConnected()) {
                            if (client != null) client.close();
                            client = createClient();
                        }
                        runTask(task, client, cachedPaths, callback, done, total);
                        break;
                    } catch (Exception e) {
                        if (client != null) client.close();
                        client = null;
                        if (attempt == SyncProtocol.MAX_TASK_ATTEMPTS) {
                            callback.onError(taskKey(task),
                                    String.valueOf(e.getMessage()) + " (after " + SyncProtocol.MAX_TASK_ATTEMPTS + " attempts)");
                        }
                    }
                }
            }
        } finally {
            if (client != null) client.close();
            latch.countDown();
        }
    }

    private List<DiffEntry> verifyAndCollectPlan(List<DiffEntry> entries, Map<String, Path> cachedPaths,
                                                  List<InstallPlan.PlanEntry> plan, ProgressCallback callback,
                                                  ExecutorService pool, boolean isRetryPass) throws IOException {
        if (cancelled) throw new IOException("Download cancelled");

        List<Future<String>> hashes = new ArrayList<>();
        for (DiffEntry entry : entries) {
            Path cached = cachedPaths.get(entry.remotePath);
            hashes.add(pool.submit(() -> {
                if (!Files.isRegularFile(cached)) {
                    throw new IOException("missing " + cached.getFileName());
                }
                return sha256(cached);
            }));
        }

        List<DiffEntry> failed = new ArrayList<>();
        for (int i = 0; i < entries.size(); i++) {
            if (cancelled) throw new IOException("Download cancelled");
            DiffEntry entry = entries.get(i);
            try {
                String actualHash = hashes.get(i).get();
                String expectedHash = resolveHash(entry);
                if (!actualHash.equalsIgnoreCase(expectedHash)) {
                    failed.add(entry);
                    continue;
                }
                String version = entry.category == DiffEntry.Category.MOD
                        ? resolveModVersion(entry.key) : "";
                String destination = resolveDestination(entry);
                if (isRetryPass) {
                    plan.removeIf(pe -> !pe.delete && pe.key != null && pe.key.equals(entry.key)
                            && pe.category != null && pe.category.equals(entry.category.name()));
                }
                plan.add(InstallPlan.PlanEntry.install(entry, expectedHash, version,
                        cachedPaths.get(entry.remotePath).toString(), destination));
            } catch (Exception e) {
                failed.add(entry);
            }
        }
        for (DiffEntry entry : failed) {
            String suffix = isRetryPass ? "hash mismatch after retry" : "hash mismatch, will retry";
            callback.onError(entry.key, suffix);
        }
        return failed;
    }

    private void runTask(DownloadTask task, SyncTcpClient client, Map<String, Path> cachedPaths,
                          ProgressCallback callback, AtomicInteger done, int total) throws IOException {
        if (task.kind == DownloadTask.Kind.FILE_CHUNK) {
            RemoteFileRef ref = task.file;
            Path cached = cachedPaths.get(ref.remotePath);
            try (OutputStream sink = Files.newOutputStream(cached,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                client.getChunk(ref.remotePath, task.offset, task.length, sink);
            }
            callback.onBytesDownloaded(task.length);
            callback.onProgress(done.incrementAndGet(), total, ref.localKey);
        } else {
            List<String> rels = new ArrayList<>();
            for (RemoteFileRef ref : task.batch) rels.add(ref.remotePath);

            client.getBatch(rels, (rel, status, data) -> {
                Path cached = cachedPaths.get(rel);
                if (status != SyncProtocol.STATUS_OK || data == null) {
                    throw new IOException("batch fetch failed, status=" + status);
                }
                Files.write(cached, data,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                callback.onBytesDownloaded(data.length);
                callback.onProgress(done.incrementAndGet(), total, rel);
            });
        }
    }

    private SyncTcpClient createClient() throws IOException {
        SyncTcpClient client = new SyncTcpClient(host, port);
        client.connect(5000);
        client.setReadTimeout(SyncProtocol.IDLE_TIMEOUT_MS);
        return client;
    }

    private int workerCount(int taskCount) {
        int cap = maxConcurrentTasks;
        String override = System.getProperty("clientsync.download.threads");
        if (override != null) {
            try {
                int v = Integer.parseInt(override.trim());
                if (v > 0) cap = v;
            } catch (NumberFormatException ignored) {
            }
        }
        return Math.min(cap, Math.max(1, taskCount));
    }

    private static String taskKey(DownloadTask task) {
        return task.kind == DownloadTask.Kind.FILE_CHUNK ? task.file.localKey : "batch";
    }

    private String sha256(Path file) throws IOException, NoSuchAlgorithmException {
        MessageDigest d = MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream stream = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = stream.read(buf)) > 0) {
                d.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(d.digest());
    }

    private String resolveHash(DiffEntry entry) {
        if (entry.category == DiffEntry.Category.MOD) {
            return manifest.mods.stream().filter(m -> m.remotePath.equals(entry.remotePath))
                    .findFirst().map(m -> m.hash).orElse("");
        }
        return manifest.files.stream().filter(f -> f.path.equals(entry.key))
                .findFirst().map(f -> f.hash).orElse("");
    }

    private String resolveModVersion(String modId) {
        return manifest.mods.stream().filter(m -> m.modId.equals(modId))
                .findFirst().map(m -> m.version).orElse("");
    }

    private String resolveDestination(DiffEntry entry) {
        if (entry.category == DiffEntry.Category.MOD) {
            return gameDir.resolve("mods/" + entry.fileName).toString();
        }
        return gameDir.resolve(entry.key).toString();
    }

    private String cacheName(DiffEntry entry) {
        String filePart = entry.fileName.isEmpty() ? String.valueOf(entry.key.hashCode()) : entry.fileName;
        String name = sanitize(entry.key) + "_" + sanitize(filePart);
        return name.replace("..", "_");
    }

    private String sanitize(String key) {
        return key.replace("/", "_").replace("\\", "_");
    }
}