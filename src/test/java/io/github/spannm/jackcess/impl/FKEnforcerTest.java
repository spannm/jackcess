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
package io.github.spannm.jackcess.impl;

import static io.github.spannm.jackcess.test.Basename.INDEX;
import static io.github.spannm.jackcess.test.TestUtil.assertTable;
import static io.github.spannm.jackcess.test.TestUtil.createExpectedRow;
import static io.github.spannm.jackcess.test.TestUtil.createExpectedTable;

import io.github.spannm.jackcess.Column;
import io.github.spannm.jackcess.ColumnBuilder;
import io.github.spannm.jackcess.ConstraintViolationException;
import io.github.spannm.jackcess.Cursor;
import io.github.spannm.jackcess.CursorBuilder;
import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.Database;
import io.github.spannm.jackcess.Database.FileFormat;
import io.github.spannm.jackcess.IndexBuilder;
import io.github.spannm.jackcess.RelationshipBuilder;
import io.github.spannm.jackcess.Row;
import io.github.spannm.jackcess.Table;
import io.github.spannm.jackcess.TableBuilder;
import io.github.spannm.jackcess.test.AbstractBaseTest;
import io.github.spannm.jackcess.test.TestDb;
import io.github.spannm.jackcess.test.source.TestDbSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@SuppressWarnings({"checkstyle:MethodName", "PMD.LinguisticNaming"})
final class FKEnforcerTest extends AbstractBaseTest {

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(INDEX)
    void noEnforceForeignKeys(TestDb testDb) throws Exception {
        try (Database db = testDb.openCopy()) {
            db.setEnforceForeignKeys(false);
            Table t1 = db.getTable("Table1");
            Table t2 = db.getTable("Table2");
            Table t3 = db.getTable("Table3");

            t1.addRow(20, 0, 20, "some data", 20);
            assertThat(t1.getRowCount()).isGreaterThan(0);

            Cursor c = CursorBuilder.createCursor(t2);
            c.moveToNextRow();
            c.updateCurrentRow(30, "foo30");
            assertThat(c.getCurrentRow()).containsValues(30, "foo30");

            c = CursorBuilder.createCursor(t3);
            c.moveToNextRow();
            int rowCountBeforeDelete = t3.getRowCount();
            c.deleteCurrentRow();
            assertThat(t3.getRowCount()).isEqualTo(rowCountBeforeDelete - 1);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(INDEX)
    void enforceForeignKeys(TestDb testDb) throws Exception {
        try (Database db = testDb.openCopy()) {
            db.setEvaluateExpressions(false);
            Table t1 = db.getTable("Table1");
            Table t2 = db.getTable("Table2");
            Table t3 = db.getTable("Table3");

            Map<ThrowingCallable, String> tests = new LinkedHashMap<>();
            tests.put(() -> t1.addRow(20, 0, 20, "some data", 20), "Table1[otherfk2]");
            tests.put(() -> {
                Cursor c = CursorBuilder.createCursor(t2);
                c.moveToNextRow();
                c.updateCurrentRow(30, "foo30");
            }, "Table2[id]");
            tests.put(() -> {
                Cursor c = CursorBuilder.createCursor(t3);
                c.moveToNextRow();
                c.deleteCurrentRow();
            }, "Table3[id]");
            tests.forEach((key, value) -> {
                IOException ex = catchThrowableOfType(IOException.class, key);
                assertThat(ex.getMessage()).contains(value);

            });

            t1.addRow(21, null, null, "null fks", null);

            Cursor c = CursorBuilder.createCursor(t3);
            Column col = t3.getColumn("id");
            for (Row row : c) {
                int id = row.getInt("id");
                id += 20;
                c.setCurrentRowValue(col, id);
            }

            List<? extends Map<String, Object>> expectedRows =
                createExpectedTable(
                    createT1Row(0, 0, 30, "baz0", 0),
                    createT1Row(1, 1, 31, "baz11", 0),
                    createT1Row(2, 1, 31, "baz11-2", 0),
                    createT1Row(3, 2, 33, "baz13", 0),
                    createT1Row(21, null, null, "null fks", null));

            assertTable(expectedRows, t1);

            c = CursorBuilder.createCursor(t2);
            for (Iterator<?> iter = c.iterator(); iter.hasNext();) {
                iter.next();
                iter.remove();
            }

            assertThat(t1.getRowCount()).isEqualTo(1);
        }
    }

    /**
     * A rejected update must not leave changed foreign keys behind, whichever index of the primary table rejects it.
     */
    @ParameterizedTest(name = "[{index}] id={0}, code={1}")
    @CsvSource({
        "5, 10, uniqueness constraint",
        "6, 50, uniqueness constraint",
        ", 10, Null value found"
    })
    void updateRow_rejectedByPrimaryTableIndex_keepsForeignKeys(Integer id, Integer code, String message) throws Exception {
        try (Database db = createDbMem(FileFormat.V2010)) {
            createCascadingTables(db);
            Table customers = db.getTable("Customers");
            Cursor cursor = CursorBuilder.createCursor(customers);
            assertThat(cursor.findFirstRow(Collections.singletonMap("ID", 1))).isTrue();

            assertThatThrownBy(() -> cursor.updateCurrentRow(id, code))
                .isInstanceOf(ConstraintViolationException.class)
                .hasMessageContaining(message);

            assertTable(createExpectedTable(createExpectedRow("ID", 1, "Code", 10), createExpectedRow("ID", 5, "Code", 50)), customers);
            assertTable(createExpectedTable(createExpectedRow("Buyer", 1), createExpectedRow("Buyer", 5)), db.getTable("Orders"));
        }
    }

    /**
     * The unchanged code is still in the unique index for the updated row itself, which must not count as a duplicate.
     */
    @Test
    void updateRow_otherUniqueValueUnchanged_cascades() throws Exception {
        try (Database db = createDbMem(FileFormat.V2010)) {
            createCascadingTables(db);
            Table customers = db.getTable("Customers");
            Cursor cursor = CursorBuilder.createCursor(customers);
            assertThat(cursor.findFirstRow(Collections.singletonMap("ID", 1))).isTrue();

            cursor.updateCurrentRow(6, 10);

            assertTable(createExpectedTable(createExpectedRow("ID", 6, "Code", 10), createExpectedRow("ID", 5, "Code", 50)), customers);
            assertTable(createExpectedTable(createExpectedRow("Buyer", 6), createExpectedRow("Buyer", 5)), db.getTable("Orders"));
        }
    }

    /**
     * Creates customers 1 and 5 with one order each, related with cascading updates.
     */
    private static void createCascadingTables(Database db) throws IOException {
        Table customers = new TableBuilder("Customers")
            .addColumn(new ColumnBuilder("ID", DataType.LONG))
            .addColumn(new ColumnBuilder("Code", DataType.LONG))
            .withPrimaryKey("ID")
            .addIndex(new IndexBuilder("byCode").withColumns("Code").withUnique())
            .toTable(db);
        Table orders = new TableBuilder("Orders").addColumn(new ColumnBuilder("Buyer", DataType.LONG)).toTable(db);
        new RelationshipBuilder(customers, orders).addColumns("ID", "Buyer").withReferentialIntegrity().withCascadeUpdates().toRelationship(db);
        customers.addRow(1, 10);
        customers.addRow(5, 50);
        orders.addRow(1);
        orders.addRow(5);
    }

    private static Row createT1Row(int id1, Integer fk1, Integer fk2, String data, Integer fk3) {
        return createExpectedRow("id", id1, "otherfk1", fk1, "otherfk2", fk2,
            "data", data, "otherfk3", fk3);
    }
}
