/*
 * This file is part of PlaceholderAPI
 *
 * PlaceholderAPI
 * Copyright (c) 2015 - 2026 PlaceholderAPI Team
 *
 * PlaceholderAPI free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package me.clip.placeholderapi.util;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExpansionSafetyCheckTest {
    private static final String OLD_HASH = repeated('a');
    private static final String NEW_HASH = repeated('b');

    @TempDir
    Path folder;
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger requests = new AtomicInteger();
    private final ExecutorService serverThreads = Executors.newCachedThreadPool();
    private HttpServer server;
    private ExpansionSafetyCheck check;

    @AfterEach
    void closeServer() {
        release.countDown();
        if (check != null) {
            check.close();
        }
        if (server != null) {
            server.stop(0);
        }
        serverThreads.shutdownNow();
    }

    @Test
    void usesTheNewListInsteadOfTheCacheWhenItArrivesInTime() throws IOException {
        writeCache();
        startCheck(0, 10000, 5000);

        assertEquals(Collections.singleton(NEW_HASH), check.loadHashes(hashes -> {}));
    }

    @Test
    void fallsBackToTheCacheAndHandsOverTheLateList() throws Exception {
        writeCache();
        startCheck(1, 10000, 100);
        final CompletableFuture<Set<String>> late = new CompletableFuture<>();

        assertEquals(Collections.singleton(OLD_HASH), check.loadHashes(late::complete));
        assertFalse(late.isDone());

        release.countDown();
        assertEquals(Collections.singleton(NEW_HASH), late.get(10, TimeUnit.SECONDS));
    }

    @Test
    void handsOverTheLateListEvenIfItCannotBeSaved() throws Exception {
        writeCache();
        startCheck(1, 10000, 100);
        final CompletableFuture<Set<String>> late = new CompletableFuture<>();
        check.loadHashes(late::complete);

        Files.delete(cache());
        Files.delete(cache().getParent());
        release.countDown();

        assertEquals(Collections.singleton(NEW_HASH), late.get(10, TimeUnit.SECONDS));
    }

    @Test
    void waitsPastTheCacheFallbackWhenThereIsNoCache() throws Exception {
        Files.createDirectories(cache().getParent());
        startCheck(1, 10000, 100);
        final CompletableFuture<Set<String>> loaded = CompletableFuture.supplyAsync(() -> check.loadHashes(hashes -> {}));
        Thread.sleep(400);
        assertFalse(loaded.isDone());

        release.countDown();
        assertEquals(Collections.singleton(NEW_HASH), loaded.get(10, TimeUnit.SECONDS));
    }

    @Test
    void aStuckDownloadIsCancelledAndDoesNotBlockTheNextOne() throws IOException {
        startCheck(1, 300, 100);

        assertNull(check.loadHashes(hashes -> {}));
        assertEquals(Collections.singleton(NEW_HASH), check.loadHashes(hashes -> {}));
        assertEquals(2, requests.get());
    }

    @Test
    void checksShareADownloadThatIsStillRunning() throws Exception {
        writeCache();
        startCheck(1, 10000, 100);

        assertEquals(Collections.singleton(OLD_HASH), check.loadHashes(hashes -> {}));
        assertEquals(Collections.singleton(OLD_HASH), check.loadHashes(hashes -> {}));
        assertEquals(1, requests.get());
    }

    private Path cache() {
        return folder.resolve("data").resolve("malware-hashes.txt");
    }

    private void writeCache() throws IOException {
        Files.createDirectories(cache().getParent());
        Files.write(cache(), OLD_HASH.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Serves NEW_HASH, holding back the first {@code stalled} responses until {@link #release} is counted down.
     */
    private void startCheck(final int stalled, final int requestTimeoutMs, final int cacheFallbackMs) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(serverThreads);
        server.createContext("/", exchange -> {
            if (requests.incrementAndGet() <= stalled) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            final byte[] body = NEW_HASH.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        final String url = "http://" + server.getAddress().getAddress().getHostAddress() + ":" + server.getAddress().getPort() + "/";
        check = new ExpansionSafetyCheck(null, cache(), Logger.getLogger("ExpansionSafetyCheckTest"), url,
                requestTimeoutMs, cacheFallbackMs);
    }


    @Test
    void readsWindowsLineEndings() throws IOException {
        final String first = repeated('a');
        final String second = repeated('b');

        final Set<String> hashes = ExpansionSafetyCheck.readHashes(new ByteArrayInputStream(
                (first + "\r\n" + second + "\r\n").getBytes(StandardCharsets.UTF_8)));

        final Set<String> expected = new HashSet<>();
        expected.add(first);
        expected.add(second);
        assertEquals(expected, hashes);
    }

    @Test
    void rejectsMalformedHashList() {
        assertThrows(IOException.class, () -> ExpansionSafetyCheck.readHashes(new ByteArrayInputStream(
                "not-a-hash\r\n".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void readsTwentyOneUniqueWindowsLineEndings() throws IOException {
        final StringBuilder response = new StringBuilder();
        final Set<String> expected = new HashSet<>();
        for (int i = 0; i < 21; i++) {
            final String hash = String.format("%064x", i + 1);
            response.append(hash).append("\r\n");
            expected.add(hash);
        }

        final Set<String> hashes = ExpansionSafetyCheck.readHashes(new ByteArrayInputStream(
                response.toString().getBytes(StandardCharsets.UTF_8)));

        assertEquals(expected, hashes);
        assertEquals(21, hashes.size());
    }

    @Test
    void rejectsAnEmptyHashList() {
        assertThrows(IOException.class, () -> ExpansionSafetyCheck.readHashes(new ByteArrayInputStream(
                "\r\n \n".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void cancellationOnlyDisconnectsItsOwnRequest() throws IOException {
        final ExpansionSafetyCheck.DownloadRequest first = new ExpansionSafetyCheck.DownloadRequest();
        final ExpansionSafetyCheck.DownloadRequest second = new ExpansionSafetyCheck.DownloadRequest();
        final TrackingConnection firstConnection = new TrackingConnection();
        final TrackingConnection secondConnection = new TrackingConnection();

        first.attach(firstConnection);
        second.attach(secondConnection);
        first.cancel(true);

        assertEquals(1, firstConnection.disconnects);
        assertEquals(0, secondConnection.disconnects);
        assertEquals(false, second.isCancelled());
    }

    @Test
    void queuedCancellationPreventsConnectionAttachment() throws IOException {
        final ExpansionSafetyCheck.DownloadRequest request = new ExpansionSafetyCheck.DownloadRequest();
        final TrackingConnection connection = new TrackingConnection();

        request.cancel(true);

        assertEquals(false, request.attach(connection));
        assertEquals(0, connection.disconnects);
    }

    @Test
    void shutdownCancellationDoesNotDisconnectOnTheCallingThread() throws IOException {
        final ExpansionSafetyCheck.DownloadRequest request = new ExpansionSafetyCheck.DownloadRequest();
        final TrackingConnection connection = new TrackingConnection();
        request.attach(connection);

        request.cancel(false);

        assertEquals(0, connection.disconnects);
        assertEquals(true, request.isCancelled());
    }

    private static final class TrackingConnection extends HttpURLConnection {
        private int disconnects;

        private TrackingConnection() throws IOException {
            super(new URL("http://127.0.0.1/"));
        }

        @Override
        public void disconnect() {
            disconnects++;
        }

        @Override
        public boolean usingProxy() {
            return false;
        }

        @Override
        public void connect() {}
    }

    private static String repeated(final char value) {
        final StringBuilder result = new StringBuilder(64);
        for (int i = 0; i < 64; i++) {
            result.append(value);
        }
        return result.toString();
    }
}
