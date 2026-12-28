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

import io.github.spannm.jackcess.ColumnBuilder;
import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.Database;
import io.github.spannm.jackcess.DatabaseBuilder;
import io.github.spannm.jackcess.PropertyMap;
import io.github.spannm.jackcess.TableBuilder;
import io.github.spannm.jackcess.test.AbstractBaseTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;

/**
 * Tests that expressions can be evaluated without the {@code javax.script} package, which does not exist on Android.
 */
@SuppressWarnings({"checkstyle:MethodName", "PMD.LinguisticNaming"})
final class DBEvalContextTest extends AbstractBaseTest {

    @Test
    void evaluateDefaultValue_withoutJavaxScript_returnsFormattedValue(@TempDir File tempDir) throws Exception {
        try (URLClassLoader loader = new NoScriptClassLoader()) {
            assertThatThrownBy(() -> loader.loadClass("javax.script.Bindings"))
                .isInstanceOf(ClassNotFoundException.class);

            Class<?> scenario = loader.loadClass(DefaultValueScenario.class.getName());
            Object value = scenario.getMethod("run", File.class).invoke(null, new File(tempDir, "test.accdb"));

            assertThat(scenario.getClassLoader()).isSameAs(loader);
            assertThat(value).isEqualTo("5.00");
        }
    }

    /**
     * Database access which is run by the {@link NoScriptClassLoader}.
     */
    public static final class DefaultValueScenario {

        private DefaultValueScenario() {
        }

        /**
         * Writes a row to a table with a default value and reads the row from the reopened database. The custom format
         * makes the expression use the bindings.
         *
         * @param file database file to create
         * @return the evaluated default value
         * @throws IOException if the database cannot be written or read
         */
        public static Object run(File file) throws IOException {
            try (Database db = DatabaseBuilder.create(Database.FileFormat.V2010, file)) {
                new TableBuilder("test")
                    .addColumn(new ColumnBuilder("id", DataType.LONG))
                    .addColumn(new ColumnBuilder("data", DataType.TEXT)
                        .withProperty(PropertyMap.DEFAULT_VALUE_PROP, "=Format(5, \"0.00\")"))
                    .toTable(db)
                    .addRow(1, null);
            }
            try (Database db = DatabaseBuilder.open(file)) {
                return db.getTable("test").iterator().next().get("data");
            }
        }
    }

    /**
     * Class loader which loads the Jackcess and test classes itself and hides {@code javax.script}.
     */
    private static final class NoScriptClassLoader extends URLClassLoader {

        /**
         * Creates the class loader. Its parent does not see the test classpath.
         */
        NoScriptClassLoader() {
            super(new URL[] {getLocation(DBEvalContext.class), getLocation(DBEvalContextTest.class)},
                ClassLoader.getSystemClassLoader().getParent());
        }

        /**
         * Returns the classpath entry which contains the given class.
         *
         * @param clazz class to locate
         * @return location of the classpath entry
         */
        private static URL getLocation(Class<?> clazz) {
            return clazz.getProtectionDomain().getCodeSource().getLocation();
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith("javax.script.")) {
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }
}
