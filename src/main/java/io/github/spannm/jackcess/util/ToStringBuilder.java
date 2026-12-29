/*
 * Copyright (C) 2024- Markus Spann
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

import io.github.spannm.jackcess.impl.ByteUtil;
import io.github.spannm.jackcess.impl.PageChannel;

import java.lang.reflect.Array;
import java.nio.ByteBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Builder for {@link Object#toString()} methods.
 */
public class ToStringBuilder {
    /**
     * Thread-local registry for cycle detection during {@code appendInternal}.
     * Using {@link ThreadLocal} ensures thread safety without synchronization:
     * each thread gets its own independent {@link Set}, so concurrent calls to
     * {@code toString()} on different threads cannot interfere with each other.
     * <p>
     * The set is backed by an {@link IdentityHashMap} so that membership checks
     * use reference equality ({@code ==}) instead of {@code equals}/{@code hashCode}.
     * This is required because {@code hashCode()} on a self-referencing collection
     * (e.g. {@code list.add(list)}) would itself cause a {@link StackOverflowError}.
     */
    private static final ThreadLocal<Set<Object>> OBJ_REGISTRY = // NOSONAR S5164 - remove() is called in appendInternal's finally block once the registry empties
        ThreadLocal.withInitial(() -> Collections.newSetFromMap(new IdentityHashMap<>()));

    private final StringBuilder              buffer;
    private final Object                     object;

    private final String                     fieldSeparator;
    private final boolean                    fieldSeparatorAtStart;
    private final String                     fieldNameValueSeparator;
    private final String                     contentStart;
    private final String                     contentEnd;
    private final String                     nullText;
    private final String                     implSuffix;
    private boolean                          useIdentityHashCode;
    private static final int                 MAX_BYTE_DETAIL_LEN = 20;

    ToStringBuilder(Object object, String fieldSeparator, boolean fieldSeparatorAtStart, String fieldNameValueSeparator, String contentEnd, boolean useIdentityHashCode) {
        buffer = new StringBuilder(512);
        this.object = object;
        this.fieldSeparator = Optional.ofNullable(fieldSeparator).orElse(",");
        this.fieldSeparatorAtStart = fieldSeparatorAtStart;
        this.fieldNameValueSeparator = Optional.ofNullable(fieldNameValueSeparator).orElse("=");
        contentStart = "[";
        this.contentEnd = Optional.ofNullable(contentEnd).orElse("]");
        nullText = "<null>";
        implSuffix = "Impl";
        this.useIdentityHashCode = useIdentityHashCode;

        if (this.object != null) {
            buffer.append(object instanceof String ? object : getShortClassName(object.getClass(), implSuffix));
            if (this.useIdentityHashCode) {
                buffer.append('@').append(Integer.toHexString(System.identityHashCode(this.object)));
            }

            buffer.append(contentStart);
            if (this.fieldSeparatorAtStart) {
                buffer.append(this.fieldSeparator);
            }
        }
    }

    public static ToStringBuilder valueBuilder(Object obj) {
        return new ToStringBuilder(obj, null, false, null, null, false);
    }

    public static ToStringBuilder builder(Object obj) {
        return new ToStringBuilder(obj, System.lineSeparator() + "  ", true, ": ", System.lineSeparator() + "]", true);
    }

    public ToStringBuilder append(String fieldName, Object value) {
        if (fieldName != null) {
            buffer.append(fieldName).append(fieldNameValueSeparator);
        }

        if (value == null) {
            buffer.append(nullText);
        } else {
            appendInternal(buffer, fieldName, value);
        }

        buffer.append(fieldSeparator);
        return this;
    }

    /**
     * Appends the field only if {@code value} is non-null; null values are silently skipped.
     * Use {@link #append(String, Object)} if null should be rendered as {@code <null>}.
     */
    public ToStringBuilder appendIgnoreNull(String fieldName, Object value) {
        if (value != null) {
            append(fieldName, value);
        }
        return this;
    }

    @Override
    public String toString() {
        if (object == null) {
            buffer.append(nullText);
        } else {
            removeLastFieldSeparator(buffer, fieldSeparator);
            buffer.append(contentEnd);
        }
        return buffer.toString();
    }

    void appendInternal(StringBuilder sb, String fieldName, Object value) {
        boolean primitiveWrapper = value instanceof Number || value instanceof Boolean || value instanceof Character;
        Set<Object> registry = OBJ_REGISTRY.get();
        if (registry.contains(value) && !primitiveWrapper) {
            sb.append(value.getClass().getName()).append('@').append(Integer.toHexString(System.identityHashCode(value)));
            return;
        }

        registry.add(value); // register object

        try {
            if (value instanceof byte[]) {
                ByteBuffer bb = PageChannel.wrap((byte[]) value);
                int len = bb.remaining();
                sb.append('(').append(len).append(") ").append(ByteUtil.toHexString(bb, bb.position(), Math.min(len, MAX_BYTE_DETAIL_LEN)));
                if (len > MAX_BYTE_DETAIL_LEN) {
                    sb.append("...");
                }
            } else if (value.getClass().isArray()) {
                sb.append('{');
                for (int i = 0; i < Array.getLength(value); i++) {
                    Object item = Array.get(value, i);
                    if (i > 0) {
                        sb.append(fieldSeparator);
                    }
                    if (item == null) {
                        sb.append(nullText);
                    } else {
                        appendInternal(sb, fieldName, item); // recursive call
                    }
                }
                sb.append('}');
            } else if (value instanceof Collection<?>) {
                String str = ((Collection<?>) value).stream().map(v -> v == null ? nullText : v.toString()).collect(Collectors.joining(","));
                sb.append('[').append(str).append(']');
            } else if (value instanceof Map<?, ?>) {
                String str = ((Map<?, ?>) value).entrySet().stream().map(e -> e.getKey() + "=" + (e.getValue() == null ? nullText : e.getValue())).collect(Collectors.joining(","));
                sb.append('{').append(str).append('}');
            } else {
                sb.append(value);
            }
        } finally {
            registry.remove(value); // unregister object
            if (registry.isEmpty()) {
                // avoid retaining an (empty) Set in this thread's ThreadLocal storage once unwound
                OBJ_REGISTRY.remove();
            }
        }
    }

    static String getShortClassName(Class<?> clazz, String implSuffix) {
        String nm = clazz.getSimpleName();
        if (nm.endsWith(implSuffix)) {
            nm = nm.substring(0, nm.length() - implSuffix.length());
        }
        return nm;
    }

    static void removeLastFieldSeparator(StringBuilder buffer, String fieldSeparator) {
        int len = buffer.length();
        int sepLen = fieldSeparator.length();
        if (len > 0 && sepLen > 0 && len >= sepLen) {
            for (int i = 0; i < sepLen; i++) {
                if (buffer.charAt(len - 1 - i) != fieldSeparator.charAt(sepLen - 1 - i)) {
                    return;
                }
            }
            buffer.setLength(len - sepLen);
        }
    }

}
