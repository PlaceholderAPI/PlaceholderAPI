package me.clip.placeholderapi.util;

import com.google.common.hash.Hashing;
import com.google.common.io.Files;
import me.clip.placeholderapi.PlaceholderAPIPlugin;
import me.clip.placeholderapi.expansion.manager.CloudExpansionManager;
import org.bukkit.command.CommandSender;
import org.jetbrains.annotations.NotNull;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class ExpansionSafetyCheck {
    private static final String MESSAGE =
            "\n###############################################\n" +
                    "###############################################\n" +
                    "PlaceholderAPI performs checks at startup and /papi reload for known malicious expansions. If you're seeing this message, there are the following malicious expansions in plugins/PlaceholderAPI/expansions.\n" +
                    "%s" +
                    "To prevent further infection PlaceholderAPI has stopped the server.\n" +
                    "If you're seeing this message after updating PAPI, your server may have been infected for some time, so best practice is a complete system wipe and reinstall of your server software and plugins to be safe.\n" +
                    "A matching expansion may have been loaded before this safety check or through another plugin. Treat the server as potentially compromised and investigate before restarting.\n" +
                    "###############################################\n" +
                    "###############################################";

    private static final String HASH_LIST_URL = "https://check.placeholderapi.com";
    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final int READ_TIMEOUT_MS = 45000;
    // Limits a whole download, so it has to stay above the read timeout.
    private static final int REQUEST_TIMEOUT_MS = 60000;
    // How long a check waits for a new list before it falls back to the cached one.
    private static final int CACHE_FALLBACK_MS = 3000;
    private static final int MAX_HASH_LIST_BYTES = 1024 * 1024;
    private static final Pattern HASH_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final PlaceholderAPIPlugin main;
    private final Path cache;
    private final Logger logger;
    private final String hashListUrl;
    private final int requestTimeoutMs;
    private final int cacheFallbackMs;
    private final AtomicBoolean reloadPending = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean maliciousShutdownRequested = new AtomicBoolean();
    // The second thread enforces the time limit while the first one is blocked on the network.
    private final ScheduledThreadPoolExecutor downloader = new ScheduledThreadPoolExecutor(2, runnable -> {
        final Thread thread = new Thread(runnable, "PlaceholderAPI-safety-check-download");
        thread.setDaemon(true);
        return thread;
    });
    private DownloadRequest currentRequest;

    public ExpansionSafetyCheck(@NotNull final PlaceholderAPIPlugin main) {
        this(main, main.getDataFolder().toPath().resolve("malware-hashes.txt"), main.getLogger(), HASH_LIST_URL,
                REQUEST_TIMEOUT_MS, CACHE_FALLBACK_MS);
    }

    ExpansionSafetyCheck(final PlaceholderAPIPlugin main, final Path cache, final Logger logger,
                         final String hashListUrl, final int requestTimeoutMs, final int cacheFallbackMs) {
        this.main = main;
        this.cache = cache;
        this.logger = logger;
        this.hashListUrl = hashListUrl;
        this.requestTimeoutMs = requestTimeoutMs;
        this.cacheFallbackMs = cacheFallbackMs;
        downloader.setRemoveOnCancelPolicy(true);
    }

    public boolean runChecks() {
        return main.getPlaceholderAPIConfig().detectMaliciousExpansions()
                && inspectFiles(listExpansionFiles()).matched;
    }

    public void reload(@NotNull final CommandSender sender) {
        if (!reloadPending.compareAndSet(false, true)) {
            Msg.msg(sender, "&eAn expansion safety check is already in progress.");
            return;
        }

        // Read the changed config before deciding whether this reload needs a safety check.
        try {
            main.reloadConfig();
        } catch (RuntimeException e) {
            reloadPending.set(false);
            main.getLogger().log(Level.SEVERE, "Failed to reload config before the expansion safety check", e);
            return;
        }
        if (!main.getPlaceholderAPIConfig().detectMaliciousExpansions()) {
            try {
                main.reloadConf(sender, false, null);
            } finally {
                reloadPending.set(false);
            }
            return;
        }

        try {
            Msg.msg(sender, "&eChecking expansions before reloading...");
            main.verifyExpansionDirectory().whenComplete((verification, exception) -> {
                if (!main.isEnabled() || closed.get()) {
                    reloadPending.set(false);
                    return;
                }
                try {
                    main.getScheduler().runTask(() -> {
                        try {
                            if (!main.isEnabled() || closed.get()) {
                                return;
                            }
                            if (verification != null && verification.matched) {
                                Msg.msg(sender, "&cA known malicious expansion was found. Reload was cancelled and the server is being stopped, check the console for details.");
                                return;
                            }
                            if (exception != null || verification == null || !verification.verified) {
                                Msg.msg(sender, "&cExpansion safety check could not verify the local jars. Reload was cancelled; current expansions remain loaded.");
                                return;
                            }
                            main.reloadConf(sender, false, verification);
                        } finally {
                            reloadPending.set(false);
                        }
                    });
                } catch (RuntimeException e) {
                    reloadPending.set(false);
                    if (!closed.get()) {
                        main.getLogger().log(Level.SEVERE, "Could not schedule the expansion reload callback", e);
                    }
                }
            });
        } catch (RuntimeException e) {
            reloadPending.set(false);
            throw e;
        }
    }

    public CompletableFuture<Verification> verifyDirectory() {
        try {
            final CompletableFuture<Verification> result = new CompletableFuture<>();
            main.getScheduler().runTaskAsynchronously(() -> {
                try {
                    result.complete(inspectFiles(listExpansionFiles()));
                } catch (RuntimeException e) {
                    if (closed.get()) {
                        result.complete(null);
                        return;
                    }
                    main.getLogger().log(Level.SEVERE, "Expansion safety check failed; local expansion jars will not be loaded.", e);
                    result.complete(null);
                }
            });
            return result;
        } catch (RuntimeException e) {
            main.getLogger().log(Level.SEVERE, "Could not schedule expansion safety check; local expansion jars will not be loaded.", e);
            return CompletableFuture.completedFuture(null);
        }
    }

    public CompletableFuture<Boolean> verifyFiles(@NotNull final Collection<File> files) {
        // Unreadable files are skipped by the check, so they must not count as verified here.
        return verifyFilesDetailed(files).thenApply(verification -> verification != null && verification.isVerified()
                && verification.getFiles().size() == new HashSet<>(files).size());
    }

    public CompletableFuture<Verification> verifyFilesDetailed(@NotNull final Collection<File> files) {
        try {
            final CompletableFuture<Verification> result = new CompletableFuture<>();
            main.getScheduler().runTaskAsynchronously(() -> {
                try {
                    result.complete(inspectFiles(files));
                } catch (RuntimeException e) {
                    if (closed.get()) {
                        result.complete(null);
                        return;
                    }
                    main.getLogger().log(Level.SEVERE, "Expansion safety check failed; expansion jars will not be loaded.", e);
                    result.complete(null);
                }
            });
            return result;
        } catch (RuntimeException e) {
            main.getLogger().log(Level.SEVERE, "Could not schedule expansion safety check", e);
            return CompletableFuture.completedFuture(null);
        }
    }

    public void close() {
        final DownloadRequest request;
        synchronized (this) {
            closed.set(true);
            request = currentRequest;
        }
        if (request != null) {
            // onDisable runs on the server thread; interrupt below and leave disconnect() to the worker.
            request.cancel(false);
        }
        downloader.shutdownNow();
        reloadPending.set(false);
    }

    private Verification inspectFiles(final Collection<File> requestedFiles) {
        if (requestedFiles == null) {
            return new Verification(Collections.emptyMap(), false, false, Collections.emptySet());
        }
        final Map<File, List<Object>> files = snapshot(requestedFiles);
        if (closed.get()) {
            return new Verification(files, false, false, Collections.emptySet());
        }
        if (files.isEmpty() || !main.getPlaceholderAPIConfig().detectMaliciousExpansions()) {
            return new Verification(files, true, false, files.keySet());
        }

        final Set<String> knownMaliciousExpansions = loadHashes(this::recheckExpansions);
        if (knownMaliciousExpansions == null) {
            return new Verification(files, false, false, Collections.emptySet());
        }
        return inspectFiles(files, knownMaliciousExpansions);
    }

    private Verification inspectFiles(final Map<File, List<Object>> files,
                                      final Set<String> knownMaliciousExpansions) {
        final Set<String> maliciousPaths = new HashSet<>();
        final Map<File, List<Object>> readableFiles = new HashMap<>();
        if (!knownMaliciousExpansions.isEmpty()) {
            for (Map.Entry<File, List<Object>> entry : files.entrySet()) {
                final File file = entry.getKey();
                try {
                    final String hash = Files.asByteSource(file).hash(Hashing.sha256()).toString();
                    if (knownMaliciousExpansions.contains(hash)) {
                        maliciousPaths.add(file.getAbsolutePath());
                    } else {
                        readableFiles.put(file, entry.getValue());
                    }
                } catch (IOException e) {
                    main.getLogger().log(Level.WARNING, "Skipping unreadable expansion file " + file.getAbsolutePath(), e);
                }
            }
            if (closed.get()) {
                return new Verification(files, false, false, Collections.emptySet());
            }
            if (!maliciousPaths.isEmpty()) {
                if (isServerPaused()) {
                    shutdownIfMalicious(maliciousPaths);
                } else if (!closed.get()) {
                    try {
                        main.getScheduler().runTask(() -> shutdownIfMalicious(maliciousPaths));
                        if (isServerPaused()) {
                            shutdownIfMalicious(maliciousPaths);
                        }
                    } catch (RuntimeException e) {
                        main.getLogger().log(Level.SEVERE, "Could not schedule server shutdown after a matching expansion hash.", e);
                    }
                }
                return new Verification(files, false, true, Collections.emptySet());
            }
        } else {
            readableFiles.putAll(files);
        }

        return new Verification(readableFiles, sameSnapshot(readableFiles), false, readableFiles.keySet());
    }

    private List<File> listExpansionFiles() {
        final File folder = main.getLocalExpansionManager().getExpansionsFolder();
        if (!folder.isDirectory()) {
            main.getLogger().severe("Expansion safety check could not inspect the local expansion directory.");
            return null;
        }
        final File[] files = folder.listFiles((dir, name) -> name.endsWith(".jar"));
        if (files == null) {
            main.getLogger().severe("Expansion safety check could not list the local expansion directory.");
            return null;
        }
        return Arrays.asList(files);
    }

    private Map<File, List<Object>> snapshot(final Collection<File> requestedFiles) {
        final Map<File, List<Object>> snapshot = new HashMap<>();
        for (File input : requestedFiles) {
            final File file = input.toPath().toAbsolutePath().normalize().toFile();
            try {
                final BasicFileAttributes attributes = java.nio.file.Files.readAttributes(file.toPath(), BasicFileAttributes.class);
                snapshot.put(file, Arrays.asList(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey()));
            } catch (IOException e) {
                main.getLogger().log(Level.WARNING, "Skipping expansion file that could not be inspected " + file.getAbsolutePath(), e);
            }
        }
        return snapshot;
    }

    private boolean sameSnapshot(final Map<File, List<Object>> snapshot) {
        return snapshot.equals(snapshot(snapshot.keySet()));
    }

    /**
     * Returns the newest hash list that is available without a long wait, or null if there is none.
     *
     * @param onLateHashes receives the new list if it only arrives after the cached one was returned
     */
    Set<String> loadHashes(final Consumer<Set<String>> onLateHashes) {
        final Set<String> cached = readCachedHashes();
        final DownloadRequest request = startDownload();
        if (request == null) {
            return null;
        }

        try {
            return request.result.get(cached == null ? requestTimeoutMs : cacheFallbackMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.log(Level.WARNING, "Interrupted while downloading anti malware hash check list", e);
            return null;
        } catch (TimeoutException e) {
            if (cached != null) {
                logger.warning("The anti malware hash check list is slow to download, using the last cached list for now. Expansions will be checked again once the new list arrives.");
                if (request.late.compareAndSet(false, true)) {
                    request.result.whenComplete((hashes, exception) -> handleLateHashes(onLateHashes, hashes, exception));
                }
                return cached;
            }
            request.cancel(true);
            logger.log(Level.WARNING, "Failed to download anti malware hash check list from " + hashListUrl, e);
        } catch (ExecutionException | CancellationException e) {
            if (closed.get()) {
                return null;
            }
            logger.log(Level.WARNING, "Failed to download anti malware hash check list from " + hashListUrl, e);
            if (cached != null) {
                logger.warning("Using the last cached anti malware hash check list; cached lists have no age limit and may be stale.");
                return cached;
            }
        }

        logger.severe("PlaceholderAPI could not verify local expansion jars because it could not download its malicious expansion hash list and has no cached copy. The local expansions were not loaded. Check HTTPS access to check.placeholderapi.com, then run /papi reload to retry.");
        return null;
    }

    private Set<String> readCachedHashes() {
        try (InputStream input = java.nio.file.Files.newInputStream(cache)) {
            return readHashes(input);
        } catch (IOException ignored) {
            // A missing or invalid cache requires a successful download before external jars load.
            return null;
        }
    }

    /**
     * Starts a download, or joins the one that is already running. Returns null once closed.
     */
    private synchronized DownloadRequest startDownload() {
        if (closed.get()) {
            return null;
        }
        if (currentRequest != null && !currentRequest.result.isDone()) {
            return currentRequest;
        }

        final DownloadRequest request = new DownloadRequest();
        downloader.execute(() -> runDownload(request));
        final Future<?> timeout = downloader.schedule(() -> {
            request.result.completeExceptionally(new TimeoutException("No complete response within " + requestTimeoutMs + "ms"));
            request.cancel(true);
        }, requestTimeoutMs, TimeUnit.MILLISECONDS);
        request.result.whenComplete((hashes, exception) -> timeout.cancel(false));
        currentRequest = request;
        return request;
    }

    private void runDownload(final DownloadRequest request) {
        final Set<String> hashes;
        try {
            hashes = downloadHashes(request);
        } catch (Throwable e) {
            request.result.completeExceptionally(e);
            return;
        }

        // Hand the list over before saving it, so a failed save can never skip a check.
        request.result.complete(hashes);
        if (closed.get()) {
            return;
        }
        try {
            saveHashes(cache, hashes);
        } catch (IOException e) {
            if (!closed.get()) {
                logger.log(Level.WARNING, "Failed to cache anti malware hash check list", e);
            }
        }
    }

    private void handleLateHashes(final Consumer<Set<String>> onLateHashes, final Set<String> hashes,
                                  final Throwable exception) {
        if (closed.get()) {
            return;
        }
        if (exception != null) {
            logger.log(Level.WARNING, "Failed to refresh the anti malware hash check list in the background; the cached list remains in use.", exception);
            return;
        }
        try {
            onLateHashes.accept(hashes);
        } catch (RuntimeException e) {
            logger.log(Level.SEVERE, "Failed to check expansions against the new anti malware hash check list", e);
        }
    }

    private void recheckExpansions(final Set<String> hashes) {
        if (!main.getPlaceholderAPIConfig().detectMaliciousExpansions()) {
            return;
        }
        final List<File> files = listExpansionFiles();
        if (files != null) {
            inspectFiles(snapshot(files), hashes);
        }
    }

    private Set<String> downloadHashes(final DownloadRequest request) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URI(hashListUrl).toURL().openConnection();
        if (closed.get() || !request.attach(connection)) {
            connection.disconnect();
            throw new IOException("Expansion safety check was cancelled or closed");
        }
        try {
            if (closed.get() || request.isCancelled()) {
                connection.disconnect();
                throw new IOException("Expansion safety check was cancelled or closed");
            }
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", CloudExpansionManager.USER_AGENT);
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Unexpected HTTP status: " + connection.getResponseCode());
            }
            try (InputStream input = connection.getInputStream()) {
                return readHashes(input);
            }
        } finally {
            request.clear(connection);
            connection.disconnect();
        }
    }

    static final class DownloadRequest {
        private final CompletableFuture<Set<String>> result = new CompletableFuture<>();
        private final AtomicBoolean late = new AtomicBoolean();
        private boolean cancelled;
        private HttpURLConnection connection;

        synchronized boolean attach(final HttpURLConnection connection) {
            if (cancelled) {
                return false;
            }
            this.connection = connection;
            return true;
        }

        synchronized boolean isCancelled() {
            return cancelled;
        }

        synchronized void clear(final HttpURLConnection connection) {
            if (this.connection == connection) {
                this.connection = null;
            }
        }

        void cancel(final boolean disconnect) {
            final HttpURLConnection connection;
            synchronized (this) {
                cancelled = true;
                connection = disconnect ? this.connection : null;
                if (disconnect) {
                    this.connection = null;
                }
            }
            result.cancel(false);
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    static Set<String> readHashes(final InputStream input) throws IOException {
        final ByteArrayOutputStream response = new ByteArrayOutputStream();
        final byte[] buffer = new byte[8192];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("Anti malware hash list download interrupted");
            }
            if (response.size() + count > MAX_HASH_LIST_BYTES) {
                throw new IOException("Anti malware hash list exceeds size limit");
            }
            response.write(buffer, 0, count);
        }

        final Set<String> hashes = new HashSet<>();
        for (String line : new String(response.toByteArray(), StandardCharsets.UTF_8).split("\\r?\\n")) {
            final String hash = line.trim().toLowerCase(Locale.ROOT);
            if (hash.isEmpty()) {
                continue;
            }
            if (!HASH_PATTERN.matcher(hash).matches()) {
                throw new IOException("Invalid anti malware hash list");
            }
            hashes.add(hash);
        }
        if (hashes.isEmpty()) {
            throw new IOException("Empty anti malware hash list");
        }
        return hashes;
    }

    private static void saveHashes(final Path cache, final Set<String> hashes) throws IOException {
        final Path temporary = java.nio.file.Files.createTempFile(cache.getParent(), "malware-hashes-", ".tmp");
        try {
            java.nio.file.Files.write(temporary, String.join("\n", hashes).getBytes(StandardCharsets.UTF_8));
            try {
                java.nio.file.Files.move(temporary, cache, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                java.nio.file.Files.move(temporary, cache, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            java.nio.file.Files.deleteIfExists(temporary);
        }
    }

    private boolean shutdownIfMalicious(final Set<String> maliciousPaths) {
        synchronized (this) {
            if (closed.get() || maliciousPaths.isEmpty() || !maliciousShutdownRequested.compareAndSet(false, true)) {
                return false;
            }

            main.getLogger().severe(String.format(MESSAGE, maliciousPaths.stream().map(p -> "HASH OF " + p + " MATCHES KNOWN MALICIOUS EXPANSION DELETE IMMEDIATELY\n").collect(Collectors.joining())));
            main.getServer().shutdown();
            return true;
        }
    }

    private boolean isServerPaused() {
        try {
            return Boolean.TRUE.equals(main.getServer().getClass().getMethod("isPaused").invoke(main.getServer()));
        } catch (ReflectiveOperationException | LinkageError ignored) {
            return false;
        }
    }

    public final class Verification {
        private final Map<File, List<Object>> files;
        private final boolean verified;
        private final boolean matched;
        private final List<File> paths;

        private Verification(final Map<File, List<Object>> files, final boolean verified,
                             final boolean matched, final Set<File> paths) {
            this.files = files;
            this.verified = verified;
            this.matched = matched;
            this.paths = Collections.unmodifiableList(new ArrayList<>(paths));
        }

        public boolean isVerified() {
            return verified;
        }

        public boolean isMatched() {
            return matched;
        }

        public List<File> getFiles() {
            return paths;
        }

        public boolean isCurrent(final File file) {
            if (closed.get()) {
                return false;
            }
            final File normalized = file.toPath().toAbsolutePath().normalize().toFile();
            final List<Object> expected = files.get(normalized);
            if (expected == null) {
                return false;
            }
            try {
                final BasicFileAttributes attributes = java.nio.file.Files.readAttributes(normalized.toPath(), BasicFileAttributes.class);
                return expected.equals(Arrays.asList(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey()));
            } catch (IOException e) {
                return false;
            }
        }
    }
}
