/*
Copyright (c) 2007 Health Market Science, Inc.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
*/

package io.github.spannm.jackcess;

import static io.github.spannm.jackcess.test.Basename.COMMON1;
import static io.github.spannm.jackcess.test.Basename.DEL;
import static io.github.spannm.jackcess.test.Basename.DEL_COL;
import static io.github.spannm.jackcess.test.Basename.FIXED_NUMERIC;
import static io.github.spannm.jackcess.test.Basename.FIXED_TEXT;
import static io.github.spannm.jackcess.test.Basename.LINKED;
import static io.github.spannm.jackcess.test.Basename.OLD_DATES;
import static io.github.spannm.jackcess.test.Basename.OVERFLOW;
import static io.github.spannm.jackcess.test.Basename.PROMOTION;
import static io.github.spannm.jackcess.test.Basename.UNSUPPORTED_FIELDS;
import static io.github.spannm.jackcess.test.TestUtil.assertRowCount;
import static io.github.spannm.jackcess.test.TestUtil.assertSameDate;
import static io.github.spannm.jackcess.test.TestUtil.assertTable;
import static io.github.spannm.jackcess.test.TestUtil.checkTestDBTable1RowA;
import static io.github.spannm.jackcess.test.TestUtil.checkTestDBTable1RowABCDEFG;
import static io.github.spannm.jackcess.test.TestUtil.createNonAsciiString;
import static io.github.spannm.jackcess.test.TestUtil.createString;
import static io.github.spannm.jackcess.test.TestUtil.createTestRow;
import static io.github.spannm.jackcess.test.TestUtil.createTestRowMap;
import static io.github.spannm.jackcess.test.TestUtil.createTestTable;
import static io.github.spannm.jackcess.test.TestUtil.openCopy;

import io.github.spannm.jackcess.Database.FileFormat;
import io.github.spannm.jackcess.impl.ColumnImpl;
import io.github.spannm.jackcess.impl.DatabaseImpl;
import io.github.spannm.jackcess.impl.RowIdImpl;
import io.github.spannm.jackcess.impl.RowImpl;
import io.github.spannm.jackcess.impl.TableImpl;
import io.github.spannm.jackcess.test.AbstractBaseTest;
import io.github.spannm.jackcess.test.TestDb;
import io.github.spannm.jackcess.test.source.FileFormatSource;
import io.github.spannm.jackcess.test.source.TestDbReadOnlySource;
import io.github.spannm.jackcess.test.source.TestDbSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.DateFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

@SuppressWarnings({"deprecation", "checkstyle:MethodName", "PMD.LinguisticNaming"})
final class DatabaseTest extends AbstractBaseTest {

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            map.put((String) kv[i], kv[i + 1]);
        }
        return map;
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void invalidTableDefs(FileFormat fileFormat) throws Exception {
        try (Database db = createDbMem(fileFormat)) {
            TableBuilder noColumns = DatabaseBuilder.newTable("test");
            assertThatThrownBy(() -> noColumns.toTable(db)).isInstanceOf(IllegalArgumentException.class);

            TableBuilder dupeColNames = DatabaseBuilder.newTable("test")
                .addColumn(DatabaseBuilder.newColumn("A", DataType.TEXT))
                .addColumn(DatabaseBuilder.newColumn("a", DataType.MEMO));
            assertThatThrownBy(() -> dupeColNames.toTable(db)).isInstanceOf(IllegalArgumentException.class);

            TableBuilder badColLength = DatabaseBuilder.newTable("test")
                .addColumn(DatabaseBuilder.newColumn("A", DataType.TEXT)
                    .withLengthInUnits(352));
            assertThatThrownBy(() -> badColLength.toTable(db)).isInstanceOf(IllegalArgumentException.class);

            TableBuilder longColName = DatabaseBuilder.newTable("test")
                .addColumn(DatabaseBuilder.newColumn("A_" + createString(70), DataType.TEXT));
            assertThatThrownBy(() -> longColName.toTable(db)).isInstanceOf(IllegalArgumentException.class);

            DatabaseBuilder.newTable("test")
                .addColumn(DatabaseBuilder.newColumn("A", DataType.TEXT))
                .toTable(db);

            TableBuilder dupeTable = DatabaseBuilder.newTable("Test")
                .addColumn(DatabaseBuilder.newColumn("A", DataType.TEXT));
            assertThatThrownBy(() -> dupeTable.toTable(db)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(DEL)
    void readDeletedRows(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Table table = db.getTable("Table");
            int rows = 0;
            while (table.getNextRow() != null) {
                rows++;
            }
            assertThat(rows).isEqualTo(2);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(COMMON1)
    void getColumns(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            List<? extends Column> columns = db.getTable("Table1").getColumns();
            assertThat(columns).hasSize(9);
            checkColumn(columns, 0, "A", DataType.TEXT);
            checkColumn(columns, 1, "B", DataType.TEXT);
            checkColumn(columns, 2, "C", DataType.BYTE);
            checkColumn(columns, 3, "D", DataType.INT);
            checkColumn(columns, 4, "E", DataType.LONG);
            checkColumn(columns, 5, "F", DataType.DOUBLE);
            checkColumn(columns, 6, "G", DataType.SHORT_DATE_TIME);
            checkColumn(columns, 7, "H", DataType.MONEY);
            checkColumn(columns, 8, "I", DataType.BOOLEAN);
        }
    }

    private static void checkColumn(List<? extends Column> columns, int columnNumber, String name, DataType dataType) {
        Column column = columns.get(columnNumber);
        assertThat(column.getName()).isEqualTo(name);
        assertThat(column.getType()).isEqualTo(dataType);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(COMMON1)
    void getNextRow(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            db.setDateTimeType(DateTimeType.DATE);

            assertThat(db.getTableNames()).hasSize(4);
            final Table table = db.getTable("Table1");

            Row row1 = table.getNextRow();
            Row row2 = table.getNextRow();

            if (!"abcdefg".equals(row1.get("A"))) {
                Row tmpRow = row1;
                row1 = row2;
                row2 = tmpRow;
            }

            checkTestDBTable1RowABCDEFG(testDb, table, row1);
            checkTestDBTable1RowA(testDb, table, row2);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void create(FileFormat fileFormat) throws Exception {
        try (Database db = createDbMem(fileFormat)) {
            assertThat(db.getTableNames()).isEmpty();
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void deleteCurrentRow(FileFormat fileFormat) throws Exception {
        // make sure correct row is deleted
        try (Database db = createDbMem(fileFormat)) {
            createTestTable(db);
            Map<String, Object> row1 = createTestRowMap("Tim1");
            Map<String, Object> row2 = createTestRowMap("Tim2");
            Map<String, Object> row3 = createTestRowMap("Tim3");
            Table table = db.getTable("Test");
            List<Map<String, Object>> rows = Arrays.asList(row1, row2, row3);
            table.addRowsFromMaps(rows);
            assertRowCount(3, table);

            table.reset();
            table.getNextRow();
            table.getNextRow();
            table.getDefaultCursor().deleteCurrentRow();

            table.reset();

            Map<String, Object> outRow = table.getNextRow();
            assertThat(outRow).containsEntry("A", "Tim1");
            outRow = table.getNextRow();
            assertThat(outRow).containsEntry("A", "Tim3");
            assertRowCount(2, table);
        }

        try (Database db = createDbMem(fileFormat)) { // test multi row delete/add
            createTestTable(db);
            Object[] row = createTestRow();
            Table table = db.getTable("Test");
            for (int i = 0; i < 10; i++) {
                row[3] = i;
                table.addRow(row);
            }
            row[3] = 1974;
            assertRowCount(10, table);
            table.reset();
            table.getNextRow();
            table.getDefaultCursor().deleteCurrentRow();
            assertRowCount(9, table);
            table.reset();
            table.getNextRow();
            table.getDefaultCursor().deleteCurrentRow();
            assertRowCount(8, table);
            table.reset();
            for (int i = 0; i < 8; i++) {
                table.getNextRow();
            }
            table.getDefaultCursor().deleteCurrentRow();
            assertRowCount(7, table);
            table.addRow(row);
            assertRowCount(8, table);
            table.reset();
            for (int i = 0; i < 3; i++) {
                table.getNextRow();
            }
            table.getDefaultCursor().deleteCurrentRow();
            assertRowCount(7, table);
            table.reset();
            assertThat(table.getNextRow()).containsEntry("D", 2);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void deleteRow(FileFormat fileFormat) throws Exception {
        // make sure correct row is deleted
        try (
             Database db = createDbMem(fileFormat)) {
            createTestTable(db);
            Table table = db.getTable("Test");
            for (int i = 0; i < 10; i++) {
                table.addRowFromMap(createTestRowMap("Tim" + i));
            }
            assertRowCount(10, table);

            table.reset();

            List<Row> rows = toList(table);

            Row r1 = rows.remove(7);
            Row r2 = rows.remove(3);
            assertThat(rows).hasSize(8);

            assertThat(table.deleteRow(r2)).isSameAs(r2);
            assertThat(table.deleteRow(r1)).isSameAs(r1);

            assertTable(rows, table);

            table.deleteRow(r2);
            table.deleteRow(r1);

            assertTable(rows, table);
        }
    }

    @Test
    @SuppressWarnings({"EmptyBlock", "try"})
    void missingFile() {
        File bogusFile = new File("fooby-dooby.mdb");
        assertThat(bogusFile).doesNotExist();
        DatabaseBuilder dbb = DatabaseBuilder.newDatabase(bogusFile).withReadOnly(true).withAutoSync(getTestAutoSync());
        assertThatThrownBy(() -> {
            try (Database ignored = dbb.open()) {
                // never reached, open() fails
            }
        }).isInstanceOf(FileNotFoundException.class);
        assertThat(bogusFile).doesNotExist();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(DEL_COL)
    void readWithDeletedCols(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Table table = db.getTable("Table1");

            Map<String, Object> expectedRow0 = mapOf(
                "id", 0, "id2", 2, "data", "foo", "data2", "foo2");

            Map<String, Object> expectedRow1 = mapOf(
                "id", 3, "id2", 5, "data", "bar", "data2", "bar2");

            int rowNum = 0;
            Map<String, Object> row = null;
            while ((row = table.getNextRow()) != null) {
                if (rowNum == 0) {
                    assertThat(row).isEqualTo(expectedRow0);
                } else if (rowNum == 1) {
                    assertThat(row).isEqualTo(expectedRow1);
                } else if (rowNum >= 2) {
                    fail("should only have 2 rows");
                }
                rowNum++;
            }
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(DEL_COL)
    void addColumnAfterDeletedVarLenColumns(TestDb testDb) throws Exception {
        // regression test for GH issue #10: adding a column to a table which
        // previously had variable length columns deleted from it must not corrupt
        // the table definition's variable column count. the corruption is only
        // persisted to (and later observable from) disk, so the db must be closed
        // and reopened to actually exercise the bug
        File dbFile;
        try (Database db = testDb.openCopy()) {
            dbFile = db.getFile();
            Table table = db.getTable("Table1");
            DatabaseBuilder.newColumn("newCol", DataType.BOOLEAN).addToTable(table);
        }

        Map<String, Object> newRow = mapOf(
            "id", 9, "id2", 9, "data", "baz", "data2", "baz2", "newCol", true);

        try (Database db = DatabaseBuilder.open(dbFile)) {
            Table table = db.getTable("Table1");
            table.addRow(newRow.get("id"), newRow.get("id2"), newRow.get("data"), newRow.get("data2"), newRow.get("newCol"));
        }

        Map<String, Object> expectedRow0 = mapOf(
            "id", 0, "id2", 2, "data", "foo", "data2", "foo2");
        expectedRow0.put("newCol", false);

        Map<String, Object> expectedRow1 = mapOf(
            "id", 3, "id2", 5, "data", "bar", "data2", "bar2");
        expectedRow1.put("newCol", false);

        try (Database db = DatabaseBuilder.open(dbFile)) {
            Table table = db.getTable("Table1");

            int rowNum = 0;
            Map<String, Object> row = null;
            while ((row = table.getNextRow()) != null) {
                if (rowNum == 0) {
                    assertThat(row).isEqualTo(expectedRow0);
                } else if (rowNum == 1) {
                    assertThat(row).isEqualTo(expectedRow1);
                } else if (rowNum == 2) {
                    assertThat(row).isEqualTo(newRow);
                } else {
                    fail("should only have 3 rows");
                }
                rowNum++;
            }
            assertThat(rowNum).isEqualTo(3);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void currency(FileFormat fileFormat) throws Exception {
        try (Database db = createDbMem(fileFormat)) {
            Table table = DatabaseBuilder.newTable("test")
                .addColumn(DatabaseBuilder.newColumn("A", DataType.MONEY))
                .toTable(db);

            table.addRow(new BigDecimal("-2341234.03450"));
            table.addRow(37L);
            table.addRow("10000.45");

            table.reset();

            List<Object> foundValues = new ArrayList<>();
            Map<String, Object> row = null;
            while ((row = table.getNextRow()) != null) {
                foundValues.add(row.get("A"));
            }

            assertThat(foundValues).isEqualTo(Arrays.asList(
                new BigDecimal("-2341234.0345"),
                new BigDecimal("37.0000"),
                new BigDecimal("10000.4500")));

            assertThatThrownBy(() -> table.addRow(new BigDecimal("342523234145343543.3453"))).isInstanceOf(IOException.class);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void guid(FileFormat fileFormat) throws Exception {
        Database db = createDbMem(fileFormat);

        Table table = DatabaseBuilder.newTable("test")
            .addColumn(DatabaseBuilder.newColumn("A", DataType.GUID))
            .toTable(db);

        table.addRow("{32A59F01-AA34-3E29-453F-4523453CD2E6}");
        table.addRow("{32a59f01-aa34-3e29-453f-4523453cd2e6}");
        table.addRow("{11111111-1111-1111-1111-111111111111}");
        table.addRow("   {FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF}   ");
        table.addRow(UUID.fromString("32a59f01-1234-3e29-4aaf-4523453cd2e6"));

        table.reset();

        List<Object> foundValues = new ArrayList<>();
        Map<String, Object> row = null;
        while ((row = table.getNextRow()) != null) {
            foundValues.add(row.get("A"));
        }

        assertThat(foundValues).isEqualTo(Arrays.asList(
            "{32A59F01-AA34-3E29-453F-4523453CD2E6}",
            "{32A59F01-AA34-3E29-453F-4523453CD2E6}",
            "{11111111-1111-1111-1111-111111111111}",
            "{FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF}",
            "{32A59F01-1234-3E29-4AAF-4523453CD2E6}"));

        assertThatThrownBy(() -> table.addRow("3245234")).isInstanceOf(IOException.class);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void numeric(FileFormat fileFormat) throws Exception {
        Database db = createDbMem(fileFormat);

        ColumnBuilder col = DatabaseBuilder.newColumn("A", DataType.NUMERIC)
            .withScale(4).withPrecision(8).toColumn();
        assertThat(col.getType().isVariableLength()).isTrue();

        Table table = DatabaseBuilder.newTable("test")
            .addColumn(col)
            .addColumn(DatabaseBuilder.newColumn("B", DataType.NUMERIC)
                .withScale(8).withPrecision(28))
            .toTable(db);

        table.addRow(new BigDecimal("-1234.03450"),
            new BigDecimal("23923434453436.36234219"));
        table.addRow(37L, 37L);
        table.addRow("1000.45", "-3452345321000");

        table.reset();

        List<Object> foundSmallValues = new ArrayList<>();
        List<Object> foundBigValues = new ArrayList<>();
        Map<String, Object> row = null;
        while ((row = table.getNextRow()) != null) {
            foundSmallValues.add(row.get("A"));
            foundBigValues.add(row.get("B"));
        }

        assertThat(foundSmallValues).isEqualTo(Arrays.asList(
            new BigDecimal("-1234.0345"),
            new BigDecimal("37.0000"),
            new BigDecimal("1000.4500")));
        assertThat(foundBigValues).isEqualTo(Arrays.asList(
            new BigDecimal("23923434453436.36234219"),
            new BigDecimal("37.00000000"),
            new BigDecimal("-3452345321000.00000000")));

        assertThatThrownBy(() -> table.addRow(new BigDecimal("3245234.234"),
            new BigDecimal("3245234.234"))).isInstanceOf(IOException.class);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(FIXED_NUMERIC)
    void fixedNumeric(TestDb testDb) throws Exception {

        try (Database db = testDb.openCopy()) {
            Table t = db.getTable("test");

            boolean first = true;
            for (Column col : t.getColumns()) {
                if (first) {
                    assertThat(col.isVariableLength()).isTrue();
                    assertThat(col.getType()).isEqualTo(DataType.MEMO);
                    first = false;
                } else {
                    assertThat(col.isVariableLength()).isFalse();
                    assertThat(col.getType()).isEqualTo(DataType.NUMERIC);
                }
            }

            Map<String, Object> row = t.getNextRow();
            assertThat(row).containsEntry("col1", "some data");
            assertThat(row).containsEntry("col2", BigDecimal.ONE);
            assertThat(row).containsEntry("col3", BigDecimal.ZERO);
            assertThat(row).containsEntry("col4", BigDecimal.ZERO);
            assertThat(row).containsEntry("col5", new BigDecimal("4"));
            assertThat(row).containsEntry("col6", new BigDecimal("-1"));
            assertThat(row).containsEntry("col7", BigDecimal.ONE);

            Object[] tmpRow = {"foo", BigDecimal.ONE, new BigDecimal(3), new BigDecimal("13"), new BigDecimal("-17"), BigDecimal.ZERO, new BigDecimal("8734")};
            t.addRow(tmpRow);
            t.reset();

            t.getNextRow();
            row = t.getNextRow();
            assertThat(row).containsEntry("col1", tmpRow[0]);
            assertThat(row).containsEntry("col2", tmpRow[1]);
            assertThat(row).containsEntry("col3", tmpRow[2]);
            assertThat(row).containsEntry("col4", tmpRow[3]);
            assertThat(row).containsEntry("col5", tmpRow[4]);
            assertThat(row).containsEntry("col6", tmpRow[5]);
            assertThat(row).containsEntry("col7", tmpRow[6]);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(COMMON1)
    void multiPageTableDef(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            List<? extends Column> columns = db.getTable("Table2").getColumns();
            assertThat(columns).hasSize(89);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(OVERFLOW)
    void overflow(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Table table = db.getTable("Table1");

            // 7 rows, 3 and 5 are overflow
            table.getNextRow();
            table.getNextRow();

            Map<String, Object> row = table.getNextRow();
            assertThat(new ArrayList<>(row.values())).isEqualTo(Arrays.asList(null, "row3col3", null, null, null, null, null, "row3col9", null));

            table.getNextRow();

            row = table.getNextRow();
            assertThat(new ArrayList<>(row.values())).isEqualTo(Arrays.asList(null, "row5col2", null, null, null, null, null, null, null));

            table.reset();
            assertRowCount(7, table);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(PROMOTION)
    void usageMapPromotion(TestDb testDb) throws Exception {

        try (Database db = testDb.openMem()) {
            Table t = db.getTable("jobDB1");

            assertThat(((TableImpl) t).getOwnedPagesCursor().getUsageMap().toString())
                .startsWith("InlineHandler");

            String lval = createNonAsciiString(255);

            ((DatabaseImpl) db).getPageChannel().startWrite();
            try {
                for (int i = 0; i < 1000; i++) {
                    t.addRow(i, 13, 57, lval, lval, lval, lval, lval, lval, 47.0d);
                }
            } finally {
                ((DatabaseImpl) db).getPageChannel().finishWrite();
            }

            Set<Integer> ids = t.stream()
                .map(r -> r.getInt("ID"))
                .collect(Collectors.toSet());
            assertThat(ids).hasSize(1000);

            assertThat(((TableImpl) t).getOwnedPagesCursor().getUsageMap().toString())
                .startsWith("ReferenceHandler");
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void largeTableDef(FileFormat fileFormat) throws Exception {
        Database db = createDbMem(fileFormat);

        final int numColumns = 90;

        List<ColumnBuilder> columns = new ArrayList<>();
        List<String> colNames = new ArrayList<>();
        for (int i = 0; i < numColumns; i++) {
            String colName = "MyColumnName" + i;
            colNames.add(colName);
            columns.add(DatabaseBuilder.newColumn(colName, DataType.TEXT).toColumn());
        }

        Table t = DatabaseBuilder.newTable("test")
            .addColumns(columns)
            .toTable(db);

        List<String> row = new ArrayList<>();
        Map<String, Object> expectedRowData = new LinkedHashMap<>();
        for (int i = 0; i < numColumns; i++) {
            String value = i + " some row data";
            row.add(value);
            expectedRowData.put(colNames.get(i), value);
        }

        t.addRow(row.toArray());

        t.reset();
        assertThat(t.getNextRow()).isEqualTo(expectedRowData);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void writeAndReadDate(FileFormat fileFormat) throws Exception {
        try (Database db = createDbMem(fileFormat)) {
            db.setDateTimeType(DateTimeType.DATE);

            Table table = DatabaseBuilder.newTable("test")
                .addColumn(DatabaseBuilder.newColumn("name", DataType.TEXT))
                .addColumn(DatabaseBuilder.newColumn("date", DataType.SHORT_DATE_TIME))
                .toTable(db);

            // since jackcess does not really store millis, shave them off before
            // storing the current date/time
            long curTimeNoMillis = System.currentTimeMillis() / 1000L;
            curTimeNoMillis *= 1000L;

            DateFormat df = new SimpleDateFormat("yyyyMMdd HH:mm:ss");
            List<Date> dates = new ArrayList<>(Arrays.asList(
                df.parse("19801231 00:00:00"),
                df.parse("19930513 14:43:27"),
                null,
                df.parse("20210102 02:37:00"),
                new Date(curTimeNoMillis)));

            Calendar c = Calendar.getInstance();
            for (int year = 1801; year < 2050; year += 3) {
                for (int month = 0; month <= 12; ++month) {
                    for (int day = 1; day < 29; day += 3) {
                        c.clear();
                        c.set(Calendar.YEAR, year);
                        c.set(Calendar.MONTH, month);
                        c.set(Calendar.DAY_OF_MONTH, day);
                        dates.add(c.getTime());
                    }
                }
            }

            ((DatabaseImpl) db).getPageChannel().startWrite();
            try {
                for (Date d : dates) {
                    table.addRow("row " + d, d);
                }
            } finally {
                ((DatabaseImpl) db).getPageChannel().finishWrite();
            }

            List<Date> foundDates = table.stream()
                .map(r -> r.getDate("date"))
                .collect(Collectors.toList());

            assertThat(foundDates).hasSameSizeAs(dates);
            for (int i = 0; i < dates.size(); i++) {
                Date expected = dates.get(i);
                Date found = foundDates.get(i);
                assertSameDate(expected, found);
            }
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void ancientDatesWrite(FileFormat fileFormat) throws Exception {
        SimpleDateFormat sdf = DatabaseBuilder.createDateFormat("yyyy-MM-dd");

        List<String> dates = Arrays.asList("1582-10-15", "1582-10-14", "1492-01-10", "1392-01-10");

        Database db = createDbMem(fileFormat);
        db.setDateTimeType(DateTimeType.DATE);

        Table table = DatabaseBuilder.newTable("test")
            .addColumn(DatabaseBuilder.newColumn("name", DataType.TEXT))
            .addColumn(DatabaseBuilder.newColumn("date", DataType.SHORT_DATE_TIME))
            .toTable(db);

        for (String dateStr : dates) {
            Date d = sdf.parse(dateStr);
            table.addRow("row " + dateStr, d);
        }

        List<String> foundDates = table.stream()
            .map(r -> sdf.format(r.getDate("date")))
            .collect(Collectors.toList());

        assertThat(foundDates).isEqualTo(dates);
    }

    /**
     * Test ancient date handling against test database {@code oldDates*.accdb}.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(OLD_DATES)
    void ancientDatesRead(TestDb testDb) throws Exception {
        TimeZone tz = TimeZone.getTimeZone("America/New_York");
        SimpleDateFormat sdf = DatabaseBuilder.createDateFormat("yyyy-MM-dd");
        sdf.getCalendar().setTimeZone(tz);

        List<String> dates = Arrays.asList("1582-10-15", "1582-10-14", "1492-01-10", "1392-01-10");

        try (Database db = testDb.openCopy()) {
            db.setTimeZone(tz); // explicitly set database time zone
            db.setDateTimeType(DateTimeType.DATE);

            Table t = db.getTable("Table1");

            List<String> foundDates = new ArrayList<>();
            for (Row row : t) {
                foundDates.add(sdf.format(row.getDate("DateField")));
            }

            assertThat(foundDates).isEqualTo(dates);
        }

    }

    @ParameterizedTest(name = "[{index}] {0}")
    @FileFormatSource
    void systemTable(FileFormat fileFormat) throws Exception {
        Database db = createDbMem(fileFormat);

        Set<String> sysTables = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        sysTables.addAll(Arrays.asList("MSysObjects", "MSysQueries", "MSysACES", "MSysRelationships"));

        if (fileFormat == FileFormat.GENERIC_JET4) {
            assertThat(db.getSystemTable("MSysAccessObjects")).as("file format: " + fileFormat).isNull();
        } else if (fileFormat.ordinal() < FileFormat.V2003.ordinal()) {
            assertThat(db.getSystemTable("MSysAccessObjects")).as("file format: " + fileFormat).isNotNull();
            sysTables.add("MSysAccessObjects");
        } else {
            // v2003+ template files have no "MSysAccessObjects" table
            assertThat(db.getSystemTable("MSysAccessObjects")).as("file format: " + fileFormat).isNull();
            sysTables.addAll(Arrays.asList("MSysNavPaneGroupCategories", "MSysNavPaneGroups", "MSysNavPaneGroupToObjects", "MSysNavPaneObjectIDs", "MSysAccessStorage"));
            if (fileFormat.ordinal() >= FileFormat.V2007.ordinal()) {
                sysTables.addAll(Arrays.asList("MSysComplexColumns", "MSysComplexType_Attachment", "MSysComplexType_Decimal", "MSysComplexType_GUID", "MSysComplexType_IEEEDouble",
                    "MSysComplexType_IEEESingle", "MSysComplexType_Long", "MSysComplexType_Short", "MSysComplexType_Text", "MSysComplexType_UnsignedByte"));
            }
            if (fileFormat.ordinal() >= FileFormat.V2010.ordinal()) {
                sysTables.add("f_12D7448B56564D8AAE333BCC9B3718E5_Data");
                sysTables.add("MSysResources");
            }
            if (fileFormat.ordinal() >= FileFormat.V2019.ordinal()) {
                sysTables.remove("f_12D7448B56564D8AAE333BCC9B3718E5_Data");
                sysTables.add("f_8FA5340F56044616AE380F64A2FEC135_Data");
                sysTables.add("MSysWSDPCacheComplexColumnMapping");
                sysTables.add("MSysWSDPChangeTokenMapping");
                sysTables.add("MSysWSDPRelationshipMapping");
            }
        }

        assertThat(db.getSystemTableNames()).isEqualTo(sysTables);

        assertThat(db.getSystemTable("MSysObjects")).isNotNull();
        assertThat(db.getSystemTable("MSysQueries")).isNotNull();
        assertThat(db.getSystemTable("MSysACES")).isNotNull();
        assertThat(db.getSystemTable("MSysRelationships")).isNotNull();

        assertThat(db.getSystemTable("MSysBogus")).isNull();

        TableMetaData tmd = db.getTableMetaData("MSysObjects");
        assertThat(tmd.getName()).isEqualTo("MSysObjects");
        assertThat(tmd.isLinked()).isFalse();
        assertThat(tmd.isSystem()).isTrue();
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(FIXED_TEXT)
    void fixedText(TestDb testDb) throws Exception {

        try (Database db = testDb.openCopy()) {
            Table t = db.getTable("users");
            Column c = t.getColumn("c_flag_");
            assertThat(c.getType()).isEqualTo(DataType.TEXT);
            assertThat(c.isVariableLength()).isFalse();
            assertThat(c.getLength()).isEqualTo((short) 2);

            Map<String, Object> row = t.getNextRow();
            assertThat(row).containsEntry("c_flag_", "N");

            t.addRow(3, "testFixedText", "boo", "foo", "bob", 3, 5, 9, "Y",
                new Date());

            t.getNextRow();
            row = t.getNextRow();
            assertThat(row).containsEntry("c_user_login", "testFixedText");
            assertThat(row).containsEntry("c_flag_", "Y");
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(COMMON1)
    void dbSortOrder(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            assertThat(((DatabaseImpl) db).getDefaultSortOrder()).isEqualTo(((DatabaseImpl) db).getFormat().DEFAULT_SORT_ORDER);
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(UNSUPPORTED_FIELDS)
    void unsupportedColumns(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Table t = db.getTable("Test");
            Column varCol = t.getColumn("UnknownVar");
            assertThat(varCol.getType()).isEqualTo(DataType.UNSUPPORTED_VARLEN);
            Column fixCol = t.getColumn("UnknownFix");
            assertThat(fixCol.getType()).isEqualTo(DataType.UNSUPPORTED_FIXEDLEN);

            List<String> varVals = Arrays.asList(
                "RawData[(10) FF FE 73 6F  6D 65 64 61  74 61]",
                "RawData[(12) FF FE 6F 74  68 65 72 20  64 61 74 61]",
                null);
            List<String> fixVals = Arrays.asList("RawData[(4) 37 00 00 00]",
                "RawData[(4) F3 FF FF FF]",
                "RawData[(4) 02 00 00 00]");

            int idx = 0;
            for (Map<String, Object> row : t) {
                checkRawValue(varVals.get(idx), varCol.getRowValue(row));
                checkRawValue(fixVals.get(idx), fixCol.getRowValue(row));
                idx++;
            }
        }
    }

    static List<Table> getTables(Iterable<Table> tableIter) {
        List<Table> tableList = new ArrayList<>();
        for (Table t : tableIter) {
            tableList.add(t);
        }
        return tableList;
    }

    @Test
    void timeZone() throws Exception {
        TimeZone tz = TimeZone.getTimeZone("America/New_York");
        doTestTimeZone(tz);

        tz = TimeZone.getTimeZone("Australia/Sydney");
        doTestTimeZone(tz);
    }

    private static void doTestTimeZone(final TimeZone tz) throws IOException, ParseException {
        ColumnImpl col = new ColumnImpl(null, null, DataType.SHORT_DATE_TIME, 0, 0, 0) {
            @Override
            public TimeZone getTimeZone() {
                return tz;
            }

            @Override
            public ZoneId getZoneId() {
                return null;
            }

            @Override
            public ColumnImpl.DateTimeFactory getDateTimeFactory() {
                return getDateTimeFactory(DateTimeType.DATE);
            }
        };

        SimpleDateFormat df = new SimpleDateFormat("yyyy.MM.dd");
        df.setTimeZone(tz);

        long startDate = df.parse("2012.01.01").getTime();
        long endDate = df.parse("2013.01.01").getTime();

        Calendar curCal = Calendar.getInstance(tz);
        curCal.setTimeInMillis(startDate);

        SimpleDateFormat sdf = new SimpleDateFormat("yyyy.MM.dd HH:mm:ss");
        sdf.setTimeZone(tz);

        while (curCal.getTimeInMillis() < endDate) {
            Date curDate = curCal.getTime();
            Date newDate = new Date(col.fromDateDouble(col.toDateDouble(curDate)));
            if (curDate.getTime() != newDate.getTime()) {
                assertThat(sdf.format(newDate)).isEqualTo(sdf.format(curDate));
            }
            curCal.add(Calendar.MINUTE, 30);
        }
    }

    @Test
    void toStringReturnsExpectedRepresentation() {
        RowImpl row = new RowImpl(new RowIdImpl(1, 1));
        row.put("id", 37);
        row.put("data", null);
        assertThat(row).hasToString("Row[1:1][{id=37,data=<null>}]");
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(COMMON1)
    void iterateTableNames1(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Set<String> names = new HashSet<>();
            int sysCount = 0;
            for (TableMetaData tmd : db.newTableMetaDataIterable()) {
                if (tmd.isSystem()) {
                    sysCount++;
                    continue;
                }
                assertThat(tmd.isLinked()).isFalse();
                assertThat(tmd.getLinkedTableName()).isNull();
                assertThat(tmd.getLinkedDbName()).isNull();
                names.add(tmd.getName());
            }

            assertThat(sysCount).isGreaterThan(4);
            assertThat(names).isEqualTo(new HashSet<>(Arrays.asList("Table1", "Table2", "Table3", "Table4")));
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(LINKED)
    void iterateTableNames2(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Set<String> names = new HashSet<>();
            for (TableMetaData tmd : db.newTableMetaDataIterable()) {
                if (tmd.isSystem()) {
                    continue;
                }
                if ("Table1".equals(tmd.getName())) {
                    assertThat(tmd.isLinked()).isFalse();
                    assertThat(tmd.getLinkedTableName()).isNull();
                    assertThat(tmd.getLinkedDbName()).isNull();
                } else {
                    assertThat(tmd.isLinked()).isTrue();
                    assertThat(tmd.getLinkedTableName()).isEqualTo("Table1");
                    assertThat(tmd.getLinkedDbName()).isEqualTo("Z:\\jackcess_test\\linkeeTest.accdb");
                }
                names.add(tmd.getName());
            }

            assertThat(names).isEqualTo(new HashSet<>(Arrays.asList("Table1", "Table2")));
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbReadOnlySource(COMMON1)
    void tableDates(TestDb testDb) throws Exception {
        try (Database db = testDb.open()) {
            Table table = db.getTable("Table1");
            String expectedCreateDate = null;
            String expectedUpdateDate = null;
            if (testDb.getExpectedFileFormat() == FileFormat.V1997) {
                expectedCreateDate = "2010-03-05T14:48:26.420";
                expectedUpdateDate = "2010-03-05T14:48:26.607";
            } else {
                expectedCreateDate = "2004-05-28T17:51:48.701";
                expectedUpdateDate = "2006-07-24T09:56:19.701";
            }
            assertThat(table.getCreatedDate()).hasToString(expectedCreateDate);
            assertThat(table.getUpdatedDate()).hasToString(expectedUpdateDate);
        }
    }

    /**
     * Fixture created with real MS Access, whose "New database sort order" was set to Icelandic (LCID 1039) before
     * creating the file. Icelandic has no dedicated {@code ColumnDescriptor} (unlike e.g. Russian/Turkish/Ukrainian),
     * so any text index in this database is unsupported by Jackcess and exercises the
     * {@link Database#WRITE_BROKEN_INDEX_PROPERTY} fallback tested below.
     */
    private static final File UNSUPPORTED_SORT_ORDER_DB = new File(DIR_TEST_DATA, "other/unsupportedSortOrder.accdb");

    @Test
    void addTableUnsupportedSortOrderCatalogByDefaultThrows() throws Exception {
        try (Database db = openCopy(FileFormat.V2007, UNSUPPORTED_SORT_ORDER_DB)) {
            TableBuilder tableBuilder = DatabaseBuilder.newTable("test2").addColumn(DatabaseBuilder.newColumn("A", DataType.TEXT));
            UnsupportedOperationException ex = catchThrowableOfType(
                UnsupportedOperationException.class, () -> tableBuilder.toTable(db));
            assertThat(ex.getMessage()).contains("unsupported collating sort order");
        }
    }

    @Test
    void addTableWriteBrokenIndexAllowsUnsupportedSortOrder() throws Exception {
        System.setProperty(Database.WRITE_BROKEN_INDEX_PROPERTY, "true");
        try (Database db = openCopy(FileFormat.V2007, UNSUPPORTED_SORT_ORDER_DB)) {
            DatabaseBuilder.newTable("test2").addColumn(DatabaseBuilder.newColumn("A", DataType.TEXT)).toTable(db);

            Table existing = db.getTable("t_icelandic");
            assertThat(existing).isNotNull();
            Table added = db.getTable("test2");
            assertThat(added).isNotNull();
        } finally {
            System.clearProperty(Database.WRITE_BROKEN_INDEX_PROPERTY);
        }
    }

    /**
     * Created by Access with the Turkish sort order (LCID 1055), where the letters I, \u0130, i and \u0131 have other
     * index codes than in the General sort order.
     */
    private static final File TURKISH_SORT_ORDER_DB = new File(DIR_TEST_DATA, "other/turkishSortOrder.accdb");

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"Invoices", "\u0130ller", "items", "\u0131lgaz", "Orders", "ORDERS"})
    void getTable_turkishSortOrder_findsTable(String tableName) throws Exception {
        try (Database db = openCopy(FileFormat.V2007, TURKISH_SORT_ORDER_DB)) {
            Table t = db.getTable(tableName);
            assertThat(t).isNotNull();
            assertThat(t.getName()).isEqualToIgnoringCase(tableName);
            assertThat(db.getTableMetaData(tableName)).isNotNull();
            verifyFinderType(db, "FallbackTableFinder");
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {"Izmir", "\u0130zmir", "Hatay", "Jena"})
    void findFirstRowByEntry_turkishSortOrder_findsRow(String city) throws Exception {
        try (Database db = openCopy(FileFormat.V2007, TURKISH_SORT_ORDER_DB)) {
            IndexCursor cursor = CursorBuilder.createCursor(db.getTable("Invoices").getIndex("byCity"));
            assertThat(cursor.findFirstRowByEntry(city)).isTrue();
        }
    }

    @Test
    void addTable_turkishSortOrder_findsNewAndExistingTable() throws Exception {
        try (Database db = openCopy(FileFormat.V2007, TURKISH_SORT_ORDER_DB)) {
            DatabaseBuilder.newTable("Images").addColumn(DatabaseBuilder.newColumn("Title", DataType.TEXT)).toTable(db).addRow("I");
            db.flush();
            try (Database reopened = DatabaseBuilder.open(db.getFile())) {
                assertThat(reopened.getTableNames()).contains("Images", "Invoices");
                assertThat(reopened.getTable("Images").getRowCount()).isEqualTo(1);
                assertThat(reopened.getTable("Invoices").getRowCount()).isEqualTo(6);
            }
        }
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @TestDbSource(COMMON1)
    void brokenIndex(TestDb testDb) throws Exception {
        try (Database db = new DatabaseBuilder()
            .withFile(testDb.getFile())
            .withReadOnly(true).withIgnoreBrokenSystemCatalogIndex(true).open()) {
            Table test = db.getTable("Table1");
            assertThat(test).isNotNull();
            verifyFinderType(db, "FallbackTableFinder");
        }
        try (Database db = testDb.openMem()) {
            Table test = db.getTable("Table1");
            assertThat(test).isNotNull();
            verifyFinderType(db, "DefaultTableFinder");
        }
    }

    private static void verifyFinderType(Database db, String clazzName) throws Exception {
        java.lang.reflect.Field f = db.getClass().getDeclaredField("mtableFinder");
        f.setAccessible(true);
        Object finder = f.get(db);
        assertThat(finder).isNotNull();
        assertThat(finder.getClass().getSimpleName()).isEqualTo(clazzName);
    }

    private static void checkRawValue(String expected, Object val) {
        if (expected != null) {
            assertThat(ColumnImpl.isRawData(val)).isTrue();
            assertThat(val).hasToString(expected);
        } else {
            assertThat(val).isNull();
        }
    }
}
