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
package io.github.spannm.jackcess.test;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.spannm.jackcess.Column;
import io.github.spannm.jackcess.ColumnBuilder;
import io.github.spannm.jackcess.Cursor;
import io.github.spannm.jackcess.CursorBuilder;
import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.Database;
import io.github.spannm.jackcess.Database.FileFormat;
import io.github.spannm.jackcess.DatabaseBuilder;
import io.github.spannm.jackcess.Index;
import io.github.spannm.jackcess.Row;
import io.github.spannm.jackcess.Table;
import io.github.spannm.jackcess.TableBuilder;
import io.github.spannm.jackcess.complex.ComplexValueForeignKey;
import io.github.spannm.jackcess.impl.ByteUtil;
import io.github.spannm.jackcess.impl.DatabaseImpl;
import io.github.spannm.jackcess.impl.IndexData;
import io.github.spannm.jackcess.impl.IndexImpl;
import io.github.spannm.jackcess.impl.RowIdImpl;
import io.github.spannm.jackcess.impl.RowImpl;
import io.github.spannm.jackcess.util.MemFileChannel;
import io.github.spannm.jackcess.util.StringUtil;
import org.assertj.core.api.Assertions;

import java.io.File;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Utility code for the test cases.
 */
@SuppressWarnings("deprecation")
public final class TestUtil {

    private static final File TEST_TEMP_DIR = createTempDir("test-jackcess-" + getCurrentUser());

    private TestUtil() {
    }

    private static Logger getLogger() {
        return Logger.getLogger(TestUtil.class.getName());
    }

    public static Database openDb(FileFormat fileFormat, File file) throws IOException {
        return openDb(fileFormat, file, false, null, true);
    }

    public static Database openDb(FileFormat fileFormat, File file, boolean inMem) throws IOException {
        return openDb(fileFormat, file, inMem, null, true);
    }

    public static Database openDb(FileFormat fileFormat, File file, boolean inMem, Charset charset) throws IOException {
        return openDb(fileFormat, file, inMem, charset, true);
    }

    static Database openDb(FileFormat fileFormat, File file, boolean inMem, Charset charset, boolean readOnly) throws IOException {
        FileChannel channel = inMem ? MemFileChannel.newChannel(file, MemFileChannel.RW_CHANNEL_MODE) : null;
        Database db = new DatabaseBuilder()
            .withFile(file)
            .withReadOnly(readOnly)
            .withAutoSync(AbstractBaseTest.getTestAutoSync())
            .withChannel(channel)
            .withCharset(charset)
            .open();
        if (fileFormat != null) {
            assertThat(((DatabaseImpl) db).getFormat()).as("Wrong JetFormat").isEqualTo(DatabaseImpl.getFileFormatDetails(fileFormat).getFormat());
            assertThat(db.getFileFormat()).as("Wrong file format").isEqualTo(fileFormat);
        }
        return db;
    }

    public static Database openCopy(FileFormat fileFormat, File file) throws IOException {
        return openCopy(fileFormat, file, false);
    }

    public static Database openCopy(FileFormat fileFormat, File file, boolean keep) throws IOException {
        // split file name into prefix and suffix
        int fnLastDot = file.getName().lastIndexOf('.');
        File tempFile = createTempFile(file.getName().substring(0, fnLastDot), file.getName().substring(fnLastDot), keep);

        Files.copy(file.toPath(), tempFile.toPath(), StandardCopyOption.REPLACE_EXISTING);

        return openDb(fileFormat, tempFile, false, null, false);
    }

    static Object[] createTestRow(String col1Val) {
        return new Object[] {col1Val, "R", "McCune", 1234, (byte) 0xad, 555.66d, 777.88f, (short) 999, new Date()};
    }

    public static Object[] createTestRow() {
        return createTestRow("Tim");
    }

    public static Map<String, Object> createTestRowMap(String col1Val) {
        return createExpectedRow("A", col1Val, "B", "R", "C", "McCune",
            "D", 1234, "E", (byte) 0xad, "F", 555.66d,
            "G", 777.88f, "H", (short) 999, "I", new Date());
    }

    public static void createTestTable(Database db) throws IOException {
        new TableBuilder("test")
            .addColumn(new ColumnBuilder("A", DataType.TEXT))
            .addColumn(new ColumnBuilder("B", DataType.TEXT))
            .addColumn(new ColumnBuilder("C", DataType.TEXT))
            .addColumn(new ColumnBuilder("D", DataType.LONG))
            .addColumn(new ColumnBuilder("E", DataType.BYTE))
            .addColumn(new ColumnBuilder("F", DataType.DOUBLE))
            .addColumn(new ColumnBuilder("G", DataType.FLOAT))
            .addColumn(new ColumnBuilder("H", DataType.INT))
            .addColumn(new ColumnBuilder("I", DataType.SHORT_DATE_TIME))
            .toTable(db);
    }

    public static String createString(int len) {
        return createString(len, 'a');
    }

    private static String createString(int len, char firstChar) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append((char) (firstChar + i % 26));
        }
        return sb.toString();
    }

    public static String createNonAsciiString(int len) {
        return createString(len, '\u0CC0');
    }

    public static void assertRowCount(int expectedRowCount, Table table) throws IOException {
        assertThat(countRows(table)).isEqualTo(expectedRowCount);
        assertThat(table.getRowCount()).isEqualTo(expectedRowCount);
    }

    public static int countRows(Table table) throws IOException {
        Cursor cursor = CursorBuilder.createCursor(table);
        return (int) StreamSupport.stream(cursor.spliterator(), false).count();
    }

    public static void assertTable(List<? extends Map<String, Object>> expectedTable, Table table) throws IOException {
        assertCursor(expectedTable, CursorBuilder.createCursor(table));
    }

    public static void assertCursor(List<? extends Map<String, Object>> expectedTable, Cursor cursor) {
        List<Map<String, Object>> foundTable = new ArrayList<>();
        for (Map<String, Object> row : cursor) {
            foundTable.add(row);
        }
        assertThat(foundTable).hasSameSizeAs(expectedTable);
        for (int i = 0; i < expectedTable.size(); i++) {
            assertThat(foundTable.get(i)).isEqualTo(expectedTable.get(i));
        }
    }

    public static RowImpl createExpectedRow(Object... rowElements) {
        RowImpl row = new RowImpl((RowIdImpl) null);
        for (int i = 0; i < rowElements.length; i += 2) {
            row.put((String) rowElements[i], rowElements[i + 1]);
        }
        return row;
    }

    public static List<Row> createExpectedTable(Row... rows) {
        return Arrays.stream(rows).collect(Collectors.toCollection(ArrayList::new));
    }

    public static void dumpDatabase(Database mdb) throws IOException {
        dumpDatabase(mdb, false);
    }

    public static void dumpDatabase(Database mdb, boolean systemTables) throws IOException {
        dumpDatabase(mdb, systemTables, new PrintWriter(new OutputStreamWriter(System.out, Charset.defaultCharset()), true));
    }

    static void dumpDatabase(Database mdb, boolean systemTables, PrintWriter writer) throws IOException {
        writer.println("DATABASE:");
        for (Table table : mdb) {
            dumpTable(table, writer);
        }
        if (systemTables) {
            for (String sysTableName : mdb.getSystemTableNames()) {
                dumpTable(mdb.getSystemTable(sysTableName), writer);
            }
        }
    }

    public static void dumpTable(Table table) throws IOException {
        dumpTable(table, new PrintWriter(new OutputStreamWriter(System.out, Charset.defaultCharset()), true));
    }

    static void dumpTable(Table table, PrintWriter writer) throws IOException {
        // make sure all indexes are read
        for (Index index : table.getIndexes()) {
            ((IndexImpl) index).initialize();
        }

        writer.println("TABLE: " + table.getName());
        List<String> colNames = new ArrayList<>();
        for (Column col : table.getColumns()) {
            colNames.add(col.getName());
        }
        writer.println("COLUMNS: " + colNames);
        for (Map<String, Object> row : CursorBuilder.createCursor(table)) {
            writer.println(massageRow(row));
        }
    }

    public static void dumpProperties(Table table) throws IOException {
        getLogger().log(Level.FINE, "TABLE_PROPS: {0}: {1}", new Object[] {table.getName(), table.getProperties()});
        for (Column c : table.getColumns()) {
            getLogger().log(Level.FINE, "COL_PROPS: {0}: {1}", new Object[] {c.getName(), c.getProperties()});
        }
    }

    private static Map<String, Object> massageRow(Map<String, Object> row) throws IOException {
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            Object v = entry.getValue();
            if (v instanceof byte[]) {
                // make byte[] printable
                byte[] bv = (byte[]) v;
                entry.setValue(ByteUtil.toHexString(ByteBuffer.wrap(bv), bv.length));
            } else if (v instanceof ComplexValueForeignKey) {
                // deref complex values
                String str = "ComplexValue(" + v + ")" + ((ComplexValueForeignKey) v).getValues();
                entry.setValue(str);
            }
        }

        return row;
    }

    static void dumpIndex(Index index) throws Exception {
        dumpIndex(index, Integer.MAX_VALUE);
    }

    static void dumpIndex(Index index, int limit) throws Exception {
        dumpIndex(index, new PrintWriter(new OutputStreamWriter(System.out, Charset.defaultCharset()), true), limit);
    }

    static void dumpIndex(Index index, PrintWriter writer, int limit) throws IOException {
        writer.println("INDEX: " + index);
        IndexData.EntryCursor ec = ((IndexImpl) index).cursor();
        IndexData.Entry lastE = ec.getLastEntry();
        IndexData.Entry e = null;
        int count = 0;
        while ((e = ec.getNextEntry()) != lastE) {
            writer.println(e);
            if (count++ > limit) {
                break;
            }
        }
    }

    public static void assertSameDate(Date expected, Date found) {
        if (expected == found) {
            return;
        } else if (expected == null || found == null) {
            Assertions.fail("Expected " + expected + ", found " + found);
        }
        long expTime = expected.getTime();
        long foundTime = found.getTime();
        // there are some rounding issues due to dates being stored as doubles,
        // but it results in a 1 millisecond difference, so i'm not going to worry
        // about it
        assertThat(expTime != foundTime && Math.abs(expTime - foundTime) > 1).as("Expected " + expTime + " (" + expected + "), found " + foundTime + " (" + found + ")").isFalse();
    }

    public static void assertSameDate(Date expected, LocalDateTime found) {
        if (expected == null && found == null) {
            return;
        }
        assertThat(expected == null || found == null).as("Expected " + expected + ", found " + found).isFalse();

        LocalDateTime expectedLdt = LocalDateTime.ofInstant(
            Instant.ofEpochMilli(expected.getTime()),
            ZoneId.systemDefault());

        assertThat(found).isEqualTo(expectedLdt);
    }

    public static void checkTestDBTable1RowABCDEFG(TestDb testDB, Table table, Row row) {
        assertThat(row).as("testDB: " + testDB + "; table: " + table).containsEntry("A", "abcdefg");
        assertThat(row).containsEntry("B", "hijklmnop");
        assertThat(row).containsEntry("C", (byte) 2);
        assertThat(row).containsEntry("D", (short) 222);
        assertThat(row).containsEntry("E", 333333333);
        assertThat(row).containsEntry("F", 444.555d);
        Calendar cal = Calendar.getInstance();
        cal.setTime(row.getDate("G"));
        assertThat(cal.get(Calendar.MONTH)).isEqualTo(Calendar.SEPTEMBER);
        assertThat(cal.get(Calendar.DAY_OF_MONTH)).isEqualTo(21);
        assertThat(cal.get(Calendar.YEAR)).isEqualTo(1974);
        assertThat(cal.get(Calendar.HOUR_OF_DAY)).isZero();
        assertThat(cal.get(Calendar.MINUTE)).isZero();
        assertThat(cal.get(Calendar.SECOND)).isZero();
        assertThat(cal.get(Calendar.MILLISECOND)).isZero();
        assertThat(row).containsEntry("I", true);
    }

    public static void checkTestDBTable1RowA(TestDb testDB, Table table, Row row) {
        assertThat(row).as("testDB: " + testDB + "; table: " + table).containsEntry("A", "a");
        assertThat(row).containsEntry("B", "b");
        assertThat(row).containsEntry("C", (byte) 0);
        assertThat(row).containsEntry("D", (short) 0);
        assertThat(row).containsEntry("E", 0);
        assertThat(row).containsEntry("F", 0d);
        Calendar cal = Calendar.getInstance();
        cal.setTime(row.getDate("G"));
        assertThat(cal.get(Calendar.MONTH)).isEqualTo(Calendar.DECEMBER);
        assertThat(cal.get(Calendar.DAY_OF_MONTH)).isEqualTo(12);
        assertThat(cal.get(Calendar.YEAR)).isEqualTo(1981);
        assertThat(cal.get(Calendar.HOUR_OF_DAY)).isZero();
        assertThat(cal.get(Calendar.MINUTE)).isZero();
        assertThat(cal.get(Calendar.SECOND)).isZero();
        assertThat(cal.get(Calendar.MILLISECOND)).isZero();
        assertThat(row).containsEntry("I", false);
    }

    /**
     * Determines the current logged on user.
     *
     * @return logged on user
     */
    static String getCurrentUser() {
        return Stream.of("user.name", "USER", "USERNAME")
            .map(System::getProperty)
            .filter(s -> !StringUtil.isBlank(s))
            .findFirst().orElse(null);
    }

    public static File getTestTempDir() {
        return TEST_TEMP_DIR;
    }

    /**
     * Creates a subdirectory of the system's temp file directory, unless it exists.
     *
     * @param subdirs subdirectory names
     * @return temp directory
     * @throws UncheckedIOException If the subdirectory could not be created
     */
    public static File createTempDir(String... subdirs) {
        File tempDir = new File(System.getProperty("java.io.tmpdir"));
        for (String dir : subdirs) {
            tempDir = new File(tempDir, dir);
        }
        try {
            // unlike mkdirs, this does not fail if another test JVM creates the directory at the same time
            Files.createDirectories(tempDir.toPath());
        } catch (IOException ex) {
            throw new UncheckedIOException(String.format("Could not create directory %s", tempDir), ex);
        }
        return tempDir;
    }

    /**
     * Creates a unique temporary file name using the given prefix and suffix and creates the file.
     *
     * @param prefix file name prefix
     * @param suffix file name suffix
     * @param keep keep temporary file at jvm exit
     * @return temporary file object
     */
    public static File createTempFile(String prefix, String suffix, boolean keep) {
        File tempFile = createTempFileName(prefix, suffix);
        try {
            // another test JVM may have chosen the same name
            while (!tempFile.createNewFile()) {
                tempFile = createTempFileName(prefix, suffix);
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        getLogger().log(Level.FINE, "Created temp file {0}", tempFile);
        if (!keep) {
            tempFile.deleteOnExit();
        }
        return tempFile;
    }

    /**
     * Creates a unique temporary file name using the given prefix and suffix, but does not create the file.
     *
     * @param prefix file name prefix
     * @param suffix file name suffix
     * @return temporary file object
     */
    static File createTempFileName(String prefix, String suffix) {
        String name = Optional.ofNullable(prefix).map(p -> p.replace(File.separatorChar, '_')).orElse("");
        if (!StringUtil.isBlank(name) && !name.endsWith("-")) {
            name += "-";
        }
        String fileSuffix = suffix;
        if (StringUtil.isBlank(fileSuffix)) {
            int idxLastDot = prefix.lastIndexOf('.');
            if (idxLastDot > -1) {
                fileSuffix = prefix.substring(idxLastDot);
            }
            if (fileSuffix.isEmpty() || fileSuffix.length() > 6) {
                fileSuffix = ".tmp";
            }
        }
        name += new TempFileNameString() + fileSuffix;
        return new File(getTestTempDir(), name);
    }

    /**
     * Unique string based on current date/time to be used in names of temporary files.
     */
    private static final class TempFileNameString {
        private static final DateTimeFormatter FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
        private static final AtomicInteger     COUNTER   = new AtomicInteger(1);
        private final String                   name;

        private TempFileNameString() {
            name = LocalDateTime.now().format(FORMATTER) + '_' + String.format("%03d", COUNTER.getAndIncrement());
        }

        @Override
        public String toString() {
            return name;
        }
    }

}
