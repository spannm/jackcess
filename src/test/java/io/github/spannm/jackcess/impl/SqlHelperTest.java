/*
 * Copyright (c) 2026 Markus Spann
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

import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.test.AbstractBaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URL;
import java.net.URLClassLoader;
import java.sql.Types;

import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialClob;

/**
 * Tests the handling of {@code java.sql} types with and without the {@code java.sql} module.
 */
@SuppressWarnings({"checkstyle:MethodName", "PMD.LinguisticNaming"})
final class SqlHelperTest extends AbstractBaseTest {

    @Test
    void instance_withJavaSql_readsBlobAndClob() throws Exception {
        SerialBlob blob = new SerialBlob(new byte[] {1, 2, 3});
        SerialClob clob = new SerialClob("text".toCharArray());

        assertThat(SqlHelper.INSTANCE.isBlob(blob)).isTrue();
        assertThat(SqlHelper.INSTANCE.getBlobBytes(blob)).containsExactly(1, 2, 3);
        assertThat(SqlHelper.INSTANCE.isClob(clob)).isTrue();
        assertThat(SqlHelper.INSTANCE.getClobString(clob)).hasToString("text");
    }

    @Test
    void instance_withoutJavaSql_usesFallback() throws Exception {
        try (URLClassLoader loader = new NoJavaSqlClassLoader()) {
            Class<?> sqlHelper = Class.forName(SqlHelper.class.getName(), true, loader);
            Object instance = sqlHelper.getField("INSTANCE").get(null);

            assertThat(sqlHelper.getClassLoader()).isSameAs(loader);
            assertThat(instance.getClass()).isSameAs(sqlHelper);
            assertThat(sqlHelper.getMethod("isBlob", Object.class).invoke(instance, "value")).isEqualTo(false);
        }
    }

    @Test
    void dataType_withoutJavaSql_mapsSqlTypes() throws Exception {
        try (URLClassLoader loader = new NoJavaSqlClassLoader()) {
            Class<?> dataType = Class.forName(DataType.class.getName(), true, loader);

            assertThat(dataType.getMethod("fromSQLType", int.class).invoke(null, Types.NVARCHAR)).hasToString("TEXT");
        }
    }

    @ParameterizedTest(name = "[{index}] {0}, length {1}")
    @CsvSource({
        "NCHAR, 10, TEXT",
        "NVARCHAR, 10, TEXT",
        "NVARCHAR, 1000, MEMO",
        "LONGNVARCHAR, 10, MEMO",
        "NCLOB, 10, MEMO",
        "TIME_WITH_TIMEZONE, 0, SHORT_DATE_TIME",
        "TIMESTAMP_WITH_TIMEZONE, 0, SHORT_DATE_TIME"
    })
    void fromSQLType_nationalAndTimeZoneTypes_returnsDataType(String typeName, int length, DataType expected) throws Exception {
        int sqlType = Types.class.getField(typeName).getInt(null);

        assertThat(DataType.fromSQLType(sqlType, length)).isEqualTo(expected);
    }

    /**
     * Class loader which loads the Jackcess classes, but behaves as if the {@code java.sql} module was missing.
     */
    private static final class NoJavaSqlClassLoader extends URLClassLoader {

        /**
         * Creates the class loader on top of the platform class loader, which does not see the test classpath.
         */
        NoJavaSqlClassLoader() {
            super(new URL[] {SqlHelper.class.getProtectionDomain().getCodeSource().getLocation()},
                ClassLoader.getSystemClassLoader().getParent());
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("java.sql.")) {
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }
}
