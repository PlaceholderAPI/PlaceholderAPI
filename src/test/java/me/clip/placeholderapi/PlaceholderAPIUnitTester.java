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
 *
 * PlaceholderAPI is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package me.clip.placeholderapi;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

public final class PlaceholderAPIUnitTester {

    @Test
    void escapesPercentPlaceholders() {
        assertEquals("\\%player_name\\%", PlaceholderAPI.escapePlaceholders("%player_name%"));
    }

    @Test
    void escapesBracketPlaceholders() {
        assertEquals("\\{player_name\\}", PlaceholderAPI.escapePlaceholders("{player_name}"));
    }

    @Test
    void escapesBackslashes() {
        assertEquals("\\\\", PlaceholderAPI.escapePlaceholders("\\"));
    }

    @Test
    void leavesPlainTextUnchanged() {
        assertEquals("hello world", PlaceholderAPI.escapePlaceholders("hello world"));
        assertEquals("", PlaceholderAPI.escapePlaceholders(""));
    }
}
