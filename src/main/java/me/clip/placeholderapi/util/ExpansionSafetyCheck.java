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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
                    "If you're seeing this after downloading an expansion however, PAPI hasn't loaded any of the malicious expansions above so you should be safe to simply delete the expansion in question.\n" +
                    "###############################################\n" +
                    "###############################################";

    private static final String HASH_LIST_URL = "https://check.placeholderapi.com";
    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final int READ_TIMEOUT_MS = 3000;
    private static final int REQUEST_TIMEOUT_MS = 5000;
    private static final int MAX_HASH_LIST_BYTES = 1024 * 1024;
    private static final Pattern HASH_PATTERN = Pattern.compile("[0-9a-f]{64}");

    private final PlaceholderAPIPlugin main;
    private final AtomicBoolean reloadPending = new AtomicBoolean();
    private final ThreadPoolExecutor downloader = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), runnable -> {
        final Thread thread = new Thread(runnable, "PlaceholderAPI-safety-check");
        thread.setDaemon(true);
        return thread;
    });

    public ExpansionSafetyCheck(@NotNull final PlaceholderAPIPlugin main) {
        this.main = main;
    }

    public boolean runChecks() {
        return main.getPlaceholderAPIConfig().detectMaliciousExpansions()
                && shutdownIfMalicious(inspectExpansions().maliciousPaths);
    }

    public void reload(@NotNull final CommandSender sender) {
        if (!reloadPending.compareAndSet(false, true)) {
            Msg.msg(sender, "&eAn expansion safety check is already in progress.");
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
                    if (downloader.isShutdown()) {
                        reloadPending.set(false);
                        return;
                    }
                    main.getScheduler().runTask(() -> {
                        try {
                            if (!main.isEnabled() || downloader.isShutdown() || shutdownIfMalicious(inspection.maliciousPaths)) {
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

    public void close() {
        downloader.shutdownNow();
        reloadPending.set(false);
    }

    private Inspection inspectExpansions() {
        final Set<String> knownMaliciousExpansions = main.getLocalExpansionManager().getExpansionsFolder().exists()
                ? loadHashes() : Collections.emptySet();
        final Map<File, List<Object>> files = snapshotExpansions();
        final Set<String> maliciousPaths = new HashSet<>();

        if (!knownMaliciousExpansions.isEmpty()) {
            for (File file : files.keySet()) {
                try {
                    final String hash = Files.asByteSource(file).hash(Hashing.sha256()).toString();
                    if (knownMaliciousExpansions.contains(hash)) {
                        maliciousPaths.add(file.getAbsolutePath());
                    }
                } catch (IOException e) {
                    main.getLogger().log(Level.SEVERE, "Error occurred while trying to read " + file.getAbsolutePath(), e);
                }
            }
        }

        return new Inspection(files, maliciousPaths);
    }

    private Map<File, List<Object>> snapshotExpansions() {
        final File[] files = main.getLocalExpansionManager().getExpansionsFolder().listFiles(File::isFile);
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
        try {
            download = downloader.submit(ExpansionSafetyCheck::downloadHashes);
            final Set<String> hashes = download.get(REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            try {
                saveHashes(cache, hashes);
            } catch (IOException e) {
                main.getLogger().log(Level.WARNING, "Failed to cache anti malware hash check list", e);
            }
            return hashes;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException | RejectedExecutionException e) {
            main.getLogger().log(Level.WARNING, "Failed to download anti malware hash check list from " + HASH_LIST_URL, e);
        } finally {
            if (download != null) {
                download.cancel(true);
            }
        }

        try (InputStream input = java.nio.file.Files.newInputStream(cache)) {
            final Set<String> hashes = readHashes(input);
            main.getLogger().warning("Using the last cached anti malware hash check list.");
            return hashes;
        } catch (IOException e) {
            main.getLogger().log(Level.SEVERE, "Expansion safety check could not complete: no valid cached hash list is available.", e);
            return Collections.emptySet();
        }
    }

    private static Set<String> downloadHashes() throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URI(HASH_LIST_URL).toURL().openConnection();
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

    private static Set<String> readHashes(final InputStream input) throws IOException {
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
        for (String line : new String(response.toByteArray(), StandardCharsets.UTF_8).split("\\R")) {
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

        private Inspection(final Map<File, List<Object>> files, final Set<String> maliciousPaths) {
            this.files = files;
            this.maliciousPaths = maliciousPaths;
        }
    }
}
