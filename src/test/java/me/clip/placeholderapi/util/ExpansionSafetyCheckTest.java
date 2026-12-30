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

    private static String repeated(final char value) {
        final StringBuilder result = new StringBuilder(64);
        for (int i = 0; i < 64; i++) {
            result.append(value);
        }
        return result.toString();
    }
}
