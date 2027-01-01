/*
Copyright (c) 2005 Health Market Science, Inc.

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

package io.github.spannm.jackcess.impl;

import static io.github.spannm.jackcess.impl.IndexCodes.ASC_BOOLEAN_FALSE;
import static io.github.spannm.jackcess.impl.IndexCodes.ASC_BOOLEAN_TRUE;
import static io.github.spannm.jackcess.impl.IndexCodes.DESC_BOOLEAN_FALSE;
import static io.github.spannm.jackcess.impl.IndexCodes.DESC_BOOLEAN_TRUE;
import static io.github.spannm.jackcess.impl.IndexCodes.getNullEntryFlag;
import static io.github.spannm.jackcess.impl.IndexCodes.getStartEntryFlag;

import io.github.spannm.jackcess.ConstraintViolationException;
import io.github.spannm.jackcess.Index;
import io.github.spannm.jackcess.IndexBuilder;
import io.github.spannm.jackcess.impl.ByteUtil.ByteStream;
import io.github.spannm.jackcess.util.ToStringBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Low-level representation of an MS Access table index.
 * <p>
 * This is the physical index data stored on disk, which may back one or more logical {@link io.github.spannm.jackcess.Index} objects
 * (e.g. a unique index and a foreign-key reference can share the same underlying data pages).
 *
 * <h2>Index entry encoding</h2>
 * Each row value that participates in an index is encoded into a compact, order-preserving byte sequence (an <em>index entry</em>).
 * The encoding is type-specific and is handled by inner {@link ColumnDescriptor} subclasses:
 * <ul>
 *   <li>Numeric types (INT, LONG, FLOAT, …) use big-endian binary representations with sign-bit adjustment.</li>
 *   <li>Text columns use a <em>collation sort order</em> (see {@link ColumnImpl.SortOrder}) to map characters to
 *       locale-sensitive byte codes. Jackcess currently supports the following sort orders:
 *       <ul>
 *         <li>{@link ColumnImpl#GENERAL_SORT_ORDER} – "General" (Access 2010+, LCID 1033, version 1)</li>
 *         <li>{@link ColumnImpl#GENERAL_LEGACY_SORT_ORDER} – "General Legacy" (Access 2000–2007, LCID 1033, version 0)</li>
 *         <li>{@link ColumnImpl#GENERAL_97_SORT_ORDER} – "General" (Access 97, LCID 1033, version −1)</li>
 *         <li>{@link ColumnImpl#RUSSIAN_SORT_ORDER} – Russian/Cyrillic (LCID 1049, version 0)</li>
 *         <li>{@link ColumnImpl#TURKISH_SORT_ORDER} – Turkish (LCID 1055, version 0)</li>
 *         <li>{@link ColumnImpl#UKRAINIAN_SORT_ORDER} – Ukrainian/Cyrillic (LCID 1058, version 0)</li>
 *       </ul>
 *       Any other sort order causes the index to be marked <em>read-only</em> via {@link #setUnsupportedReason}; write operations
 *       will throw {@link UnsupportedOperationException}. This is the root cause of
 *       <a href="https://github.com/spannm/ucanaccess/issues/35">UCanAccess issue #35</a> for databases with unsupported collations
 *       (e.g. Russian LCID 1049, Turkish LCID 1055, Ukrainian LCID 1058).
 *   </li>
 * </ul>
 *
 * <h2>Ascending vs. descending columns</h2>
 * For descending index columns all bytes written by a {@link ColumnDescriptor} are XOR-flipped (0xFF) after encoding,
 * so that a byte-wise ascending comparison of the raw entry bytes still yields the correct descending order.
 *
 * <h2>Index page structure</h2>
 * Index entries are stored in a B-tree of index data pages managed by {@link IndexPageCache}. Leaf pages hold the
 * actual encoded entries together with their {@link RowIdImpl}; intermediate pages hold separator entries pointing
 * to child pages. Pages are read lazily (on first access) and written back via {@link #update()}.
 *
 * @author Tim McCune
 *
 * @see ColumnImpl.SortOrder
 * @see GeneralLegacyIndexCodes
 * @see GeneralIndexCodes
 * @see General97IndexCodes
 */
public final class IndexData {

    static final Logger LOGGER = Logger.getLogger(Index.class.getName());

    /** special entry which is less than any other entry */
    public static final Entry FIRST_ENTRY = createSpecialEntry(RowIdImpl.FIRST_ROW_ID);

    /** special entry which is greater than any other entry */
    public static final Entry LAST_ENTRY = createSpecialEntry(RowIdImpl.LAST_ROW_ID);

    /**
     * special object which will always be greater than any other value, when searching for an index entry range in a multi-value index
     */
    public static final Object MAX_VALUE = new Object();

    /**
     * special object which will always be greater than any other value, when searching for an index entry range in a multi-value index
     */
    public static final Object MIN_VALUE = new Object();

    private static final DataPage NEW_ROOT_DATA_PAGE = new RootDataPage();

    static final int INVALID_INDEX_PAGE_NUMBER = 0;

    /** Max number of columns in an index */
    public static final int MAX_COLUMNS = 10;

    static final byte[] EMPTY_PREFIX = new byte[0];

    private static final byte[] ASC_EXT_DATE_TRAILER  = {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x02};
    private static final byte[] DESC_EXT_DATE_TRAILER = flipBytes(ByteUtil.copyOf(ASC_EXT_DATE_TRAILER, ASC_EXT_DATE_TRAILER.length));

    static final short COLUMN_UNUSED = -1;

    public static final byte ASCENDING_COLUMN_FLAG = (byte) 0x01;

    public static final byte UNIQUE_INDEX_FLAG       = (byte) 0x01;
    public static final byte IGNORE_NULLS_INDEX_FLAG = (byte) 0x02;
    public static final byte REQUIRED_INDEX_FLAG     = (byte) 0x08;
    public static final byte UNKNOWN_INDEX_FLAG      = (byte) 0x80;                                                                  // always seems to be set on indexes in access 2000+

    /** the byte after the index flags, for an index over a complex column. Every other index has 0 there */
    private static final byte COMPLEX_INDEX_MARKER = (byte) 0x02;

    private static final int MAGIC_INDEX_NUMBER = 1923;

    private static final ByteOrder ENTRY_BYTE_ORDER = ByteOrder.BIG_ENDIAN;

    /** maximum length of the key portion of an index entry. a longer key is truncated, and the bytes truncation discards are replaced with a KEY_DIGEST_LENGTH digest of them */
    private static final int   MAX_KEY_LENGTH    = 510;
    /** length of the digest which ends a truncated key */
    private static final int   KEY_DIGEST_LENGTH = 2;
    /** number of leading key bytes a truncated key keeps verbatim */
    private static final int   KEPT_KEY_LENGTH   = MAX_KEY_LENGTH - KEY_DIGEST_LENGTH;
    /** polynomial behind KEY_DIGEST_TABLE, the CRC-16/ARC polynomial in its MSB-first form */
    private static final int   KEY_DIGEST_POLY   = 0x8005;
    private static final int[] KEY_DIGEST_TABLE  = createKeyDigestTable();

    /** type attributes for Entries which simplify comparisons */
    public enum EntryType {
        /**
         * comparable type indicating this Entry should always compare less than valid RowIds
         */
        ALWAYS_FIRST,
        /**
         * comparable type indicating this Entry should always compare less than other valid entries with equal entryBytes
         */
        FIRST_VALID,
        /**
         * comparable type indicating this RowId should always compare normally
         */
        NORMAL,
        /**
         * comparable type indicating this Entry should always compare greater than other valid entries with equal entryBytes
         */
        LAST_VALID,
        /**
         * comparable type indicating this Entry should always compare greater than valid RowIds
         */
        ALWAYS_LAST
    }

    /** support status for an index */
    private enum IndexStatus {
        /** index is fully functional for both reads and writes */
        VALID,
        /** index was written with a fallback sort order; writes are allowed but the index is not suitable for lookups */
        BROKEN_WRITE,
        /** index cannot be written */
        READ_ONLY
    }

    public static final Comparator<byte[]> BYTE_CODE_COMPARATOR = (left, right) -> {
        if (left == right) { // NOPMD CompareObjectsWithEquals - fast-path identity check, byte[] has no meaningful equals()
            return 0;
        } else if (left == null) {
            return -1;
        } else if (right == null) {
            return 1;
        }

        int len = Math.min(left.length, right.length);
        int pos = 0;
        while (pos < len && left[pos] == right[pos]) {
            pos++;
        }
        if (pos < len) {
            return ByteUtil.asUnsignedByte(left[pos]) < ByteUtil.asUnsignedByte(right[pos]) ? -1 : 1;
        }
        return Integer.compare(left.length, right.length);
    };

    /** name, generated on demand */
    private String                       name;
    /** owning table */
    private final TableImpl              table;
    /** 0-based index data number */
    private final int                    number;
    /** Page number of the root index data */
    private int                          rootPageNumber;
    /**
     * offset within the tableDefinition buffer of the uniqueEntryCount for this index
     */
    private final int                    uniqueEntryCountOffset;
    /**
     * The number of unique entries which have been added to this index. note, however, that it is never decremented, only incremented (as observed in Access).
     */
    private int                          uniqueEntryCount;
    /** List of columns and flags */
    private final List<ColumnDescriptor> columns      = new ArrayList<>();
    /** the logical indexes which this index data backs */
    private final List<Index>            indexes      = new ArrayList<>();
    /** flags for this index */
    private byte                         indexFlags;
    /** Usage map of pages that this index owns */
    private UsageMap                     ownedPages;
    /**
     * {@code true} if the index entries have been initialized, {@code false} otherwise
     */
    private boolean                      initialized;
    /** modification count for the table, keeps cursors up-to-date */
    private int                          modCount;
    /** temp buffer used to read/write the index pages */
    private final TempBufferHolder       indexBufferH = TempBufferHolder.newHolder(TempBufferHolder.Type.SOFT, true);
    /** temp buffer used to create index entries */
    private ByteStream                   entryBuffer;
    /** max size for all the entries written to a given index data page */
    private final int                    maxPageEntrySize;
    /** whether or not this index data is backing a primary key logical index */
    private boolean                      primaryKey;
    /** current support status of this index */
    private IndexStatus                  status       = IndexStatus.VALID;
    /** if non-null, the reason why this index has a non-{@link IndexStatus#VALID} status */
    private String                       unsupportedReason;
    /** Cache which manages the index pages */
    private final IndexPageCache         pageCache;

    IndexData(TableImpl table, int number, int uniqueEntryCount, int uniqueEntryCountOffset) {
        this.table = table;
        this.number = number;
        this.uniqueEntryCount = uniqueEntryCount;
        this.uniqueEntryCountOffset = uniqueEntryCountOffset;
        maxPageEntrySize = calcMaxPageEntrySize(table.getFormat());
        pageCache = new IndexPageCache(this);
    }

    /**
     * Creates an IndexData appropriate for the given table, using information from the given table definition buffer.
     */
    public static IndexData create(TableImpl table, ByteBuffer tableBuffer, int number, JetFormat format) {
        int uniqueEntryCountOffset = format.OFFSET_INDEX_DEF_BLOCK + number * format.SIZE_INDEX_DEFINITION + 4;
        int uniqueEntryCount = tableBuffer.getInt(uniqueEntryCountOffset);

        return new IndexData(table, number, uniqueEntryCount, uniqueEntryCountOffset);
    }

    public String getName() {
        if (name == null) {
            if (indexes.size() == 1) {
                name = indexes.get(0).getName();
            } else if (!indexes.isEmpty()) {
                List<String> names = new ArrayList<>(indexes.size());
                for (Index idx : indexes) {
                    names.add(idx.getName());
                }
                name = names.toString();
            } else {
                name = String.valueOf(number);
            }
        }
        return name;
    }

    public TableImpl getTable() {
        return table;
    }

    public JetFormat getFormat() {
        return getTable().getFormat();
    }

    public PageChannel getPageChannel() {
        return getTable().getPageChannel();
    }

    /**
     * Returns the "main" logical index which is backed by this data.
     *
     * @return the "main" logical index which is backed by this data.
     */
    public Index getPrimaryIndex() {
        return indexes.get(0);
    }

    /**
     * Returns all of the Indexes backed by this data (unmodifiable List).
     *
     * @return All of the Indexes backed by this data (unmodifiable List)
     */
    public List<Index> getIndexes() {
        return Collections.unmodifiableList(indexes);
    }

    /**
     * Adds a logical index which this data is backing.
     */
    void addIndex(Index index) {

        // we keep foreign key indexes at the back of the list. this way the
        // primary index will be a non-foreign key index (if any)
        if (index.isForeignKey()) {
            indexes.add(index);
        } else {
            int pos = indexes.size();
            while (pos > 0) {
                if (!indexes.get(pos - 1).isForeignKey()) {
                    break;
                }
                pos--;
            }
            indexes.add(pos, index);

            // also, keep track of whether or not this is a primary key index
            primaryKey |= index.isPrimaryKey();
        }

        // force name to be regenerated
        name = null;
    }

    public byte getIndexFlags() {
        return indexFlags;
    }

    public int getIndexDataNumber() {
        return number;
    }

    public int getUniqueEntryCount() {
        return uniqueEntryCount;
    }

    public int getUniqueEntryCountOffset() {
        return uniqueEntryCountOffset;
    }

    boolean isBackingPrimaryKey() {
        return primaryKey;
    }

    /**
     * Whether or not {@code null} values are actually recorded in the index.
     */
    public boolean shouldIgnoreNulls() {
        return (indexFlags & IGNORE_NULLS_INDEX_FLAG) != 0;
    }

    /**
     * Whether or not index entries must be unique. <p> Some notes about uniqueness: <ul> <li>Access does not seem to consider multiple {@code null} entries invalid for a unique index</li> <li>text
     * indexes collapse case, and Access seems to compare <b>only</b> the index entry bytes, therefore two strings which differ only in case <i>will violate</i> the unique constraint</li> </ul>
     */
    public boolean isUnique() {
        return isBackingPrimaryKey() || (indexFlags & UNIQUE_INDEX_FLAG) != 0;
    }

    /**
     * Whether or not values are required in the columns.
     */
    public boolean isRequired() {
        return (indexFlags & REQUIRED_INDEX_FLAG) != 0;
    }

    /**
     * Returns the Columns for this index (unmodifiable)
     */
    public List<ColumnDescriptor> getColumns() {
        return Collections.unmodifiableList(columns);
    }

    public int getColumnCount() {
        return columns.size();
    }

    /**
     * Whether or not the complete index state has been read.
     */
    public boolean isInitialized() {
        return initialized;
    }

    int getRootPageNumber() {
        return rootPageNumber;
    }

    /**
     * Marks this index as unsupported for write operations due to a feature that Jackcess cannot (yet) encode.
     * <p>
     * Once called, {@link #unsupportedReason} is set to a non-{@code null} string and every subsequent call to
     * {@link #update()} will throw an {@link UnsupportedOperationException}. The index remains fully readable.
     * <p>
     * Current cases that trigger this method:
     * <ul>
     *   <li>A text column with an unrecognised collating sort order (e.g. Turkish / LCID 1055) – see
     *       {@link #newColumnDescriptor} and {@link ColumnImpl.SortOrder}.</li>
     *   <li>A column whose data type has no supported index encoding (e.g. OLE, ATTACHMENT).</li>
     * </ul>
     * The message is logged at {@link java.lang.System.Logger.Level#WARNING} for user tables and
     * {@link java.lang.System.Logger.Level#DEBUG} for system tables (where unsupported indexes are expected and
     * harmless).
     *
     * @param reason human-readable description of why the index cannot be written; will be enriched with
     *               database/table/index context via {@link #withErrorContext(String)}
     * @param newStatus the resulting support status; either {@link IndexStatus#BROKEN_WRITE} (writes still allowed
     *               but the index is unsuitable for lookups) or {@link IndexStatus#READ_ONLY} (writes disabled
     *               entirely)
     * @param col    the column whose descriptor triggered the unsupported condition
     */
    private void setUnsupportedReason(String reason, IndexStatus newStatus, ColumnImpl col) {
        status = newStatus;
        unsupportedReason = withErrorContext(reason);
        String suffix = status == IndexStatus.READ_ONLY ? "making read-only" : "index not suitable for lookups";
        LOGGER.log(col.getTable().isSystem() ? Level.FINE : Level.WARNING, "{0}, {1}", new Object[] {unsupportedReason, suffix});
    }

    /**
     * Returns the reason why this index is not fully valid, or {@code null} if the index is fully writable and usable
     * for lookups.
     * <p>
     * A non-{@code null} value means that {@link #setUnsupportedReason} was called during index initialisation
     * because Jackcess cannot encode entries for at least one of the index columns. Callers (e.g.
     * {@code DatabaseImpl.readSystemCatalog}) may inspect this value to decide whether to fall back to a table scan
     * instead of using an index cursor.
     *
     * @return unsupported reason string, or {@code null} if the index is fully valid
     */
    String getUnsupportedReason() {
        return unsupportedReason;
    }

    /**
     * Returns {@code true} if this index is fully functional for both reads and writes.
     */
    boolean isValid() {
        return status == IndexStatus.VALID;
    }

    /**
     * Returns {@code true} if write operations are disabled entirely for this index. Note that a non-valid index
     * that is not read-only ({@link IndexStatus#BROKEN_WRITE}) still allows writes, using a fallback encoding, but is
     * not suitable for lookups.
     */
    boolean isReadOnly() {
        return status == IndexStatus.READ_ONLY;
    }

    int getMaxPageEntrySize() {
        return maxPageEntrySize;
    }

    /**
     * Returns the number of database pages owned by this index data.
     */
    public int getOwnedPageCount() {
        return ownedPages.getPageCount();
    }

    void addOwnedPage(int pageNumber) throws IOException {
        ownedPages.addPageNumber(pageNumber);
    }

    void collectUsageMapPages(Collection<Integer> pages) {
        pages.add(ownedPages.getTablePageNumber());
    }

    /**
     * Used by unit tests to validate the internal status of the index.
     *
     * @param forceLoad if {@code false} only validate currently loaded index data pages, otherwise, load and validate all index pages
     */
    public void validate(boolean forceLoad) throws IOException {
        initialize();
        pageCache.validate(forceLoad);
    }

    /**
     * Returns the number of index entries in the index. Only called by unit tests. <p> Forces index initialization.
     */
    public int getEntryCount() throws IOException {
        initialize();
        EntryCursor cursor = cursor();
        Entry endEntry = cursor.getLastEntry();
        int count = 0;
        while (!endEntry.equals(cursor.getNextEntry())) {
            count++;
        }
        return count;
    }

    /**
     * Forces initialization of this index (actual parsing of index pages). normally, the index will not be initialized until the entries are actually needed.
     */
    public void initialize() throws IOException {
        if (!initialized) {
            pageCache.setRootPageNumber(getRootPageNumber());
            initialized = true;
        }
    }

    /**
     * Writes the current index state to the database. <p> Forces index initialization.
     */
    public void update() throws IOException {
        // make sure we've parsed the entries
        initialize();

        if (isReadOnly()) {
            throw new UnsupportedOperationException("Cannot write indexes of this type due to " + unsupportedReason);
        }
        pageCache.write();
    }

    /**
     * Read the rest of the index info from a tableBuffer
     *
     * @param tableBuffer table definition buffer to read from initial info
     * @param availableColumns Columns that this index may use
     */
    public void read(ByteBuffer tableBuffer, List<ColumnImpl> availableColumns) throws IOException {
        ByteUtil.forward(tableBuffer, getFormat().SKIP_BEFORE_INDEX); // Forward past Unknown

        for (int i = 0; i < MAX_COLUMNS; i++) {
            short columnNumber = tableBuffer.getShort();
            byte colFlags = tableBuffer.get();
            if (columnNumber != COLUMN_UNUSED) {
                // find the desired column by column number (which is not necessarily
                // the same as the column index)
                ColumnImpl idxCol = null;
                for (ColumnImpl col : availableColumns) {
                    if (col.getColumnNumber() == columnNumber) {
                        idxCol = col;
                        break;
                    }
                }
                if (idxCol == null) {
                    throw new IOException(withErrorContext("Could not find column with number " + columnNumber + " for index"));
                }
                columns.add(newColumnDescriptor(idxCol, colFlags));
            }
        }

        ownedPages = UsageMap.read(getTable().getDatabase(), tableBuffer);

        rootPageNumber = tableBuffer.getInt();

        ByteUtil.forward(tableBuffer, getFormat().SKIP_BEFORE_INDEX_FLAGS); // Forward past Unknown
        indexFlags = tableBuffer.get();
        ByteUtil.forward(tableBuffer, getFormat().SKIP_AFTER_INDEX_FLAGS); // Forward past other stuff
    }

    /**
     * Writes the index row count definitions into a table definition buffer.
     *
     * @param creator description of the indexes to write
     * @param buffer Buffer to write to
     */
    static void writeRowCountDefinitions(TableCreator creator, ByteBuffer buffer) {
        writeRowCountDefinitions(creator, buffer, creator.getIndexCount());
    }

    /**
     * Writes the index row count definitions into a table definition buffer.
     *
     * @param creator description of the indexes to write
     * @param buffer Buffer to write to
     * @param idxCount num indexes to write
     */
    static void writeRowCountDefinitions(TableMutator creator, ByteBuffer buffer, int idxCount) {
        // index row counts (empty data)
        ByteUtil.forward(buffer, idxCount * creator.getFormat().SIZE_INDEX_DEFINITION);
    }

    /**
     * Writes the index definitions into a table definition buffer.
     *
     * @param creator description of the indexes to write
     * @param buffer Buffer to write to
     */
    static void writeDefinitions(TableCreator creator, ByteBuffer buffer) throws IOException {
        ByteBuffer rootPageBuffer = createRootPageBuffer(creator);

        for (TableMutator.IndexDataState idxDataState : creator.getIndexDataStates()) {
            writeDefinition(creator, buffer, idxDataState, rootPageBuffer);
        }
    }

    /**
     * Writes the index definitions into a table definition buffer.
     *
     * @param creator description of the indexes to write
     * @param buffer Buffer to write to
     */
    @SuppressWarnings("resource")
    static void writeDefinition(TableMutator creator, ByteBuffer buffer, TableMutator.IndexDataState idxDataState, ByteBuffer rootPageBuffer) throws IOException {
        if (rootPageBuffer == null) {
            rootPageBuffer = createRootPageBuffer(creator);
        }

        buffer.putInt(MAGIC_INDEX_NUMBER); // seemingly constant magic value

        // write column information (always MAX_COLUMNS entries)
        IndexBuilder idx = idxDataState.getFirstIndex();
        List<IndexBuilder.Column> idxColumns = idx.getColumns();
        boolean isComplexIndex = false;
        for (int i = 0; i < MAX_COLUMNS; ++i) {

            short columnNumber = COLUMN_UNUSED;
            byte flags = 0;

            if (i < idxColumns.size()) {

                // determine column info
                IndexBuilder.Column idxCol = idxColumns.get(i);
                flags = idxCol.getFlags();

                // find actual table column number
                columnNumber = creator.getColumnNumber(idxCol.getName());
                isComplexIndex |= creator.isComplexColumn(idxCol.getName());
                if (columnNumber == COLUMN_UNUSED) {
                    // should never happen as this is validated before
                    throw new IllegalArgumentException(withErrorContext("Column with name " + idxCol.getName() + " not found", creator.getDatabase(), creator.getTableName(), idx.getName()));
                }
            }

            buffer.putShort(columnNumber); // table column number
            buffer.put(flags); // column flags (e.g. ordering)
        }

        buffer.put(idxDataState.getUmapRowNumber()); // umap row
        ByteUtil.put3ByteInt(buffer, idxDataState.getUmapPageNumber()); // umap page

        // write empty root index page
        creator.getPageChannel().writePage(rootPageBuffer, idxDataState.getRootPageNumber());

        buffer.putInt(idxDataState.getRootPageNumber());
        buffer.putInt(0); // unknown
        buffer.put(idx.getFlags()); // index flags (unique, etc.)
        buffer.put(isComplexIndex ? COMPLEX_INDEX_MARKER : 0);
        ByteUtil.forward(buffer, 4); // unknown
    }

    private static ByteBuffer createRootPageBuffer(TableMutator creator) throws IOException {
        ByteBuffer rootPageBuffer = creator.getPageChannel().createPageBuffer();
        writeDataPage(rootPageBuffer, NEW_ROOT_DATA_PAGE, creator.getTdefPageNumber(), creator.getFormat());
        return rootPageBuffer;
    }

    /**
     * Prepares to add a row to this index. All constraints are checked before this method returns. <p> Forces index initialization.
     *
     * @param row Row to add
     * @param rowId rowId of the row to be added
     *
     * @return a PendingChange which can complete the addition or roll it back
     */
    public PendingChange prepareAddRow(Object[] row, RowIdImpl rowId, PendingChange nextChange) throws IOException {
        return prepareAddRow(row, rowId, new AddRowPendingChange(nextChange));
    }

    private PendingChange prepareAddRow(Object[] row, RowIdImpl rowId, AddRowPendingChange change) throws IOException {
        int nullCount = countNullValues(row);
        boolean isNullEntry = nullCount == columns.size();
        if (shouldIgnoreNulls() && isNullEntry) {
            // nothing to do
            return change;
        }
        requireNoNullViolation(row, nullCount);

        // make sure we've parsed the entries
        initialize();

        return prepareAddEntry(new Entry(createEntryBytes(row), rowId), isNullEntry, row, change);
    }

    /**
     * Adds an entry to the correct index dataPage, maintaining the order.
     */
    private PendingChange prepareAddEntry(Entry newEntry, boolean isNullEntry, Object[] row, AddRowPendingChange change) throws IOException {
        DataPage dataPage = findDataPage(newEntry);
        int idx = dataPage.findEntry(newEntry);
        if (idx < 0) {

            // this is a new entry
            idx = missingIndexToInsertionPoint(idx);

            Position newPos = new Position(dataPage, idx, newEntry, true);
            Position nextPos = getNextPosition(newPos);
            Position prevPos = getPreviousPosition(newPos);

            // determine if the addition of this entry would break the uniqueness
            // constraint. See isUnique() for some notes about uniqueness as
            // defined by Access.
            boolean isDupeEntry = (nextPos != null && newEntry.equalsEntryBytes(nextPos.getEntry())) || (prevPos != null && newEntry.equalsEntryBytes(prevPos.getEntry()));
            if (isUnique() && !isNullEntry && isDupeEntry) {
                throw createUniqueViolation(row);
            }

            change.setAddRow(newEntry, dataPage, idx, isDupeEntry);

        } else {

            change.setOldRow(newEntry);
        }
        return change;
    }

    /**
     * Checks whether the given row could be updated without violating a constraint of this index.
     * Unlike {@link #prepareUpdateRow} this does not modify the index.
     * <p>
     * Forces index initialization.
     *
     * @param rowId  rowId of the row to be updated
     * @param newRow Row to be added
     * @throws ConstraintViolationException if the new row violates a constraint of this index
     */
    void validateUpdateRow(RowIdImpl rowId, Object[] newRow) throws IOException {
        int nullCount = countNullValues(newRow);
        boolean isNullEntry = nullCount == columns.size();
        if (shouldIgnoreNulls() && isNullEntry) {
            return;
        }
        requireNoNullViolation(newRow, nullCount);
        if (!isUnique() || isNullEntry) {
            return;
        }

        // the row being updated may keep its own entry, any other row with the same entry is a duplicate
        EntryCursor cursor = cursor(newRow, true, newRow, true);
        Entry endEntry = cursor.getLastEntry();
        for (Entry entry = cursor.getNextEntry(); !endEntry.equals(entry); entry = cursor.getNextEntry()) {
            if (!entry.getRowId().equals(rowId)) {
                throw createUniqueViolation(newRow);
            }
        }
    }

    /**
     * Throws if the given row has null values which this index does not allow.
     */
    private void requireNoNullViolation(Object[] row, int nullCount) throws ConstraintViolationException {
        if (nullCount > 0 && (isBackingPrimaryKey() || isRequired())) {
            throw new ConstraintViolationException(withErrorContext(String.format("Null value found in row %s for primary key or required index", Arrays.toString(row))));
        }
    }

    /**
     * Creates the exception for a row which duplicates an entry of this unique index.
     */
    private ConstraintViolationException createUniqueViolation(Object[] row) {
        return new ConstraintViolationException(withErrorContext(String.format("New row %s violates uniqueness constraint for index", Arrays.toString(row))));
    }

    /**
     * Prepares to update a row in this index. All constraints are checked before this method returns. <p> Forces index initialization.
     *
     * @param oldRow Row to be removed
     * @param newRow Row to be added
     * @param rowId rowId of the row to be updated
     *
     * @return a PendingChange which can complete the update or roll it back
     */
    public PendingChange prepareUpdateRow(Object[] oldRow, RowIdImpl rowId, Object[] newRow, PendingChange nextChange) throws IOException {
        UpdateRowPendingChange change = new UpdateRowPendingChange(nextChange);
        change.setOldRow(deleteRowImpl(oldRow, rowId));

        try {
            prepareAddRow(newRow, rowId, change);
            return change;
        } catch (ConstraintViolationException ex) {
            // need to undo the deletion before bailing
            change.rollback();
            throw ex;
        }
    }

    /**
     * Removes a row from this index <p> Forces index initialization.
     *
     * @param row Row to remove
     * @param rowId rowId of the row to be removed
     */
    public void deleteRow(Object[] row, RowIdImpl rowId) throws IOException {
        deleteRowImpl(row, rowId);
    }

    private Entry deleteRowImpl(Object[] row, RowIdImpl rowId) throws IOException {
        int nullCount = countNullValues(row);
        if (shouldIgnoreNulls() && nullCount == columns.size()) {
            // nothing to do
            return null;
        }

        // make sure we've parsed the entries
        initialize();

        Entry oldEntry = new Entry(createEntryBytes(row), rowId);
        Entry removedEntry = removeEntry(oldEntry);
        if (removedEntry != null) {
            ++modCount;
        } else {
            LOGGER.log(Level.WARNING, withErrorContext("Failed removing index entry " + oldEntry + " for row: " + Arrays.toString(row)));
        }
        return removedEntry;
    }

    /**
     * Removes an entry from the relevant index dataPage, maintaining the order. Will search by RowId if entry is not found (in case a partial entry was provided).
     */
    private Entry removeEntry(Entry oldEntry) throws IOException {
        DataPage dataPage = findDataPage(oldEntry);
        int idx = dataPage.findEntry(oldEntry);
        boolean doRemove = false;
        if (idx < 0) {
            // the caller may have only read some of the row data, if this is the
            // case, just search for the page/row numbers
            // TODO, we could force caller to get relevant values?
            EntryCursor cursor = cursor();
            Position endPos = cursor.lastPos;
            Position tmpPos = cursor.getAnotherPosition(CursorImpl.MOVE_FORWARD);
            while (!endPos.equals(tmpPos)) {
                if (tmpPos.getEntry().getRowId().equals(oldEntry.getRowId())) {
                    dataPage = tmpPos.getDataPage();
                    idx = tmpPos.getIndex();
                    doRemove = true;
                    break;
                }
                tmpPos = cursor.getAnotherPosition(CursorImpl.MOVE_FORWARD);
            }
        } else {
            doRemove = true;
        }

        Entry removedEntry = null;
        if (doRemove) {
            // found it!
            removedEntry = dataPage.removeEntry(idx);
        }

        return removedEntry;
    }

    public static void commitAll(PendingChange change) throws IOException {
        while (change != null) {
            change.commit();
            change = change.getNext();
        }
    }

    public static void rollbackAll(PendingChange change) throws IOException {
        while (change != null) {
            change.rollback();
            change = change.getNext();
        }
    }

    /**
     * Gets a new cursor for this index. <p> Forces index initialization.
     */
    public EntryCursor cursor() throws IOException {
        return cursor(null, true, null, true);
    }

    /**
     * Gets a new cursor for this index, narrowed to the range defined by the given startRow and endRow. <p> Forces index initialization.
     *
     * @param startRow the first row of data for the cursor, or {@code null} for the first entry
     * @param startInclusive whether or not startRow is inclusive or exclusive
     * @param endRow the last row of data for the cursor, or {@code null} for the last entry
     * @param endInclusive whether or not endRow is inclusive or exclusive
     */
    public EntryCursor cursor(Object[] startRow, boolean startInclusive, Object[] endRow, boolean endInclusive) throws IOException {
        initialize();
        Entry startEntry = FIRST_ENTRY;
        byte[] startEntryBytes = null;
        if (startRow != null) {
            startEntryBytes = createEntryBytes(startRow);
            startEntry = new Entry(startEntryBytes, startInclusive ? RowIdImpl.FIRST_ROW_ID : RowIdImpl.LAST_ROW_ID);
        }
        Entry endEntry = LAST_ENTRY;
        if (endRow != null) {
            // reuse startEntryBytes if startRow and endRow are same array. this is
            // common for "lookup" code
            byte[] endEntryBytes = startRow == endRow ? startEntryBytes : createEntryBytes(endRow); // NOPMD CompareObjectsWithEquals - intentional identity check, reuse only if same array instance
            endEntry = new Entry(endEntryBytes, endInclusive ? RowIdImpl.LAST_ROW_ID : RowIdImpl.FIRST_ROW_ID);
        }
        return new EntryCursor(findEntryPosition(startEntry), findEntryPosition(endEntry));
    }

    private Position findEntryPosition(Entry entry) throws IOException {
        DataPage dataPage = findDataPage(entry);
        int idx = dataPage.findEntry(entry);
        boolean between = false;
        if (idx < 0) {
            // given entry was not found exactly. our current position is now
            // really between two indexes, but we cannot support that as an integer
            // value, so we set a flag instead
            idx = missingIndexToInsertionPoint(idx);
            between = true;
        }
        return new Position(dataPage, idx, entry, between);
    }

    private Position getNextPosition(Position curPos) throws IOException {
        // get the next index (between-ness is handled internally)
        int nextIdx = curPos.getNextIndex();
        Position nextPos = null;
        if (nextIdx < curPos.getDataPage().getEntries().size()) {
            nextPos = new Position(curPos.getDataPage(), nextIdx);
        } else {
            int nextPageNumber = curPos.getDataPage().getNextPageNumber();
            DataPage nextDataPage = null;
            while (nextPageNumber != INVALID_INDEX_PAGE_NUMBER) {
                DataPage dp = getDataPage(nextPageNumber);
                if (!dp.isEmpty()) {
                    nextDataPage = dp;
                    break;
                }
                nextPageNumber = dp.getNextPageNumber();
            }
            if (nextDataPage != null) {
                nextPos = new Position(nextDataPage, 0);
            }
        }
        return nextPos;
    }

    /**
     * Returns the Position before the given one, or {@code null} if none.
     */
    private Position getPreviousPosition(Position curPos) throws IOException {
        // get the previous index (between-ness is handled internally)
        int prevIdx = curPos.getPrevIndex();
        Position prevPos = null;
        if (prevIdx >= 0) {
            prevPos = new Position(curPos.getDataPage(), prevIdx);
        } else {
            int prevPageNumber = curPos.getDataPage().getPrevPageNumber();
            DataPage prevDataPage = null;
            while (prevPageNumber != INVALID_INDEX_PAGE_NUMBER) {
                DataPage dp = getDataPage(prevPageNumber);
                if (!dp.isEmpty()) {
                    prevDataPage = dp;
                    break;
                }
                prevPageNumber = dp.getPrevPageNumber();
            }
            if (prevDataPage != null) {
                prevPos = new Position(prevDataPage, prevDataPage.getEntries().size() - 1);
            }
        }
        return prevPos;
    }

    /**
     * Returns the valid insertion point for an index indicating a missing entry.
     */
    static int missingIndexToInsertionPoint(int idx) {
        return -(idx + 1);
    }

    /**
     * Constructs an array of values appropriate for this index from the given column values, expected to match the columns for this index.
     *
     * @return the appropriate sparse array of data
     * @throws IllegalArgumentException if the wrong number of values are provided
     */
    public Object[] constructIndexRowFromEntry(Object... values) {
        if (values.length != columns.size()) {
            throw new IllegalArgumentException(withErrorContext("Wrong number of column values given " + values.length + ", expected " + columns.size()));
        }
        int valIdx = 0;
        Object[] idxRow = new Object[getTable().getColumnCount()];
        for (ColumnDescriptor col : columns) {
            idxRow[col.getColumnIndex()] = values[valIdx++];
        }
        return idxRow;
    }

    /**
     * Constructs an array of values appropriate for this index from the given column values, possibly only providing a prefix subset of the index columns (at least one value must be provided). If a
     * prefix entry is provided, any missing, trailing index entry values will use the given filler value.
     *
     * @return the appropriate sparse array of data
     * @throws IllegalArgumentException if at least one value is not provided
     */
    public Object[] constructPartialIndexRowFromEntry(Object filler, Object... values) {
        if (values.length == 0) {
            throw new IllegalArgumentException(withErrorContext("At least one column value must be provided"));
        }
        if (values.length > columns.size()) {
            throw new IllegalArgumentException(withErrorContext("Too many column values given " + values.length + ", expected at most " + columns.size()));
        }
        int valIdx = 0;
        Object[] idxRow = new Object[getTable().getColumnCount()];
        for (ColumnDescriptor col : columns) {
            idxRow[col.getColumnIndex()] = valIdx < values.length ? values[valIdx] : filler;
            valIdx++;
        }
        return idxRow;
    }

    /**
     * Constructs an array of values appropriate for this index from the given column value.
     *
     * @return the appropriate sparse array of data or {@code null} if not all columns for this index were provided
     */
    public Object[] constructIndexRow(String colName, Object value) {
        return constructIndexRow(Collections.singletonMap(colName, value));
    }

    /**
     * Constructs an array of values appropriate for this index from the given column values.
     *
     * @return the appropriate sparse array of data or {@code null} if not all columns for this index were provided
     */
    public Object[] constructIndexRow(Map<String, ?> row) {
        for (ColumnDescriptor col : columns) {
            if (!row.containsKey(col.getName())) {
                return null;
            }
        }

        Object[] idxRow = new Object[getTable().getColumnCount()];
        for (ColumnDescriptor col : columns) {
            idxRow[col.getColumnIndex()] = row.get(col.getName());
        }
        return idxRow;
    }

    /**
     * Constructs an array of values appropriate for this index from the given column value, which must be the first column of the index. Any missing, trailing index entry values will use the given
     * filler value.
     *
     * @return the appropriate sparse array of data or {@code null} if no prefix list of columns for this index were provided
     */
    public Object[] constructPartialIndexRow(Object filler, String colName, Object value) {
        return constructPartialIndexRow(filler, Collections.singletonMap(colName, value));
    }

    /**
     * Constructs an array of values appropriate for this index from the given column values, possibly only using a subset of the given values. A partial row can be created if one or more prefix
     * column values are provided. If a prefix can be found, any missing, trailing index entry values will use the given filler value.
     *
     * @return the appropriate sparse array of data or {@code null} if no prefix list of columns for this index were provided
     */
    public Object[] constructPartialIndexRow(Object filler, Map<String, ?> row) {
        // see if we have at least one prefix column
        int numCols = 0;
        for (ColumnDescriptor col : columns) {
            if (!row.containsKey(col.getName())) {
                if (numCols == 0) {
                    // can't do it, need at least first column
                    return null;
                }
                break;
            }
            numCols++;
        }

        // fill in the row with either the prefix values or the filler value, as
        // appropriate
        Object[] idxRow = new Object[getTable().getColumnCount()];
        int valIdx = 0;
        for (ColumnDescriptor col : columns) {
            idxRow[col.getColumnIndex()] = valIdx < numCols ? row.get(col.getName()) : filler;
            valIdx++;
        }
        return idxRow;
    }

    @Override
    public String toString() {
        ToStringBuilder sb = ToStringBuilder.builder(this).append("dataNumber", number).append("pageNumber", rootPageNumber).append("isBackingPrimaryKey", isBackingPrimaryKey())
            .append("isUnique", isUnique()).append("ignoreNulls", shouldIgnoreNulls()).append("isRequired", isRequired()).append("columns", columns).append("initialized", initialized);
        if (initialized) {
            try {
                sb.append("entryCount", getEntryCount());
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }
        return sb.append("pageCache", pageCache).toString();
    }

    /**
     * Write the given index page out to a buffer
     */
    void writeDataPage(DataPage dataPage) throws IOException {
        if (dataPage.getCompressedEntrySize() > maxPageEntrySize) {
            throw new IllegalStateException(withErrorContext("data page is too large"));
        }

        ByteBuffer buffer = indexBufferH.getPageBuffer(getPageChannel());

        writeDataPage(buffer, dataPage, getTable().getTableDefPageNumber(), getFormat());

        getPageChannel().writePage(buffer, dataPage.getPageNumber());
    }

    /**
     * Writes the data page info to the given buffer.
     */
    static void writeDataPage(ByteBuffer buffer, DataPage dataPage, int tdefPageNumber, JetFormat format) throws IOException {
        buffer.put(dataPage.isLeaf() ? PageTypes.INDEX_LEAF : PageTypes.INDEX_NODE); // Page type
        buffer.put((byte) 0x01); // Unknown
        buffer.putShort((short) 0); // Free space
        buffer.putInt(tdefPageNumber);

        buffer.putInt(0); // Unknown
        buffer.putInt(dataPage.getPrevPageNumber()); // Prev page
        buffer.putInt(dataPage.getNextPageNumber()); // Next page
        buffer.putInt(dataPage.getChildTailPageNumber()); // ChildTail page

        byte[] entryPrefix = dataPage.getEntryPrefix();
        buffer.putShort((short) entryPrefix.length); // entry prefix byte count
        buffer.put((byte) dataPage.getLevel()); // level in the index tree

        byte[] entryMask = new byte[format.SIZE_INDEX_ENTRY_MASK];
        // first entry includes the prefix
        int totalSize = entryPrefix.length;
        for (Entry entry : dataPage.getEntries()) {
            totalSize += entry.size() - entryPrefix.length;
            int idx = totalSize / 8;
            entryMask[idx] = (byte) ((entryMask[idx] & 0xff) | 1 << totalSize % 8);
        }
        buffer.put(entryMask);

        // first entry includes the prefix
        buffer.put(entryPrefix);

        for (Entry entry : dataPage.getEntries()) {
            entry.write(buffer, entryPrefix);
        }

        // update free space
        buffer.putShort(2, (short) (format.PAGE_SIZE - buffer.position()));
    }

    /**
     * Reads an index page, populating the correct collection based on the page type (node or leaf).
     */
    void readDataPage(DataPage dataPage) throws IOException {
        ByteBuffer buffer = indexBufferH.getPageBuffer(getPageChannel());
        getPageChannel().readPage(buffer, dataPage.getPageNumber());

        boolean isLeaf = isLeafPage(buffer);
        dataPage.setLeaf(isLeaf);
        dataPage.setLevel(readLevel(buffer, getFormat()));

        // note, "header" data is in LITTLE_ENDIAN format, entry data is in
        // BIG_ENDIAN format
        int entryPrefixLength = ByteUtil.getUnsignedShort(buffer, getFormat().OFFSET_INDEX_COMPRESSED_BYTE_COUNT);
        int entryMaskLength = getFormat().SIZE_INDEX_ENTRY_MASK;
        int entryMaskPos = getFormat().OFFSET_INDEX_ENTRY_MASK;
        int entryPos = entryMaskPos + entryMaskLength;
        int lastStart = 0;
        int totalEntrySize = 0;
        byte[] entryPrefix = null;
        List<Entry> entries = new ArrayList<>();
        TempBufferHolder tmpEntryBufferH = TempBufferHolder.newHolder(TempBufferHolder.Type.HARD, true, ENTRY_BYTE_ORDER);

        Entry prevEntry = FIRST_ENTRY;
        for (int i = 0; i < entryMaskLength; i++) {
            byte entryMask = buffer.get(entryMaskPos + i);
            for (int j = 0; j < 8; j++) {
                if ((entryMask & 0xFF & 1 << j) != 0) {
                    int length = i * 8 + j - lastStart;
                    buffer.position(entryPos + lastStart);

                    // determine if we can read straight from the index page (if no
                    // entryPrefix). otherwise, create temp buf with complete entry.
                    ByteBuffer curEntryBuffer = buffer;
                    int curEntryLen = length;
                    if (entryPrefix != null) {
                        curEntryBuffer = getTempEntryBuffer(buffer, length, entryPrefix, tmpEntryBufferH);
                        curEntryLen += entryPrefix.length;
                    }
                    totalEntrySize += curEntryLen;

                    Entry entry = newEntry(curEntryBuffer, curEntryLen, isLeaf);
                    if (prevEntry.compareTo(entry) >= 0) {
                        throw new IOException(withErrorContext("Unexpected order in index entries, " + prevEntry + " >= " + entry));
                    }

                    entries.add(entry);

                    if (entries.size() == 1 && entryPrefixLength > 0) {
                        // read any shared entry prefix
                        entryPrefix = new byte[entryPrefixLength];
                        buffer.position(entryPos + lastStart);
                        buffer.get(entryPrefix);
                    }

                    lastStart += length;
                    prevEntry = entry;
                }
            }
        }

        dataPage.setEntryPrefix(entryPrefix != null ? entryPrefix : EMPTY_PREFIX);
        dataPage.setEntries(entries);
        dataPage.setTotalEntrySize(totalEntrySize);

        int prevPageNumber = buffer.getInt(getFormat().OFFSET_PREV_INDEX_PAGE);
        int nextPageNumber = buffer.getInt(getFormat().OFFSET_NEXT_INDEX_PAGE);
        int childTailPageNumber = buffer.getInt(getFormat().OFFSET_CHILD_TAIL_INDEX_PAGE);

        dataPage.setPrevPageNumber(prevPageNumber);
        dataPage.setNextPageNumber(nextPageNumber);
        dataPage.setChildTailPageNumber(childTailPageNumber);
    }

    /**
     * Returns a new Entry of the correct type for the given data and page type.
     */
    private static Entry newEntry(ByteBuffer buffer, int entryLength, boolean isLeaf) {
        if (isLeaf) {
            return new Entry(buffer, entryLength);
        }
        return new NodeEntry(buffer, entryLength);
    }

    /**
     * Returns an entry buffer containing the relevant data for an entry given the valuePrefix.
     */
    private ByteBuffer getTempEntryBuffer(ByteBuffer indexPage, int entryLen, byte[] valuePrefix, TempBufferHolder tmpEntryBufferH) {
        ByteBuffer tmpEntryBuffer = tmpEntryBufferH.getBuffer(valuePrefix.length + entryLen);

        // combine valuePrefix and rest of entry from indexPage, then prep for
        // reading
        tmpEntryBuffer.put(valuePrefix);
        tmpEntryBuffer.put(indexPage.array(), indexPage.position(), entryLen);
        tmpEntryBuffer.flip();

        return tmpEntryBuffer;
    }

    /**
     * Reads the level of an index page, 0 if the format does not record one.
     *
     * @param buffer the index page
     * @param format format of the database
     * @return the level of the page in the index tree
     */
    private static int readLevel(ByteBuffer buffer, JetFormat format) {
        int levelOffset = format.OFFSET_INDEX_LEVEL;
        return levelOffset >= 0 ? ByteUtil.getUnsignedByte(buffer, levelOffset) : 0;
    }

    /**
     * Determines if the given index page is a leaf or node page.
     */
    private boolean isLeafPage(ByteBuffer buffer) throws IOException {
        byte pageType = buffer.get(0);
        if (pageType == PageTypes.INDEX_LEAF) {
            return true;
        } else if (pageType == PageTypes.INDEX_NODE) {
            return false;
        }
        throw new IOException(withErrorContext("Unexpected page type " + pageType));
    }

    /**
     * Determines the number of {@code null} values for this index from the given row.
     */
    private int countNullValues(Object[] values) {
        if (values == null) {
            return columns.size();
        }

        // annoyingly, the values array could come from different sources, one
        // of which will make it a different size than the other. we need to
        // handle both situations.
        int nullCount = 0;
        for (ColumnDescriptor col : columns) {
            Object value = values[col.getColumnIndex()];
            if (col.isNullValue(value)) {
                nullCount++;
            }
        }

        return nullCount;
    }

    /**
     * Creates the entry bytes for a row of values.
     */
    private byte[] createEntryBytes(Object[] values) throws IOException {
        if (values == null) {
            return null;
        }

        if (entryBuffer == null) {
            entryBuffer = new ByteStream();
        }
        entryBuffer.reset();

        for (ColumnDescriptor col : columns) {

            Object value = values[col.getColumnIndex()];
            if (ColumnImpl.isRawData(value)) {
                // ignore it, we could not parse it
                continue;
            }

            if (value == MIN_VALUE) {
                // null is the "least" value (note the column "ascending" flag is
                // irrelevant here because the entry bytes are _always_ interpreted
                // least to greatest)
                entryBuffer.write(getNullEntryFlag(true));
                continue;
            }
            if (value == MAX_VALUE) {
                // the opposite null is the "greatest" value (note the column
                // "ascending" flag is irrelevant here because the entry bytes are
                // _always_ interpreted least to greatest)
                entryBuffer.write(getNullEntryFlag(false));
                continue;
            }

            col.writeValue(value, entryBuffer);
        }

        return truncateEntryBytes(entryBuffer.toByteArray());
    }

    /**
     * Truncates the given entry bytes if they exceed the maximum key length, replacing the discarded bytes with a digest of them. Access stores long text keys this
     * way, and search keys have to be built the same way to compare against them.
     */
    static byte[] truncateEntryBytes(byte[] entryBytes) {
        if (entryBytes.length <= MAX_KEY_LENGTH) {
            return entryBytes;
        }

        // every discarded byte feeds the digest except the very last one
        int digest = 0;
        for (int i = KEPT_KEY_LENGTH; i < entryBytes.length - 1; ++i) {
            digest = (digest >>> 8 ^ KEY_DIGEST_TABLE[digest & 0xFF] ^ (entryBytes[i] & 0xFF)) & 0xFFFF;
        }

        byte[] truncated = ByteUtil.copyOf(entryBytes, MAX_KEY_LENGTH);
        truncated[KEPT_KEY_LENGTH] = (byte) (digest >>> 8);
        truncated[KEPT_KEY_LENGTH + 1] = (byte) digest;

        return truncated;
    }

    /**
     * Builds the transition table for the truncated key digest. Byte swapping the digest register turns the transition into the MSB-first CRC-16 step for
     * KEY_DIGEST_POLY, so the table is that step with the register left in on-disk byte order.
     */
    private static int[] createKeyDigestTable() {
        int[] table = new int[256];
        for (int i = 0; i < table.length; ++i) {
            int reg = i << 8;
            for (int j = 0; j < 8; ++j) {
                reg = (reg << 1 & 0xFFFF) ^ ((reg & 0x8000) != 0 ? KEY_DIGEST_POLY : 0);
            }
            table[i] = (reg & 0xFF) << 8 | reg >>> 8;
        }
        return table;
    }

    /**
     * Finds the data page for the given entry.
     */
    DataPage findDataPage(Entry entry) throws IOException {
        return pageCache.findCacheDataPage(entry);
    }

    /**
     * Gets the data page for the pageNumber.
     */
    DataPage getDataPage(int pageNumber) throws IOException {
        return pageCache.getCacheDataPage(pageNumber);
    }

    /**
     * Flips the first bit in the byte at the given index.
     */
    private static byte[] flipFirstBitInByte(byte[] value, int index) {
        value[index] = (byte) (value[index] ^ 0x80);

        return value;
    }

    /**
     * Flips all the bits in the byte array.
     */
    private static byte[] flipBytes(byte[] value) {
        return flipBytes(value, 0, value.length);
    }

    /**
     * Flips the bits in the specified bytes in the byte array.
     */
    static byte[] flipBytes(byte[] value, int offset, int length) {
        for (int i = offset; i < offset + length; ++i) {
            value[i] = (byte) ~value[i];
        }
        return value;
    }

    /**
     * Writes the value of the given column type to a byte array and returns it.
     */
    private static byte[] encodeNumberColumnValue(Object value, ColumnImpl column) throws IOException {
        // always write in big endian order
        return column.write(value, 0, ENTRY_BYTE_ORDER).array();
    }

    /**
     * Writes a binary value using the general binary entry encoding rules.
     */
    private static void writeGeneralBinaryEntry(byte[] valueBytes, boolean isAsc, ByteStream bout) {
        int dataLen = valueBytes.length;
        int extraLen = (dataLen + 7) / 8;
        int entryLen = (dataLen + extraLen + 8) / 9 * 9;

        // reserve space for the full entry
        bout.ensureNewCapacity(entryLen);

        // binary data is written in 8 byte segments with a trailing length byte.
        // The length byte is the amount of valid bytes in the segment (where 9
        // indicates that there is more data _after_ this segment).
        byte[] partialEntryBytes = new byte[9];

        // bit twiddling rules:
        // - isAsc => nothing
        // - !isAsc => flipBytes, _but keep intermediate 09 unflipped_!

        // first, write any intermediate segements
        int segmentLen = dataLen;
        int pos = 0;
        while (segmentLen > 8) {

            System.arraycopy(valueBytes, pos, partialEntryBytes, 0, 8);
            if (!isAsc) {
                // note, we do _not_ flip the length byte for intermediate segments
                flipBytes(partialEntryBytes, 0, 8);
            }

            // we are writing intermediate segments (there is more data after this
            // segment), so the length is always 9.
            partialEntryBytes[8] = (byte) 9;

            pos += 8;
            segmentLen -= 8;

            bout.write(partialEntryBytes);
        }

        // write the last segment (with slightly different rules)
        if (segmentLen > 0) {

            System.arraycopy(valueBytes, pos, partialEntryBytes, 0, segmentLen);

            // clear out an intermediate bytes between the real data and the final
            // length byte
            for (int i = segmentLen; i < 8; ++i) {
                partialEntryBytes[i] = 0;
            }

            partialEntryBytes[8] = (byte) segmentLen;

            if (!isAsc) {
                // note, we _do_ flip the last length byte
                flipBytes(partialEntryBytes, 0, 9);
            }

            bout.write(partialEntryBytes);
        }
    }

    /**
     * Creates one of the special index entries.
     */
    private static Entry createSpecialEntry(RowIdImpl rowId) {
        return new Entry(null, rowId);
    }

    /**
     * Constructs the appropriate {@link ColumnDescriptor} for the given column and index flags.
     * <p>
     * The descriptor is responsible for encoding a single column value into the byte sequence that forms part of an
     * index entry. The concrete subclass is chosen based on the column's data type and, for text columns, on the
     * column's {@link ColumnImpl.SortOrder collating sort order}.
     * <p>
     * <strong>Text column dispatch:</strong>
     * <table border="1" summary="sort order to descriptor mapping">
     *   <tr><th>SortOrder</th><th>LCID</th><th>Version</th><th>Descriptor</th><th>Access versions</th></tr>
     *   <tr><td>{@link ColumnImpl#GENERAL_SORT_ORDER}</td><td>1033</td><td>1</td>
     *       <td>{@link GenTextColumnDescriptor}</td><td>Access 2010+</td></tr>
     *   <tr><td>{@link ColumnImpl#GENERAL_LEGACY_SORT_ORDER}</td><td>1033</td><td>0</td>
     *       <td>{@link GenLegTextColumnDescriptor}</td><td>Access 2000–2007</td></tr>
     *   <tr><td>{@link ColumnImpl#GENERAL_97_SORT_ORDER}</td><td>1033</td><td>-1</td>
     *       <td>{@link Gen97TextColumnDescriptor}</td><td>Access 97</td></tr>
     *   <tr><td>{@link ColumnImpl#RUSSIAN_SORT_ORDER}</td><td>1049</td><td>0</td>
     *       <td>{@link RussianTextColumnDescriptor}</td><td>any (Russian/Cyrillic collation)</td></tr>
     *   <tr><td>{@link ColumnImpl#TURKISH_SORT_ORDER}</td><td>1055</td><td>0</td>
     *       <td>{@link TurkishTextColumnDescriptor}</td><td>any (Turkish collation)</td></tr>
     *   <tr><td>{@link ColumnImpl#UKRAINIAN_SORT_ORDER}</td><td>1058</td><td>0</td>
     *       <td>{@link UkrainianTextColumnDescriptor}</td><td>any (Ukrainian/Cyrillic collation)</td></tr>
     *   <tr><td>any other (e.g. Arabic 1025, Greek 1032)</td><td>–</td><td>–</td>
     *       <td>{@link ReadOnlyColumnDescriptor}</td><td>index write-disabled</td></tr>
     * </table>
     * <p>
     * If the sort order is not recognised, {@link #setUnsupportedReason} is called and a
     * {@link ReadOnlyColumnDescriptor} is returned; the index becomes read-only for the lifetime of this
     * {@code IndexData} instance.
     * <p>
     * To add support for a new sort order (e.g. Turkish / LCID 1055):
     * <ol>
     *   <li>Add a public constant to {@link ColumnImpl} (e.g. {@code TURKISH_SORT_ORDER}).</li>
     *   <li>Implement a new {@link ColumnDescriptor} subclass that encodes text values using MS Access's
     *       proprietary byte format for that locale (see {@link GeneralLegacyIndexCodes} as a reference).</li>
     *   <li>Add a corresponding {@code else if} branch in this method.</li>
     * </ol>
     *
     * @param col   the table column for which to create the descriptor
     * @param flags raw index column flags (e.g. {@link #ASCENDING_COLUMN_FLAG})
     * @return a {@link ColumnDescriptor} that can encode values of the given column for index entries
     */
    private ColumnDescriptor newColumnDescriptor(ColumnImpl col, byte flags) {
        switch (col.getType()) {
            case TEXT:
            case MEMO:
                ColumnImpl.SortOrder sortOrder = col.getTextSortOrder();
                if (ColumnImpl.GENERAL_SORT_ORDER.equals(sortOrder)) {
                    return new GenTextColumnDescriptor(col, flags);
                } else if (ColumnImpl.GENERAL_LEGACY_SORT_ORDER.equals(sortOrder)) {
                    return new GenLegTextColumnDescriptor(col, flags);
                } else if (ColumnImpl.GENERAL_97_SORT_ORDER.equals(sortOrder)) {
                    return new Gen97TextColumnDescriptor(col, flags);
                } else if (ColumnImpl.RUSSIAN_SORT_ORDER.equals(sortOrder)) {
                    return new RussianTextColumnDescriptor(col, flags);
                } else if (ColumnImpl.TURKISH_SORT_ORDER.equals(sortOrder)) {
                    return new TurkishTextColumnDescriptor(col, flags);
                } else if (ColumnImpl.UKRAINIAN_SORT_ORDER.equals(sortOrder)) {
                    return new UkrainianTextColumnDescriptor(col, flags);
                }
                // unsupported sort order
                if (col.getTable().getDatabase().isWriteBrokenIndex()) {
                    // write using the general legacy sort order so the db can be created with the necessary
                    // structure and later fixed via "compact and repair" in MS Access; the index is marked broken so
                    // it is not used for lookups
                    setUnsupportedReason("unsupported collating sort order " + sortOrder + " for text index", IndexStatus.BROKEN_WRITE, col);
                    return new GenLegTextColumnDescriptor(col, flags);
                }
                setUnsupportedReason("unsupported collating sort order " + sortOrder + " for text index", IndexStatus.READ_ONLY, col);
                return new ReadOnlyColumnDescriptor(col, flags);
            case INT:
            case LONG:
            case MONEY:
            case COMPLEX_TYPE:
            case BIG_INT:
                return new IntegerColumnDescriptor(col, flags);
            case FLOAT:
            case DOUBLE:
            case SHORT_DATE_TIME:
                return new FloatingPointColumnDescriptor(col, flags);
            case NUMERIC:
                return col.getFormat().LEGACY_NUMERIC_INDEXES ? new LegacyFixedPointColumnDescriptor(col, flags) : new FixedPointColumnDescriptor(col, flags);
            case BYTE:
                return new ByteColumnDescriptor(col, flags);
            case BOOLEAN:
                return new BooleanColumnDescriptor(col, flags);
            case GUID:
                return new GuidColumnDescriptor(col, flags);
            case BINARY:
                return new BinaryColumnDescriptor(col, flags);
            case EXT_DATE_TIME:
                return new ExtDateColumnDescriptor(col, flags);

            default:
                // we can't modify this index at this point in time
                setUnsupportedReason("unsupported data type " + col.getType() + " for index", IndexStatus.READ_ONLY, col);
                return new ReadOnlyColumnDescriptor(col, flags);
        }
    }

    /**
     * Returns the maximum amount of entry data which can be encoded on any index page.
     */
    private static int calcMaxPageEntrySize(JetFormat format) {
        // the max data we can fit on a page is the min of the space on the page
        // vs the number of bytes which can be encoded in the entry mask
        int pageDataSize = format.PAGE_SIZE - (format.OFFSET_INDEX_ENTRY_MASK + format.SIZE_INDEX_ENTRY_MASK);
        int entryMaskSize = format.SIZE_INDEX_ENTRY_MASK * 8;
        return Math.min(pageDataSize, entryMaskSize);
    }

    String withErrorContext(String msg) {
        return withErrorContext(msg, getTable().getDatabase(), getTable().getName(), getName());
    }

    private static String withErrorContext(String msg, DatabaseImpl db, String tableName, String idxName) {
        return msg + " (Db=" + db.getName() + ";Table=" + tableName + ";Index=" + idxName + ")";
    }

    /**
     * Encodes column values into the byte sequences that make up an index entry.
     * <p>
     * Each participating column in an index contributes one segment to the overall entry bytes.  The segment is
     * written by {@link #writeValue}, which handles {@code null} uniformly and delegates non-null values to the
     * type-specific {@link #writeNonNullValue} implementation.
     * <p>
     * <strong>Byte ordering invariant:</strong> the byte sequences produced must be order-preserving with respect
     * to a simple unsigned byte-by-byte comparison (big-endian).  For <em>descending</em> columns
     * ({@link #isAscending()} returns {@code false}) the caller is expected to flip all bytes by XOR 0xFF after
     * the segment has been written, so that ascending byte comparison still yields descending logical order.
     * Subclasses must therefore write bytes as if the column were ascending; the flip is applied externally.
     * <p>
     * Concrete subclasses exist for every supported data type and text sort order; see
     * {@link IndexData#newColumnDescriptor} for the dispatch logic.
     */
    public abstract static class ColumnDescriptor implements Index.Column {
        private final ColumnImpl column;
        private final byte       flags;

        private ColumnDescriptor(ColumnImpl column, byte flags) {
            this.column = column;
            this.flags = flags;
        }

        @Override
        public ColumnImpl getColumn() {
            return column;
        }

        public byte getFlags() {
            return flags;
        }

        @Override
        public boolean isAscending() {
            return (getFlags() & ASCENDING_COLUMN_FLAG) != 0;
        }

        @Override
        public int getColumnIndex() {
            return getColumn().getColumnIndex();
        }

        @Override
        public String getName() {
            return getColumn().getName();
        }

        protected boolean isNullValue(Object value) {
            return value == null;
        }

        /**
         * Encodes {@code value} into the output stream as one index column segment.
         * <p>
         * If {@code value} is {@code null} a single null-flag byte is written (direction-sensitive). Otherwise, a
         * start-flag byte is written first, followed by the type-specific encoding produced by
         * {@link #writeNonNullValue}.
         *
         * @param value the column value to encode (may be {@code null})
         * @param bout  the output stream that receives the encoded bytes
         * @throws IOException if an I/O error occurs while writing
         */
        protected final void writeValue(Object value, ByteStream bout) throws IOException {
            if (isNullValue(value)) {
                // write null value
                bout.write(getNullEntryFlag(isAscending()));
                return;
            }

            // write the start flag
            bout.write(getStartEntryFlag(isAscending()));
            // write the rest of the value
            writeNonNullValue(value, bout);
        }

        /**
         * Encodes a non-{@code null} column value into the output stream.
         * <p>
         * Implementations must produce a byte sequence that is order-preserving under unsigned byte-by-byte
         * comparison in ascending order.  The leading start-flag and any null handling are already taken care of
         * by {@link #writeValue}; this method only needs to write the value payload.
         * <p>
         * For text columns the encoding must match the MS Access proprietary collation byte format exactly so that
         * entries written by Jackcess and entries written by Access are mutually compatible. Using a standard JVM
         * {@link java.text.Collator} key ({@code CollationKey.toByteArray()}) is <em>not</em> compatible with this
         * format.
         *
         * @param value the column value to encode; guaranteed non-{@code null} by {@link #writeValue}
         * @param bout  the output stream that receives the encoded bytes
         * @throws IOException if an I/O error occurs while writing
         */
        protected abstract void writeNonNullValue(Object value, ByteStream bout) throws IOException;

        @Override
        public String toString() {
            return ToStringBuilder.builder(this).append("column", getColumn()).append("flags", getFlags() + " " + (isAscending() ? "(ASC)" : "(DSC)")).toString();
        }
    }

    /**
     * ColumnDescriptor for integer based columns.
     */
    private static final class IntegerColumnDescriptor extends ColumnDescriptor {
        private IntegerColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            byte[] valueBytes = encodeNumberColumnValue(value, getColumn());

            // bit twiddling rules:
            // - isAsc => flipFirstBit
            // - !isAsc => flipFirstBit, flipBytes

            flipFirstBitInByte(valueBytes, 0);
            if (!isAscending()) {
                flipBytes(valueBytes);
            }

            bout.write(valueBytes);
        }
    }

    /**
     * ColumnDescriptor for floating point based columns.
     */
    private static final class FloatingPointColumnDescriptor extends ColumnDescriptor {
        private FloatingPointColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            byte[] valueBytes = encodeNumberColumnValue(value, getColumn());

            // determine if the number is negative by testing if the first bit is
            // set
            boolean isNegative = (valueBytes[0] & 0x80) != 0;

            // bit twiddling rules:
            // isAsc && !isNeg => flipFirstBit
            // isAsc && isNeg => flipBytes
            // !isAsc && !isNeg => flipFirstBit, flipBytes
            // !isAsc && isNeg => nothing

            if (!isNegative) {
                flipFirstBitInByte(valueBytes, 0);
            }
            if (isNegative == isAscending()) {
                flipBytes(valueBytes);
            }

            bout.write(valueBytes);
        }
    }

    /**
     * ColumnDescriptor for fixed point based columns (legacy sort order).
     */
    private static class LegacyFixedPointColumnDescriptor extends ColumnDescriptor {
        private LegacyFixedPointColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        protected void handleNegationAndOrder(boolean isNegative, byte[] valueBytes) {
            if (isNegative == isAscending()) {
                flipBytes(valueBytes);
            }

            // reverse the sign byte (after any previous byte flipping)
            valueBytes[0] = isNegative ? (byte) 0x00 : (byte) 0xFF;
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            byte[] valueBytes = encodeNumberColumnValue(value, getColumn());

            // determine if the number is negative by testing if the first bit is
            // set
            boolean isNegative = (valueBytes[0] & 0x80) != 0;

            // bit twiddling rules:
            // isAsc && !isNeg => setReverseSignByte => FF 00 00 ...
            // isAsc && isNeg => flipBytes, setReverseSignByte => 00 FF FF ...
            // !isAsc && !isNeg => flipBytes, setReverseSignByte => FF FF FF ...
            // !isAsc && isNeg => setReverseSignByte => 00 00 00 ...

            // v2007 bit twiddling rules (old ordering was a bug, MS kb 837148):
            // isAsc && !isNeg => setSignByte 0xFF => FF 00 00 ...
            // isAsc && isNeg => setSignByte 0xFF, flipBytes => 00 FF FF ...
            // !isAsc && !isNeg => setSignByte 0xFF => FF 00 00 ...
            // !isAsc && isNeg => setSignByte 0xFF, flipBytes => 00 FF FF ...
            handleNegationAndOrder(isNegative, valueBytes);

            bout.write(valueBytes);
        }
    }

    /**
     * ColumnDescriptor for new-style fixed point based columns.
     */
    private static final class FixedPointColumnDescriptor extends LegacyFixedPointColumnDescriptor {
        private FixedPointColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void handleNegationAndOrder(boolean isNegative, byte[] valueBytes) {
            // see notes above in FixedPointColumnDescriptor for bit twiddling rules

            // reverse the sign byte (before any byte flipping)
            valueBytes[0] = (byte) 0xFF;

            if (isNegative == isAscending()) {
                flipBytes(valueBytes);
            }
        }
    }

    /**
     * ColumnDescriptor for byte based columns.
     */
    private static final class ByteColumnDescriptor extends ColumnDescriptor {
        private ByteColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            byte[] valueBytes = encodeNumberColumnValue(value, getColumn());

            // bit twiddling rules:
            // - isAsc => nothing
            // - !isAsc => flipBytes
            if (!isAscending()) {
                flipBytes(valueBytes);
            }

            bout.write(valueBytes);
        }
    }

    /**
     * ColumnDescriptor for boolean columns.
     */
    private static final class BooleanColumnDescriptor extends ColumnDescriptor {
        private BooleanColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected boolean isNullValue(Object value) {
            // null values are handled as booleans
            return false;
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) {
            boolean boolValue = ColumnImpl.toBooleanValue(value);
            byte encodedValue;
            if (boolValue) {
                encodedValue = isAscending() ? ASC_BOOLEAN_TRUE : DESC_BOOLEAN_TRUE;
            } else {
                encodedValue = isAscending() ? ASC_BOOLEAN_FALSE : DESC_BOOLEAN_FALSE;
            }
            bout.write(encodedValue);
        }
    }

    /**
     * {@link ColumnDescriptor} for text columns using the <em>General Legacy</em> sort order
     * (Access 2000–2007; LCID 1033, version 0).
     * <p>
     * Encoding is delegated to {@link GeneralLegacyIndexCodes}, which uses pre-computed per-character byte tables
     * loaded from resource files to produce the MS Access proprietary collation key format.
     *
     * @see ColumnImpl#GENERAL_LEGACY_SORT_ORDER
     * @see GeneralLegacyIndexCodes
     */
    private static final class GenLegTextColumnDescriptor extends ColumnDescriptor {
        private GenLegTextColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            GeneralLegacyIndexCodes.GEN_LEG_INSTANCE.writeNonNullIndexTextValue(value, bout, isAscending());
        }
    }

    /**
     * {@link ColumnDescriptor} for text columns using the <em>General</em> sort order
     * (Access 2010+; LCID 1033, version 1).
     * <p>
     * Encoding is delegated to {@link GeneralIndexCodes}, which extends {@link GeneralLegacyIndexCodes} with an
     * updated character table for the Unicode 5.2+ additions introduced in Access 2010.
     *
     * @see ColumnImpl#GENERAL_SORT_ORDER
     * @see GeneralIndexCodes
     */
    private static final class GenTextColumnDescriptor extends ColumnDescriptor {
        private GenTextColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            GeneralIndexCodes.GEN_INSTANCE.writeNonNullIndexTextValue(value, bout, isAscending());
        }
    }

    /**
     * {@link ColumnDescriptor} for text columns using the <em>General 97</em> sort order
     * (Access 97; LCID 1033, version −1).
     * <p>
     * Encoding is delegated to {@link General97IndexCodes}.
     *
     * @see ColumnImpl#GENERAL_97_SORT_ORDER
     * @see General97IndexCodes
     */
    private static final class Gen97TextColumnDescriptor extends ColumnDescriptor {
        private Gen97TextColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            General97IndexCodes.GEN_97_INSTANCE.writeNonNullIndexTextValue(value, bout, isAscending());
        }
    }

    /**
     * {@link ColumnDescriptor} for text columns using the Turkish sort order (LCID 1055, version 0).
     * <p>
     * <strong>Implementation note – structural compatibility over semantic accuracy:</strong><br>
     * MS Access stores index entries in a proprietary, order-preserving byte format that is specific to each
     * collation. The exact byte tables for the Turkish collation have not yet been reverse-engineered.
     * Using a standard JVM {@link java.text.Collator} key ({@code CollationKey.toByteArray()}) is
     * <em>not</em> an option: the ICU/CLDR sort-key format is fundamentally different from the MS Access
     * format, and index pages written with JVM keys would be unreadable by MS Access (corrupted index).
     * <p>
     * As a pragmatic interim solution this descriptor delegates to
     * {@link GeneralLegacyIndexCodes#GEN_LEG_INSTANCE}, which produces structurally valid MS Access index
     * bytes. The trade-off:
     * <ul>
     *   <li><b>Pro:</b> index pages are structurally correct and can be read by MS Access without errors.
     *       A subsequent "Compact &amp; Repair" in MS Access will rebuild the index with proper Turkish
     *       collation weights.</li>
     *   <li><b>Con:</b> Turkish-specific collation rules (e.g. the dotted/dotless-i distinction:
     *       {@code i} / {@code ı}, {@code İ} / {@code I}) are not honoured in the written index.
     *       Index-based ORDER BY and range queries on Turkish text may therefore return results in
     *       General-Legacy rather than Turkish order.</li>
     * </ul>
     * <p>
     * Once the Turkish byte tables are available, this class should be replaced by a dedicated
     * {@code TurkishIndexCodes} implementation that encodes entries with full Turkish collation semantics,
     * analogous to {@link GeneralLegacyIndexCodes} for the General sort order.
     *
     * @see ColumnImpl#TURKISH_SORT_ORDER
     * @see GeneralLegacyIndexCodes
     * @see <a href="https://github.com/spannm/ucanaccess/issues/35">UCanAccess issue #35</a>
     */
    private static final class TurkishTextColumnDescriptor extends ColumnDescriptor {
        private TurkishTextColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            // Delegate to General-Legacy encoding to produce structurally valid MS Access index bytes.
            // Turkish-specific collation weights (dotted/dotless-i etc.) are not yet supported.
            // See class-level Javadoc for details and the path to a full implementation.
            GeneralLegacyIndexCodes.GEN_LEG_INSTANCE.writeNonNullIndexTextValue(value, bout, isAscending());
        }
    }

    /**
     * {@link ColumnDescriptor} for text columns using the Russian/Cyrillic sort order (LCID 1049, version 0).
     * <p>
     * <strong>Implementation note – structural compatibility over semantic accuracy:</strong><br>
     * MS Access stores index entries in a proprietary, order-preserving byte format that is specific to each
     * collation. The exact byte tables for the Russian collation have not yet been reverse-engineered.
     * Using a standard JVM {@link java.text.Collator} key ({@code CollationKey.toByteArray()}) is
     * <em>not</em> an option: the ICU/CLDR sort-key format is fundamentally different from the MS Access
     * format, and index pages written with JVM keys would be unreadable by MS Access (corrupted index).
     * <p>
     * As a pragmatic interim solution this descriptor delegates to
     * {@link GeneralLegacyIndexCodes#GEN_LEG_INSTANCE}, which produces structurally valid MS Access index
     * bytes. The trade-off:
     * <ul>
     *   <li><b>Pro:</b> index pages are structurally correct and can be read by MS Access without errors.
     *       A subsequent "Compact &amp; Repair" in MS Access will rebuild the index with proper Russian
     *       collation weights.</li>
     *   <li><b>Con:</b> Russian/Cyrillic-specific collation rules are not honoured in the written index.
     *       Index-based ORDER BY and range queries on Russian text may therefore return results in
     *       General-Legacy rather than Russian order.</li>
     * </ul>
     * <p>
     * Once the Russian byte tables are available, this class should be replaced by a dedicated
     * {@code RussianIndexCodes} implementation that encodes entries with full Russian collation semantics,
     * analogous to {@link GeneralLegacyIndexCodes} for the General sort order.
     *
     * @see ColumnImpl#RUSSIAN_SORT_ORDER
     * @see GeneralLegacyIndexCodes
     */
    private static final class RussianTextColumnDescriptor extends ColumnDescriptor {
        private RussianTextColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            // Delegate to General-Legacy encoding to produce structurally valid MS Access index bytes.
            // Russian/Cyrillic-specific collation weights are not yet supported.
            // See class-level Javadoc for details and the path to a full implementation.
            GeneralLegacyIndexCodes.GEN_LEG_INSTANCE.writeNonNullIndexTextValue(value, bout, isAscending());
        }
    }

    /**
     * {@link ColumnDescriptor} for text columns using the Ukrainian/Cyrillic sort order (LCID 1058, version 0).
     * <p>
     * <strong>Implementation note – structural compatibility over semantic accuracy:</strong><br>
     * MS Access stores index entries in a proprietary, order-preserving byte format that is specific to each
     * collation. The exact byte tables for the Ukrainian collation have not yet been reverse-engineered.
     * Using a standard JVM {@link java.text.Collator} key ({@code CollationKey.toByteArray()}) is
     * <em>not</em> an option: the ICU/CLDR sort-key format is fundamentally different from the MS Access
     * format, and index pages written with JVM keys would be unreadable by MS Access (corrupted index).
     * <p>
     * As a pragmatic interim solution this descriptor delegates to
     * {@link GeneralLegacyIndexCodes#GEN_LEG_INSTANCE}, which produces structurally valid MS Access index
     * bytes. The trade-off:
     * <ul>
     *   <li><b>Pro:</b> index pages are structurally correct and can be read by MS Access without errors.
     *       A subsequent "Compact &amp; Repair" in MS Access will rebuild the index with proper Ukrainian
     *       collation weights.</li>
     *   <li><b>Con:</b> Ukrainian/Cyrillic-specific collation rules are not honoured in the written index.
     *       Index-based ORDER BY and range queries on Ukrainian text may therefore return results in
     *       General-Legacy rather than Ukrainian order.</li>
     * </ul>
     * <p>
     * Once the Ukrainian byte tables are available, this class should be replaced by a dedicated
     * {@code UkrainianIndexCodes} implementation that encodes entries with full Ukrainian collation semantics,
     * analogous to {@link GeneralLegacyIndexCodes} for the General sort order.
     *
     * @see ColumnImpl#UKRAINIAN_SORT_ORDER
     * @see GeneralLegacyIndexCodes
     */
    private static final class UkrainianTextColumnDescriptor extends ColumnDescriptor {
        private UkrainianTextColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            // Delegate to General-Legacy encoding to produce structurally valid MS Access index bytes.
            // Ukrainian/Cyrillic-specific collation weights are not yet supported.
            // See class-level Javadoc for details and the path to a full implementation.
            GeneralLegacyIndexCodes.GEN_LEG_INSTANCE.writeNonNullIndexTextValue(value, bout, isAscending());
        }
    }

    /**
     * ColumnDescriptor for guid columns.
     */
    private static final class GuidColumnDescriptor extends ColumnDescriptor {
        private GuidColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            writeGeneralBinaryEntry(encodeNumberColumnValue(value, getColumn()), isAscending(), bout);
        }
    }

    /**
     * ColumnDescriptor for BINARY columns.
     */
    private static final class BinaryColumnDescriptor extends ColumnDescriptor {
        private BinaryColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            writeGeneralBinaryEntry(ColumnImpl.toByteArray(value), isAscending(), bout);
        }
    }

    /**
     * ColumnDescriptor for extended date/time based columns.
     */
    private static final class ExtDateColumnDescriptor extends ColumnDescriptor {
        private ExtDateColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) throws IOException {
            byte[] valueBytes = encodeNumberColumnValue(value, getColumn());

            // entry (which is 42 bytes of data) is encoded in blocks of 8 bytes
            // separated by '\t' char

            // note that for desc, all bytes are flipped _except_ separator char
            byte[] trailer = ASC_EXT_DATE_TRAILER;
            if (!isAscending()) {
                flipBytes(valueBytes);
                trailer = DESC_EXT_DATE_TRAILER;
            }

            // first 5 blocks are all value data
            int valIdx = 0;
            for (int i = 0; i < 5; ++i) {
                bout.write(valueBytes, valIdx, 8);
                bout.write((byte) 0x09);
                valIdx += 8;
            }

            // last two data bytes and then the trailer
            bout.write(valueBytes, valIdx, 2);
            bout.write(trailer);
        }
    }

    /**
     * Sentinel {@link ColumnDescriptor} used when Jackcess cannot encode values for a particular column in an index.
     * <p>
     * An instance of this class is installed by {@link #newColumnDescriptor} whenever a TEXT/MEMO column has an
     * unrecognised collating sort order (e.g. Turkish / LCID 1055) or when a data type has no supported index
     * encoding.  Reading the index continues to work normally; any attempt to <em>write</em> throws
     * {@link UnsupportedOperationException}.
     * <p>
     * The containing {@code IndexData}'s {@link #unsupportedReason} field is always set before this descriptor is
     * created, so the exception message will include the specific reason and the database/table/index context.
     */
    private final class ReadOnlyColumnDescriptor extends ColumnDescriptor {
        private ReadOnlyColumnDescriptor(ColumnImpl column, byte flags) {
            super(column, flags);
        }

        @Override
        protected void writeNonNullValue(Object value, ByteStream bout) {
            throw new UnsupportedOperationException("Cannot write indexes of this type due to " + unsupportedReason);
        }
    }

    /**
     * A single leaf entry in an index (points to a single row)
     */
    public static class Entry implements Comparable<Entry> {
        /** page/row on which this row is stored */
        private final RowIdImpl rowId;
        /** the entry value */
        private final byte[]    entryBytes;
        /** comparable type for the entry */
        private final EntryType type;

        /**
         * Create a new entry
         *
         * @param entryBytes encoded bytes for this index entry
         * @param rowId rowId in which the row is stored
         * @param type the type of the entry
         */
        private Entry(byte[] entryBytes, RowIdImpl rowId, EntryType type) {
            this.rowId = rowId;
            this.entryBytes = entryBytes;
            this.type = type;
        }

        /**
         * Create a new entry
         *
         * @param entryBytes encoded bytes for this index entry
         * @param rowId rowId in which the row is stored
         */
        private Entry(byte[] entryBytes, RowIdImpl rowId) {
            this(entryBytes, rowId, determineEntryType(entryBytes, rowId));
        }

        /**
         * Returns the EntryType based on the given entry info.
         */
        private static EntryType determineEntryType(byte[] entryBytes, RowIdImpl rowId) {
            if (entryBytes != null) {
                if (rowId.getType() == RowIdImpl.Type.NORMAL) {
                    return EntryType.NORMAL;
                }
                return rowId.getType() == RowIdImpl.Type.ALWAYS_FIRST ? EntryType.FIRST_VALID : EntryType.LAST_VALID;
            } else if (!rowId.isValid()) {
                // this is a "special" entry (first/last)
                return rowId.getType() == RowIdImpl.Type.ALWAYS_FIRST ? EntryType.ALWAYS_FIRST : EntryType.ALWAYS_LAST;
            }
            throw new IllegalArgumentException("Values was null for valid entry");
        }

        /**
         * Read an existing entry in from a buffer
         */
        private Entry(ByteBuffer buffer, int entryLen) {
            this(buffer, entryLen, 0);
        }

        /**
         * Read an existing entry in from a buffer
         */
        private Entry(ByteBuffer buffer, int entryLen, int extraTrailingLen) {
            // we need 4 trailing bytes for the rowId, plus whatever the caller
            // wants
            int colEntryLen = entryLen - (4 + extraTrailingLen);

            // read the entry bytes
            entryBytes = ByteUtil.getBytes(buffer, colEntryLen);

            // read the rowId
            int page = ByteUtil.get3ByteInt(buffer, ENTRY_BYTE_ORDER);
            int row = ByteUtil.getUnsignedByte(buffer);

            rowId = new RowIdImpl(page, row);
            type = EntryType.NORMAL;
        }

        public RowIdImpl getRowId() {
            return rowId;
        }

        public EntryType getType() {
            return type;
        }

        public Integer getSubPageNumber() {
            throw new UnsupportedOperationException();
        }

        public boolean isLeafEntry() {
            return true;
        }

        public boolean isValid() {
            return entryBytes != null;
        }

        protected final byte[] getEntryBytes() {
            return entryBytes;
        }

        /**
         * Size of this entry in the db.
         */
        protected int size() {
            // need 4 trailing bytes for the rowId
            return entryBytes.length + 4;
        }

        /**
         * Write this entry into a buffer
         */
        protected void write(ByteBuffer buffer, byte[] prefix) {
            if (prefix.length <= entryBytes.length) {

                // write entry bytes, not including prefix
                buffer.put(entryBytes, prefix.length, entryBytes.length - prefix.length);
                ByteUtil.put3ByteInt(buffer, getRowId().getPageNumber(), ENTRY_BYTE_ORDER);

            } else if (prefix.length <= entryBytes.length + 3) {

                // the prefix includes part of the page number, write to temp buffer
                // and copy last bytes to output buffer
                ByteBuffer tmp = ByteBuffer.allocate(3);
                ByteUtil.put3ByteInt(tmp, getRowId().getPageNumber(), ENTRY_BYTE_ORDER);
                tmp.flip();
                tmp.position(prefix.length - entryBytes.length);
                buffer.put(tmp);

            } else {

                // since the row number would never be the same if the page number is
                // the same, nothing past the page number should ever be included in
                // the prefix. this branch is unreachable in practice: the prefix is
                // derived solely from entryBytes (see IndexPageCache.findCommonPrefix),
                // never from the rowId bytes, so prefix.length can never exceed
                // entryBytes.length (this holds even for single-entry pages, where the
                // prefix is computed from an entry and itself).
                throw new IllegalStateException("prefix should never be this long");
            }

            buffer.put((byte) getRowId().getRowNumber());
        }

        protected final ToStringBuilder entryBytesToStringBuilder(ToStringBuilder sb) {
            if (isValid()) {
                sb.append("bytes", entryBytes);
            }
            return sb;
        }

        @Override
        public String toString() {
            return entryBytesToStringBuilder(ToStringBuilder.valueBuilder(this).append("rowId", rowId)).toString();
        }

        @Override
        public int hashCode() {
            return rowId.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o != null && getClass() == o.getClass() && compareTo((Entry) o) == 0);
        }

        /**
         * Returns {@code true} iff the entryBytes are equal between this Entry and the given Entry.
         *
         * @return {@code true} iff the entryBytes are equal between this Entry and the given Entry
         */
        public boolean equalsEntryBytes(Entry o) {
            return BYTE_CODE_COMPARATOR.compare(entryBytes, o.entryBytes) == 0;
        }

        @Override
        public int compareTo(Entry other) {
            if (this == other) {  // NOPMD CompareObjectsWithEquals - self-reference fast path in compareTo
                return 0;
            }

            if (isValid() && other.isValid()) {

                // comparing two valid entries. first, compare by actual byte values
                int entryCmp = BYTE_CODE_COMPARATOR.compare(entryBytes, other.entryBytes);
                if (entryCmp != 0) {
                    return entryCmp;
                }

            } else {

                // if the entries are of mixed validity (or both invalid), we defer
                // next to the EntryType
                int typeCmp = type.compareTo(other.type);
                if (typeCmp != 0) {
                    return typeCmp;
                }
            }

            // at this point we let the RowId decide the final result
            return rowId.compareTo(other.getRowId());
        }

        /**
         * Returns a copy of this entry as a node Entry with the given subPageNumber.
         */
        protected Entry asNodeEntry(Integer subPageNumber) {
            return new NodeEntry(entryBytes, rowId, type, subPageNumber);
        }

    }

    /**
     * A single node entry in an index (points to a sub-page in the index)
     */
    private static final class NodeEntry extends Entry {

        /** index page number of the page to which this node entry refers */
        private final Integer subPageNumber;

        /**
         * Create a new node entry
         *
         * @param entryBytes encoded bytes for this index entry
         * @param rowId rowId in which the row is stored
         * @param type the type of the entry
         * @param subPageNumber the sub-page to which this node entry refers
         */
        private NodeEntry(byte[] entryBytes, RowIdImpl rowId, EntryType type, Integer subPageNumber) {
            super(entryBytes, rowId, type);
            this.subPageNumber = subPageNumber;
        }

        /**
         * Read an existing node entry in from a buffer
         */
        private NodeEntry(ByteBuffer buffer, int entryLen) {
            // we need 4 trailing bytes for the sub-page number
            super(buffer, entryLen, 4);

            subPageNumber = ByteUtil.getInt(buffer, ENTRY_BYTE_ORDER);
        }

        @Override
        public Integer getSubPageNumber() {
            return subPageNumber;
        }

        @Override
        public boolean isLeafEntry() {
            return false;
        }

        @Override
        protected int size() {
            // need 4 trailing bytes for the sub-page number
            return super.size() + 4;
        }

        @Override
        protected void write(ByteBuffer buffer, byte[] prefix) {
            super.write(buffer, prefix);
            ByteUtil.putInt(buffer, subPageNumber, ENTRY_BYTE_ORDER);
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o != null && getClass() == o.getClass() && compareTo((Entry) o) == 0 && getSubPageNumber().equals(((Entry) o).getSubPageNumber()));
        }

        @Override
        public int hashCode() {
            int hashCode = super.hashCode();
            if (isValid()) {
                hashCode += Arrays.hashCode(getEntryBytes());
            } else {
                hashCode += Objects.hashCode(getType());
            }
            hashCode += Objects.hash(getRowId(), getSubPageNumber());
            return hashCode;
        }

        @Override
        public String toString() {
            return entryBytesToStringBuilder(ToStringBuilder.valueBuilder(this).append("rowId", getRowId()).append("subPage", subPageNumber)).toString();
        }
    }

    /**
     * Utility class to traverse the entries in the Index. Remains valid in the face of index entry modifications.
     */
    public final class EntryCursor {
        /** handler for moving the page cursor forward */
        private final DirHandler forwardDirHandler = new ForwardDirHandler();
        /** handler for moving the page cursor backward */
        private final DirHandler reverseDirHandler = new ReverseDirHandler();
        /** the first (exclusive) row id for this cursor */
        private Position         firstPos;
        /** the last (exclusive) row id for this cursor */
        private Position         lastPos;
        /** the current entry */
        private Position         curPos;
        /** the previous entry */
        private Position         prevPos;
        /**
         * the last read modification count on the Index. we track this so that the cursor can detect updates to the index while traversing and act accordingly
         */
        private int              lastModCount;

        private EntryCursor(Position firstPos, Position lastPos) {
            this.firstPos = firstPos;
            this.lastPos = lastPos;
            lastModCount = getIndexModCount();
            reset();
        }

        /**
         * Returns the DirHandler for the given direction
         */
        private DirHandler getDirHandler(boolean moveForward) {
            return moveForward ? forwardDirHandler : reverseDirHandler;
        }

        public IndexData getIndexData() {
            return IndexData.this;
        }

        private int getIndexModCount() {
            return modCount;
        }

        /**
         * Returns the first entry (exclusive) as defined by this cursor.
         */
        public Entry getFirstEntry() {
            return firstPos.getEntry();
        }

        /**
         * Returns the last entry (exclusive) as defined by this cursor.
         */
        public Entry getLastEntry() {
            return lastPos.getEntry();
        }

        /**
         * Returns {@code true} if this cursor is up-to-date with respect to its index.
         */
        public boolean isUpToDate() {
            return getIndexModCount() == lastModCount;
        }

        public void reset() {
            beforeFirst();
        }

        void reset(boolean moveForward) {
            curPos = getDirHandler(moveForward).getBeginningPosition();
            prevPos = curPos;
        }

        public void beforeFirst() {
            reset(CursorImpl.MOVE_FORWARD);
        }

        public void afterLast() {
            reset(CursorImpl.MOVE_REVERSE);
        }

        /**
         * Repositions the cursor so that the next row will be the first entry &gt;= the given row.
         */
        public void beforeEntry(Object[] row) throws IOException {
            restorePosition(new Entry(createEntryBytes(row), RowIdImpl.FIRST_ROW_ID));
        }

        /**
         * Repositions the cursor so that the previous row will be the first entry &lt;= the given row.
         */
        public void afterEntry(Object[] row) throws IOException {
            restorePosition(new Entry(createEntryBytes(row), RowIdImpl.LAST_ROW_ID));
        }

        /**
         * Returns valid entry if there was a next entry, {@code #getLastEntry} otherwise.
         *
         * @return valid entry if there was a next entry, {@code #getLastEntry} otherwise
         */
        public Entry getNextEntry() throws IOException {
            return getAnotherPosition(CursorImpl.MOVE_FORWARD).getEntry();
        }

        /**
         * Returns valid entry if there was a next entry, {@code #getFirstEntry} otherwise.
         *
         * @return valid entry if there was a next entry, {@code #getFirstEntry} otherwise
         */
        public Entry getPreviousEntry() throws IOException {
            return getAnotherPosition(CursorImpl.MOVE_REVERSE).getEntry();
        }

        /**
         * Restores a current position for the cursor (current position becomes previous position).
         */
        void restorePosition(Entry curEntry) throws IOException {
            restorePosition(curEntry, curPos.getEntry());
        }

        /**
         * Restores a current and previous position for the cursor.
         */
        void restorePosition(Entry curEntry, Entry prevEntry) throws IOException {
            if (!curPos.equalsEntry(curEntry) || !prevPos.equalsEntry(prevEntry)) {
                if (!isUpToDate()) {
                    updateBounds();
                    lastModCount = getIndexModCount();
                }
                prevPos = updatePosition(prevEntry);
                curPos = updatePosition(curEntry);
            } else {
                checkForModification();
            }
        }

        /**
         * Gets another entry in the given direction, returning the new entry.
         */
        private Position getAnotherPosition(boolean moveForward) throws IOException {
            DirHandler handler = getDirHandler(moveForward);
            if (curPos.equals(handler.getEndPosition())) {
                if (!isUpToDate()) {
                    restorePosition(prevPos.getEntry());
                    // drop through and retry moving to another entry
                } else {
                    // at end, no more
                    return curPos;
                }
            }

            checkForModification();

            prevPos = curPos;
            curPos = handler.getAnotherPosition(curPos);
            return curPos;
        }

        /**
         * Checks the index for modifications and updates state accordingly.
         */
        private void checkForModification() throws IOException {
            if (!isUpToDate()) {
                updateBounds();
                prevPos = updatePosition(prevPos.getEntry());
                curPos = updatePosition(curPos.getEntry());
                lastModCount = getIndexModCount();
            }
        }

        /**
         * Updates the given position, taking boundaries into account.
         */
        private Position updatePosition(Entry entry) throws IOException {
            if (!entry.isValid()) {
                // no use searching if "updating" the first/last pos
                if (firstPos.equalsEntry(entry)) {
                    return firstPos;
                } else if (lastPos.equalsEntry(entry)) {
                    return lastPos;
                } else {
                    throw new IllegalArgumentException(withErrorContext("Invalid entry given " + entry));
                }
            }

            Position pos = findEntryPosition(entry);
            if (pos.compareTo(lastPos) >= 0) {
                return lastPos;
            } else if (pos.compareTo(firstPos) <= 0) {
                return firstPos;
            }
            return pos;
        }

        /**
         * Updates any the boundary info (firstPos/lastPos).
         */
        private void updateBounds() throws IOException {
            firstPos = findEntryPosition(firstPos.getEntry());
            lastPos = findEntryPosition(lastPos.getEntry());
        }

        @Override
        public String toString() {
            return ToStringBuilder.valueBuilder(this).append("curPosition", curPos).append("prevPosition", prevPos).toString();
        }

        /**
         * Handles moving the cursor in a given direction. Separates cursor logic from value storage.
         */
        private abstract class DirHandler {
            public abstract Position getAnotherPosition(Position fromPos) throws IOException;

            public abstract Position getBeginningPosition();

            public abstract Position getEndPosition();
        }

        /**
         * Handles moving the cursor forward.
         */
        private final class ForwardDirHandler extends DirHandler {
            @Override
            public Position getAnotherPosition(Position fromPos) throws IOException {
                Position newPos = getNextPosition(fromPos);
                if (newPos == null || newPos.compareTo(lastPos) >= 0) {
                    newPos = lastPos;
                }
                return newPos;
            }

            @Override
            public Position getBeginningPosition() {
                return firstPos;
            }

            @Override
            public Position getEndPosition() {
                return lastPos;
            }
        }

        /**
         * Handles moving the cursor backward.
         */
        private final class ReverseDirHandler extends DirHandler {
            @Override
            public Position getAnotherPosition(Position fromPos) throws IOException {
                Position newPos = getPreviousPosition(fromPos);
                if (newPos == null || newPos.compareTo(firstPos) <= 0) {
                    newPos = firstPos;
                }
                return newPos;
            }

            @Override
            public Position getBeginningPosition() {
                return lastPos;
            }

            @Override
            public Position getEndPosition() {
                return firstPos;
            }
        }
    }

    /**
     * Simple value object for maintaining some cursor state.
     */
    private static final class Position implements Comparable<Position> {
        /** the last known page of the given entry */
        private final DataPage dataPage;
        /** the last known index of the given entry */
        private final int      idx;
        /** the entry at the given index */
        private final Entry    entry;
        /**
         * {@code true} if this entry does not currently exist in the entry list, {@code false} otherwise (this is equivalent to adding -0.5 to the idx)
         */
        private final boolean  between;

        private Position(DataPage dataPage, int idx) {
            this(dataPage, idx, dataPage.getEntries().get(idx), false);
        }

        private Position(DataPage dataPage, int idx, Entry entry, boolean between) {
            this.dataPage = dataPage;
            this.idx = idx;
            this.entry = entry;
            this.between = between;
        }

        DataPage getDataPage() {
            return dataPage;
        }

        int getIndex() {
            return idx;
        }

        int getNextIndex() {
            // note, idx does not need to be advanced if it was pointing at a
            // between position
            return between ? idx : idx + 1;
        }

        int getPrevIndex() {
            // note, we ignore the between flag here because the index will be
            // pointing at the correct next index in either the between or
            // non-between case
            return idx - 1;
        }

        Entry getEntry() {
            return entry;
        }

        boolean equalsEntry(Entry otherEntry) {
            return entry.equals(otherEntry);
        }

        @Override
        public int compareTo(Position other) {
            if (this == other) {  // NOPMD CompareObjectsWithEquals - self-reference fast path in compareTo
                return 0;
            }

            if (dataPage.equals(other.dataPage)) {
                // "simple" index comparison (handle between-ness)
                int idxCmp = getIndexComparison(other);
                if (idxCmp != 0) {
                    return idxCmp;
                }
            }

            // compare the entries.
            return entry.compareTo(other.entry);
        }

        private int getIndexComparison(Position other) {
            if (idx < other.idx) {
                return -1;
            }
            if (idx > other.idx) {
                return 1;
            }
            if (between == other.between) {
                return 0;
            }
            return between ? -1 : 1;
        }

        @Override
        public int hashCode() {
            return entry.hashCode();
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o != null && getClass() == o.getClass() && compareTo((Position) o) == 0);
        }

        @Override
        public String toString() {
            return ToStringBuilder.valueBuilder(this).append("page", dataPage.getPageNumber()).append("idx", idx).append("entry", entry).append("between", between).toString();
        }
    }

    /**
     * Object used to maintain state about an Index page.
     */
    protected abstract static class DataPage {

        public abstract int getPageNumber();

        public abstract boolean isLeaf();

        public abstract void setLeaf(boolean isLeaf);

        /**
         * Returns the depth of this page below the leaves of the index tree, 0 for a leaf page.
         *
         * @return the level of this page
         * @throws IOException if a child page has to be read to determine the level
         */
        public abstract int getLevel() throws IOException;

        public abstract void setLevel(int level);

        public abstract int getPrevPageNumber();

        public abstract void setPrevPageNumber(int pageNumber);

        public abstract int getNextPageNumber();

        public abstract void setNextPageNumber(int pageNumber);

        public abstract int getChildTailPageNumber();

        public abstract void setChildTailPageNumber(int pageNumber);

        public abstract int getTotalEntrySize();

        public abstract void setTotalEntrySize(int totalSize);

        public abstract byte[] getEntryPrefix();

        public abstract void setEntryPrefix(byte[] entryPrefix);

        public abstract List<Entry> getEntries();

        public abstract void setEntries(List<Entry> entries);

        public abstract void addEntry(int idx, Entry entry) throws IOException;

        public abstract Entry removeEntry(int idx) throws IOException;

        public final boolean isEmpty() {
            return getEntries().isEmpty();
        }

        public final int getCompressedEntrySize() {
            // when written to the index page, the entryPrefix bytes will only be
            // written for the first entry, so we subtract the entry prefix size
            // from all the other entries to determine the compressed size
            return getTotalEntrySize() - getEntryPrefix().length * (getEntries().size() - 1);
        }

        public final int findEntry(Entry entry) {
            return Collections.binarySearch(getEntries(), entry);
        }

        @Override
        public final int hashCode() {
            return getPageNumber();
        }

        @Override
        public final boolean equals(Object o) {
            return this == o || (o != null && getClass() == o.getClass() && getPageNumber() == ((DataPage) o).getPageNumber());
        }

        @Override
        public final String toString() {
            List<Entry> entries = getEntries();

            String objName = (isLeaf() ? "Leaf" : "Node") + "DataPage[" + getPageNumber() + "] " + getPrevPageNumber() + ", " + getNextPageNumber() + ", (" + getChildTailPageNumber() + ")";
            ToStringBuilder sb = ToStringBuilder.valueBuilder(objName);

            if (isLeaf() && !entries.isEmpty()) {
                sb.append("entryRange", "[" + entries.get(0) + ", " + entries.get(entries.size() - 1) + "]");
            } else {
                sb.append("entries", entries);
            }
            return sb.toString();
        }
    }

    /**
     * Simple implementation of a DataPage
     */
    private static final class RootDataPage extends DataPage {

        @Override
        public int getPageNumber() {
            return 0;
        }

        @Override
        public boolean isLeaf() {
            return true;
        }

        @Override
        public void setLeaf(boolean isLeaf) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public int getLevel() {
            return 0;
        }

        @Override
        public void setLevel(int level) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public int getPrevPageNumber() {
            return 0;
        }

        @Override
        public void setPrevPageNumber(int pageNumber) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public int getNextPageNumber() {
            return 0;
        }

        @Override
        public void setNextPageNumber(int pageNumber) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public int getChildTailPageNumber() {
            return 0;
        }

        @Override
        public void setChildTailPageNumber(int pageNumber) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public int getTotalEntrySize() {
            return 0;
        }

        @Override
        public void setTotalEntrySize(int totalSize) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public byte[] getEntryPrefix() {
            return EMPTY_PREFIX;
        }

        @Override
        public void setEntryPrefix(byte[] entryPrefix) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public List<Entry> getEntries() {
            return Collections.emptyList();
        }

        @Override
        public void setEntries(List<Entry> entries) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public void addEntry(int idx, Entry entry) {
            // no-op: RootDataPage is an immutable sentinel for page 0
        }

        @Override
        public Entry removeEntry(int idx) {
            return null;
        }
    }

    /**
     * Utility class which maintains information about a pending index update. An instance of this class can be used to complete the change (by calling {@link #commit}) or undo the change (by calling
     * {@link #rollback}).
     */
    public abstract static class PendingChange {
        private final PendingChange next;

        private PendingChange(PendingChange next) {
            this.next = next;
        }

        /**
         * Returns the next pending change, if any
         */
        public PendingChange getNext() {
            return next;
        }

        /**
         * Completes the pending change.
         */
        public abstract void commit() throws IOException;

        /**
         * Undoes the pending change.
         */
        public abstract void rollback() throws IOException;
    }

    /**
     * PendingChange for a row addition.
     */
    private class AddRowPendingChange extends PendingChange {
        protected Entry    maddEntry;
        protected DataPage maddDataPage;
        protected int      maddIdx;
        protected boolean  misDupe;
        protected Entry    moldEntry;

        private AddRowPendingChange(PendingChange next) {
            super(next);
        }

        public void setAddRow(Entry addEntry, DataPage dataPage, int idx, boolean isDupe) {
            maddEntry = addEntry;
            maddDataPage = dataPage;
            maddIdx = idx;
            misDupe = isDupe;
        }

        public void setOldRow(Entry oldEntry) {
            moldEntry = oldEntry;
        }

        @Override
        public void commit() throws IOException {
            if (maddEntry != null) {
                maddDataPage.addEntry(maddIdx, maddEntry);
                // if we are adding a duplicate entry, or replacing an existing entry,
                // then the unique entry count doesn't change
                if (!misDupe && moldEntry == null) {
                    ++uniqueEntryCount;
                }
                ++modCount;
            } else {
                LOGGER.log(Level.WARNING, withErrorContext("Added duplicate index entry " + moldEntry));
            }
        }

        @Override
        public void rollback() throws IOException {
            maddEntry = null;
            maddDataPage = null;
            maddIdx = -1;
        }
    }

    /**
     * PendingChange for a row update (which is essentially a deletion followed by an addition).
     */
    private final class UpdateRowPendingChange extends AddRowPendingChange {
        private UpdateRowPendingChange(PendingChange next) {
            super(next);
        }

        @Override
        public void rollback() throws IOException {
            super.rollback();
            if (moldEntry == null) {
                // no change was made
                return;
            }

            // unfortunately, stuff might have shuffled around when we first removed
            // the row, so in order to re-insert it, we need to re-find and insert it.
            DataPage dataPage = findDataPage(moldEntry);
            int idx = dataPage.findEntry(moldEntry);
            if (idx < 0) {
                dataPage.addEntry(missingIndexToInsertionPoint(idx), moldEntry);
            }
        }
    }

}
