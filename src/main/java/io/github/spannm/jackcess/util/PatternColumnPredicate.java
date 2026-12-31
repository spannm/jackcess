/*
 * Copyright (c) 2016 James Ahlborn
 * Copyright (c) 2024 Markus Spann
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
package io.github.spannm.jackcess.util;

import io.github.spannm.jackcess.impl.ColumnImpl;
import io.github.spannm.jackcess.impl.expr.Expressionator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Predicate which tests a column value against a {@link Pattern}. The static factory methods can be used to construct
 * the Pattern from various forms of wildcard pattern syntaxes.
 * <p>
 * This class can be used as a value pattern in the various Cursor search methods, e.g.
 * {@link io.github.spannm.jackcess.Cursor#findFirstRow(io.github.spannm.jackcess.Column,Object)}.
 */
public class PatternColumnPredicate implements Predicate<Object> {
    private static final int LIKE_REGEX_FLAGS    = Pattern.DOTALL;
    private static final int CI_LIKE_REGEX_FLAGS = LIKE_REGEX_FLAGS | Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    private final Pattern pattern;

    public PatternColumnPredicate(Pattern pattern) {
        this.pattern = pattern;
    }

    @Override
    public boolean test(Object value) {
        try {
            // convert column value to string
            CharSequence cs = ColumnImpl.toCharSequence(value);

            return pattern.matcher(cs).matches();
        } catch (IOException ex) {
            throw new UncheckedIOException("Could not coerece column value to string", ex);
        }
    }

    private static Pattern sqlLikeToRegex(
            String value, boolean caseInsensitive) {
        StringBuilder sb = new StringBuilder(value.length());

        for (int i = 0; i < value.length(); ++i) {
            char c = value.charAt(i);

            if (c == '%') {
                sb.append(".*");
            } else if (c == '_') {
                sb.append('.');
            } else if (c == '\\') {
                if (i + 1 < value.length()) {
                    appendLiteralChar(sb, value.charAt(++i));
                }
            } else {
                appendLiteralChar(sb, c);
            }
        }

        int flags = caseInsensitive ? CI_LIKE_REGEX_FLAGS : LIKE_REGEX_FLAGS;
        return Pattern.compile(sb.toString(), flags);
    }

    private static void appendLiteralChar(StringBuilder sb, char c) {
        if (Expressionator.isRegexSpecialChar(c)) {
            sb.append('\\');
        }
        sb.append(c);
    }

    /**
     * Returns a PatternColumnPredicate which tests values against the given ms access wildcard pattern (always case
     * insensitive).
     *
     * @return a PatternColumnPredicate which tests values against the given ms access wildcard pattern (always case
     *         insensitive)
     */
    public static PatternColumnPredicate forAccessLike(String pattern) {
        return new PatternColumnPredicate(Expressionator.likePatternToRegex(pattern));
    }

    /**
     * Returns a PatternColumnPredicate which tests values against the given sql like pattern (supports escape char
     * '\').
     *
     * @return a PatternColumnPredicate which tests values against the given sql like pattern (supports escape char '\')
     */
    public static PatternColumnPredicate forSqlLike(String pattern) {
        return forSqlLike(pattern, false);
    }

    /**
     * Returns a PatternColumnPredicate which tests values against the given sql like pattern (supports escape char
     * '\'), optionally case insensitive.
     *
     * @return a PatternColumnPredicate which tests values against the given sql like pattern (supports escape char
     *         '\'), optionally case insensitive
     */
    public static PatternColumnPredicate forSqlLike(
            String pattern, boolean caseInsensitive) {
        return new PatternColumnPredicate(sqlLikeToRegex(pattern, caseInsensitive));
    }

    /**
     * Returns a PatternColumnPredicate which tests values against the given java regex pattern.
     *
     * @return a PatternColumnPredicate which tests values against the given java regex pattern
     */
    public static PatternColumnPredicate forJavaRegex(String pattern) {
        return new PatternColumnPredicate(Pattern.compile(pattern));
    }
}
