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

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExpansionSafetyCheckTest {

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
