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

import io.github.spannm.jackcess.ColumnBuilder;
import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.Database;
import io.github.spannm.jackcess.Database.FileFormat;
import io.github.spannm.jackcess.Table;
import io.github.spannm.jackcess.TableBuilder;
import io.github.spannm.jackcess.test.AbstractBaseTest;
import io.github.spannm.jackcess.test.TestUtil;
import io.github.spannm.jackcess.test.source.FileFormatSource;
import org.junit.jupiter.params.ParameterizedTest;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Path;

final class CustomLinkResolverTest extends AbstractBaseTest {

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void customLinkResolver(FileFormat fileFormat) throws Exception {
        try (Database db = createDbMem(fileFormat)) {
            db.setLinkResolver(new TestLinkResolver());

            db.createLinkedTable("Table1", "testFile1.txt", "Table1");
            db.createLinkedTable("Table2", "testFile2.txt", "OtherTable2");
            db.createLinkedTable("Table3", "missingFile3.txt", "MissingTable3");
            db.createLinkedTable("Table4", "testFile2.txt", "MissingTable4");

            Table t1 = db.getTable("Table1");
            assertThat(t1).isNotNull();
            assertThat(t1.getDatabase()).isNotSameAs(db);

            TestUtil.assertTable(TestUtil.createExpectedTable(
                TestUtil.createExpectedRow("id", 0, "data1", "row0"),
                TestUtil.createExpectedRow("id", 1, "data1", "row1"),
                TestUtil.createExpectedRow("id", 2, "data1", "row2")),
                t1);

            Table t2 = db.getTable("Table2");
            assertThat(t2).isNotNull();
            assertThat(t2.getDatabase()).isNotSameAs(db);

            TestUtil.assertTable(TestUtil.createExpectedTable(
                TestUtil.createExpectedRow("id", 3, "data2", "row3"),
                TestUtil.createExpectedRow("id", 4, "data2", "row4"),
                TestUtil.createExpectedRow("id", 5, "data2", "row5")),
                t2);

            assertThat(db.getTable("Table4")).isNull();

            assertThatThrownBy(() -> db.getTable("Table3"))
                .isInstanceOf(AccessDeniedException.class);
        }
    }

    private static final class TestLinkResolver extends CustomLinkResolver {
        private TestLinkResolver() {
            super(DEFAULT_FORMAT, true, DEFAULT_TEMP_DIR);
        }

        @Override
        protected Object loadCustomFile(
                Database linkerDb, String linkeeFileName) {
            return "testFile1.txt".equals(linkeeFileName)
                || "testFile2.txt".equals(linkeeFileName) ? linkeeFileName : null;
        }

        @Override
        protected boolean loadCustomTable(
                Database tempDb, Object customFile, String tableName)
                throws IOException {
            if ("Table1".equals(tableName)) {

                assertThat(customFile).isEqualTo("testFile1.txt");
                Table t = new TableBuilder(tableName)
                    .addColumn(new ColumnBuilder("id", DataType.LONG))
                    .addColumn(new ColumnBuilder("data1", DataType.TEXT))
                    .toTable(tempDb);

                for (int i = 0; i < 3; i++) {
                    t.addRow(i, "row" + i);
                }

                return true;

            } else if ("OtherTable2".equals(tableName)) {

                assertThat(customFile).isEqualTo("testFile2.txt");
                Table t = new TableBuilder(tableName)
                    .addColumn(new ColumnBuilder("id", DataType.LONG))
                    .addColumn(new ColumnBuilder("data2", DataType.TEXT))
                    .toTable(tempDb);

                for (int i = 3; i < 6; i++) {
                    t.addRow(i, "row" + i);
                }

                return true;

            } else if ("Table4".equals(tableName)) {

                assertThat(customFile).isEqualTo("testFile2.txt");
                return false;
            }

            return false;
        }

        @Override
        protected Database createTempDb(Object customFile, FileFormat format,
                boolean inMemory, Path tempDir, boolean readOnly) throws IOException {
            inMemory = "testFile1.txt".equals(customFile);
            return super.createTempDb(customFile, format, inMemory, tempDir, readOnly);
        }
    }
}
