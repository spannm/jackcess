/*
 * Copyright (c) 2027 Markus Spann
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.spannm.jackcess.impl;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Encoding logic for text index entries of sort orders which differ from "General Legacy" in a few letters only.
 * <p>
 * The codes were read from indexes which Access built for every character of the Basic Multilingual Plane. All
 * characters not listed here have the same codes as in {@link GeneralLegacyIndexCodes}. The Russian sort order does not
 * differ at all and therefore has no instance.
 *
 * @see ColumnImpl#TURKISH_SORT_ORDER
 * @see ColumnImpl#UKRAINIAN_SORT_ORDER
 * @since 5.4.0
 */
final class LocalizedIndexCodes extends GeneralLegacyIndexCodes {

    /**
     * Turkish sorts the dotless i before the dotted one. The other letters with diacritics follow their base letter
     * instead of being a variant of it.
     */
    static final LocalizedIndexCodes TURKISH_INSTANCE = new LocalizedIndexCodes(
        "I\u0131", "5806",
        "\u0130", "59",
        "\u0132", "58065B",
        "\u00c7\u00e7", "4E03",
        "\u011e\u011f", "5602",
        "\u00d6\u00f6", "6502",
        "\u015e\u015f", "6C07",
        "\u00dc\u00fc", "7003");

    /** Ukrainian sorts the soft sign at the end of the alphabet. */
    static final LocalizedIndexCodes UKRAINIAN_INSTANCE = new LocalizedIndexCodes("\u042c\u044c", "795D");

    /** handlers of the characters which differ from General Legacy */
    private final Map<Character, CharHandler> handlers;

    /**
     * Creates the codes of a sort order.
     *
     * @param charsAndCodes alternately the characters which share a code and their inline bytes in hexadecimal form
     */
    private LocalizedIndexCodes(String... charsAndCodes) {
        Map<Character, CharHandler> map = new HashMap<>();
        for (int i = 0; i < charsAndCodes.length; i += 2) {
            CharHandler handler = Type.SIMPLE.parseCodes(new String[] {charsAndCodes[i + 1]});
            for (char c : charsAndCodes[i].toCharArray()) {
                map.put(c, handler);
            }
        }
        handlers = Collections.unmodifiableMap(map);
    }

    /**
     * Returns the CharHandler for the given character.
     */
    @Override
    CharHandler getCharHandler(char c) {
        CharHandler handler = handlers.get(c);
        return handler != null ? handler : super.getCharHandler(c);
    }

}
