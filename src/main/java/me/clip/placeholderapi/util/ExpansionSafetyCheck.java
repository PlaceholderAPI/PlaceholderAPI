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
import java.util.Collection;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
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
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int REQUEST_TIMEOUT_MS = 20000;
    private static final int MAX_HASH_LIST_BYTES = 1024 * 1024;
    private static final Pattern HASH_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final PlaceholderAPIPlugin main;
    private final AtomicBoolean reloadPending = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadPoolExecutor downloader = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), runnable -> {
        final Thread thread = new Thread(runnable, "PlaceholderAPI-safety-check-download");
        thread.setDaemon(true);
        return thread;
    });

    public ExpansionSafetyCheck(@NotNull final PlaceholderAPIPlugin main) {
        this.main = main;
    }

    public void runStartupCheck(@NotNull final Runnable onSafe) {
        if (!main.getPlaceholderAPIConfig().detectMaliciousExpansions()) {
            onSafe.run();
            return;
        }

        try {
            main.getScheduler().runTaskAsynchronously(() -> {
                final Inspection inspection;
                try {
                    inspection = inspectExpansions();
                } catch (RuntimeException e) {
                    main.getLogger().log(Level.SEVERE, "Expansion safety check failed; local expansion jars will not be loaded.", e);
                    return;
                }
                if (closed.get()) {
                    return;
                }
                if (shutdownIfMalicious(inspection.maliciousPaths)) {
                    return;
                }
                if (!inspection.verified) {
                    main.getLogger().severe("Local expansion jars were withheld because the safety check could not verify them. Fix the hash-list connection or set detect_malicious_expansions to false to load them.");
                    return;
                }
                main.getScheduler().runTask(() -> {
                    if (main.isEnabled() && !closed.get() && inspection.files.equals(snapshotExpansions())) {
                        onSafe.run();
                    } else if (!closed.get()) {
                        main.getLogger().warning("Local expansion jars changed during the safety check and were withheld. Run /papi reload to check again.");
                    }
                });
            });
        } catch (RuntimeException e) {
            main.getLogger().log(Level.SEVERE, "Could not schedule expansion safety check; local expansion jars will not be loaded.", e);
        }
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
                main.reloadConf(sender);
            } finally {
                reloadPending.set(false);
            }
            return;
        }

        try {
            Msg.msg(sender, "&eChecking expansions before reloading...");
            main.getScheduler().runTaskAsynchronously(() -> {
                try {
                    final Inspection inspection = inspectExpansions();
                    if (closed.get()) {
                        reloadPending.set(false);
                        return;
                    }
                    if (shutdownIfMalicious(inspection.maliciousPaths)) {
                        reloadPending.set(false);
                        return;
                    }
                    main.getScheduler().runTask(() -> {
                        try {
                            if (!main.isEnabled() || closed.get()) {
                                return;
                            }

                            if (!inspection.verified) {
                                Msg.msg(sender, "&cExpansion safety check could not verify the local jars. Reload was cancelled.");
                                return;
                            }

                            if (!inspection.files.equals(snapshotExpansions())) {
                                Msg.msg(sender, "&cExpansions changed during the safety check. Please reload again.");
                                return;
                            }

                            main.reloadConf(sender);
                        } finally {
                            reloadPending.set(false);
                        }
                    });
                } catch (RuntimeException e) {
                    reloadPending.set(false);
                    main.getLogger().log(Level.SEVERE, "Failed to complete expansion safety check", e);
                }
            });
        } catch (RuntimeException e) {
            reloadPending.set(false);
            throw e;
        }
    }

    public CompletableFuture<Boolean> verifyFiles(@NotNull final Collection<File> files) {
        if (!main.getPlaceholderAPIConfig().detectMaliciousExpansions()) {
            return CompletableFuture.completedFuture(true);
        }

        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        try {
            main.getScheduler().runTaskAsynchronously(() -> {
                try {
                    final Inspection inspection = inspectExpansions();
                    final boolean malicious = shutdownIfMalicious(inspection.maliciousPaths);
                    result.complete(!closed.get() && !malicious && inspection.verified
                            && inspection.files.keySet().containsAll(files)
                            && inspection.files.equals(snapshotExpansions()));
                } catch (RuntimeException e) {
                    main.getLogger().log(Level.SEVERE, "Expansion safety check failed; expansion jars will not be loaded.", e);
                    result.complete(false);
                }
            });
        } catch (RuntimeException e) {
            main.getLogger().log(Level.SEVERE, "Could not schedule expansion safety check", e);
            result.complete(false);
        }
        return result;
    }

    public void close() {
        closed.set(true);
        downloader.shutdownNow();
        reloadPending.set(false);
    }

    private Inspection inspectExpansions() {
        final Map<File, List<Object>> files = snapshotExpansions();
        final Set<String> maliciousPaths = new HashSet<>();
        if (!main.getLocalExpansionManager().getExpansionsFolder().isDirectory()) {
            main.getLogger().severe("Expansion safety check could not inspect the local expansion directory.");
            return new Inspection(files, maliciousPaths, false);
        }
        if (files.isEmpty()) {
            return new Inspection(files, maliciousPaths, true);
        }

        final Set<String> knownMaliciousExpansions = loadHashes();
        if (knownMaliciousExpansions == null) {
            return new Inspection(files, maliciousPaths, false);
        }

        if (!knownMaliciousExpansions.isEmpty()) {
            boolean fullyRead = true;
            for (File file : files.keySet()) {
                try {
                    final String hash = Files.asByteSource(file).hash(Hashing.sha256()).toString();
                    if (knownMaliciousExpansions.contains(hash)) {
                        maliciousPaths.add(file.getAbsolutePath());
                    }
                } catch (IOException e) {
                    fullyRead = false;
                    main.getLogger().log(Level.SEVERE, "Error occurred while trying to read " + file.getAbsolutePath(), e);
                }
            }
            return new Inspection(files, maliciousPaths, fullyRead);
        }

        return new Inspection(files, maliciousPaths, true);
    }

    private Map<File, List<Object>> snapshotExpansions() {
        final File[] files = main.getLocalExpansionManager().getExpansionsFolder().listFiles(file ->
                file.isFile() && file.getName().endsWith(".jar"));
        final Map<File, List<Object>> snapshot = new HashMap<>();
        if (files != null) {
            for (File file : files) {
                try {
                    final BasicFileAttributes attributes = java.nio.file.Files.readAttributes(file.toPath(), BasicFileAttributes.class);
                    snapshot.put(file, Arrays.asList(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey()));
                } catch (IOException e) {
                    snapshot.put(file, Arrays.asList(file.length(), file.lastModified()));
                }
            }
        }
        return snapshot;
    }

    private Set<String> loadHashes() {
        final Path cache = main.getDataFolder().toPath().resolve("malware-hashes.txt");
        Future<Set<String>> download = null;
        final AtomicReference<HttpURLConnection> connection = new AtomicReference<>();
        try {
            download = downloader.submit(() -> downloadHashes(connection));
            final Set<String> hashes = download.get(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            try {
                saveHashes(cache, hashes);
            } catch (IOException e) {
                main.getLogger().log(Level.WARNING, "Failed to cache anti malware hash check list", e);
            }
            return hashes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            main.getLogger().log(Level.WARNING, "Interrupted while downloading anti malware hash check list", e);
        } catch (ExecutionException | TimeoutException | java.util.concurrent.RejectedExecutionException e) {
            main.getLogger().log(Level.WARNING, "Failed to download anti malware hash check list from " + HASH_LIST_URL, e);
        } finally {
            if (download != null) {
                if (!download.isDone() && connection.get() != null) {
                    connection.get().disconnect();
                }
                download.cancel(true);
            }
        }

        try (InputStream input = java.nio.file.Files.newInputStream(cache)) {
            final Set<String> hashes = readHashes(input);
            main.getLogger().warning("Using the last cached anti malware hash check list.");
            return hashes;
        } catch (IOException e) {
            main.getLogger().log(Level.SEVERE, "Expansion safety check could not complete: no valid cached hash list is available.", e);
            return null;
        }
    }

    private static Set<String> downloadHashes(final AtomicReference<HttpURLConnection> activeConnection) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URI(HASH_LIST_URL).toURL().openConnection();
        activeConnection.set(connection);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        connection.setRequestProperty("User-Agent", CloudExpansionManager.USER_AGENT);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Unexpected HTTP status: " + connection.getResponseCode());
            }
            try (InputStream input = connection.getInputStream()) {
                return readHashes(input);
            }
        } finally {
            connection.disconnect();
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
        if (maliciousPaths.isEmpty()) {
            return false;
        }

        main.getLogger().severe(String.format(MESSAGE, maliciousPaths.stream().map(p -> "HASH OF " + p + " MATCHES KNOWN MALICIOUS EXPANSION DELETE IMMEDIATELY\n").collect(Collectors.joining())));

        main.getServer().shutdown();
        return true;
    }

    private static final class Inspection {
        private final Map<File, List<Object>> files;
        private final Set<String> maliciousPaths;
        private final boolean verified;

        private Inspection(final Map<File, List<Object>> files, final Set<String> maliciousPaths, final boolean verified) {
            this.files = files;
            this.maliciousPaths = maliciousPaths;
            this.verified = verified;
        }
    }
}
