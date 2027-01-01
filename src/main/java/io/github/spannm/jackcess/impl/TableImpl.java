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

import io.github.spannm.jackcess.BatchUpdateException;
import io.github.spannm.jackcess.Column;
import io.github.spannm.jackcess.ColumnBuilder;
import io.github.spannm.jackcess.ConstraintViolationException;
import io.github.spannm.jackcess.CursorBuilder;
import io.github.spannm.jackcess.Index;
import io.github.spannm.jackcess.IndexBuilder;
import io.github.spannm.jackcess.InvalidValueException;
import io.github.spannm.jackcess.JackcessException;
import io.github.spannm.jackcess.PropertyMap;
import io.github.spannm.jackcess.Row;
import io.github.spannm.jackcess.RowId;
import io.github.spannm.jackcess.Table;
import io.github.spannm.jackcess.expr.Identifier;
import io.github.spannm.jackcess.util.ErrorHandler;
import io.github.spannm.jackcess.util.ExportUtil;
import io.github.spannm.jackcess.util.ToStringBuilder;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.BufferOverflowException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.time.LocalDateTime;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A single database table. Instances are not thread-safe.
 *
 * @author Tim McCune
 */
public class TableImpl implements Table, PropertyMaps.Owner {
    private static final Logger LOGGER = Logger.getLogger(TableImpl.class.getName());

    // an entry of the row offset table holds the row start in the lower 13 bits and the row flags in the upper bits
    private static final short OFFSET_MASK = (short) 0x1FFF;

    private static final short DELETED_ROW_MASK = (short) 0x8000;

    private static final short OVERFLOW_ROW_MASK = (short) 0x4000;

    // constant of unknown meaning which Access writes to table and index definitions
    static final int MAGIC_TABLE_NUMBER = 1625;

    // number of values a single byte can hold, i.e. the distance covered by one jump in a jump table
    private static final int MAX_BYTE = 256;

    /**
     * Table type code for system tables
     */
    public static final byte TYPE_SYSTEM = 0x53;
    /**
     * Table type code for user tables
     */
    public static final byte TYPE_USER   = 0x4e;

    /**
     * Determines which indexes {@link #findIndexForColumns} accepts.
     */
    public enum IndexFeature {
        EXACT_MATCH,
        EXACT_UNIQUE_ONLY,
        ANY_MATCH
    }

    /**
     * comparator which sorts variable length columns based on their index into the variable length offset table
     */
    private static final Comparator<ColumnImpl> VAR_LEN_COLUMN_COMPARATOR = Comparator.comparingInt(ColumnImpl::getVarLenTableIndex);

    /** comparator which sorts columns based on their display index */
    private static final Comparator<ColumnImpl> DISPLAY_ORDER_COMPARATOR = Comparator.comparingInt(ColumnImpl::getDisplayIndex);

    /** owning database */
    private final DatabaseImpl      database;
    /** additional table flags from the catalog entry */
    private final int               flags;
    /** Type of the table (either {@link #TYPE_SYSTEM} or {@link #TYPE_USER}) */
    private final byte              tableType;
    /** Number of actual indexes on the table */
    private int                     indexCount;
    /** Number of logical indexes for the table */
    private int                     logicalIndexCount;
    /** page number of the definition of this table */
    private final int               tableDefPageNumber;
    /** max Number of columns in the table (includes previous deletions) */
    private short                   maxColumnCount;
    /** max Number of variable columns in the table */
    private short                   maxVarColumnCount;
    /** List of columns in this table, ordered by column number */
    private final List<ColumnImpl>  columns          = new ArrayList<>();
    /** List of variable length columns in this table, ordered by offset */
    private final List<ColumnImpl>  varColumns       = new ArrayList<>();
    /** List of autonumber columns in this table, ordered by column number */
    private final List<ColumnImpl>  autoNumColumns   = new ArrayList<>(1);
    /** handler for calculated columns */
    private final CalcColEvaluator  calcColEval      = new CalcColEvaluator();
    /**
     * List of indexes on this table (multiple logical indexes may be backed by the same index data)
     */
    private final List<IndexImpl>   indexes          = new ArrayList<>();
    /**
     * List of index datas on this table (the actual backing data for an index)
     */
    private final List<IndexData>   indexDatas       = new ArrayList<>();
    /** List of columns in this table which are in one or more indexes */
    private final Set<ColumnImpl>   indexColumns     = new LinkedHashSet<>();
    /** Table name as stored in Database */
    private final String            name;
    /** Usage map of pages that this table owns */
    private final UsageMap          ownedPages;
    /** Usage map of pages that this table owns with free space on them */
    private final UsageMap          freeSpacePages;
    /** Number of rows in the table */
    private int                     rowCount;
    /** last long auto number for the table */
    private int                     lastLongAutoNumber;
    /** last complex type auto number for the table */
    private int                     lastComplexTypeAutoNumber;
    /** modification count for the table, keeps row-states up-to-date */
    private int                     modCount;
    /** page buffer used to update data pages when adding rows */
    private final TempPageHolder    addRowBufferH    = TempPageHolder.newHolder(TempBufferHolder.Type.SOFT);
    /** page buffer used to update the table def page */
    private final TempPageHolder    tableDefBufferH  = TempPageHolder.newHolder(TempBufferHolder.Type.SOFT);
    /** buffer used for writing rows of data */
    private final TempBufferHolder  writeRowBufferH  = TempBufferHolder.newHolder(TempBufferHolder.Type.SOFT, true);
    /** page buffer used to write out-of-row "long value" data */
    private final TempPageHolder    longValueBufferH = TempPageHolder.newHolder(TempBufferHolder.Type.SOFT);
    /** optional error handler to use when row errors are encountered */
    private ErrorHandler            tableErrorHandler;
    /** properties for this table */
    private PropertyMap             props;
    /** properties group for this table (and columns) */
    private PropertyMaps            propertyMaps;
    /**
     * optional flag indicating whether or not auto numbers can be directly inserted by the user
     */
    private Boolean                 allowAutoNumInsert;
    /** foreign-key enforcer for this table */
    private final FKEnforcer        fkEnforcer;
    /** table validator if any (and enabled) */
    private RowValidatorEvalContext rowValidator;
    /**
     * description of an inconsistency between the table definition and the column definitions, {@code null} if they
     * agree. Rows cannot be written to such a table, but they can still be read.
     */
    private String                  writeDefError;

    /**
     * default cursor for iterating through the table, kept here for basic table traversal
     */
    private CursorImpl defaultCursor;

    /**
     * Creates a table without a database. Only used by unit tests.
     *
     * @param testing must be {@code true}
     * @param columns columns of the table
     */
    protected TableImpl(boolean testing, List<ColumnImpl> columns) {
        if (!testing) {
            throw new IllegalArgumentException();
        }
        database = null;
        tableDefPageNumber = PageChannel.INVALID_PAGE_NUMBER;
        name = null;

        this.columns.addAll(columns);
        for (ColumnImpl col : columns) {
            if (col.getType().isVariableLength()) {
                varColumns.add(col);
            }
        }
        maxColumnCount = (short) columns.size();
        maxVarColumnCount = (short) varColumns.size();
        initAutoNumberColumns();

        fkEnforcer = null;
        flags = 0;
        tableType = TYPE_USER;
        indexCount = 0;
        logicalIndexCount = 0;
        ownedPages = null;
        freeSpacePages = null;
    }

    /**
     * Reads a table from its definition.
     *
     * @param database    database which owns this table
     * @param tableBuffer buffer with the first page of the table definition
     * @param pageNumber  page number of the table definition
     * @param name        table name
     * @param flags       additional table flags from the catalog entry
     */
    @SuppressWarnings("this-escape")
    protected TableImpl(DatabaseImpl database, ByteBuffer tableBuffer, int pageNumber, String name, int flags) throws IOException {
        this.database = database;
        tableDefPageNumber = pageNumber;
        this.name = name;
        this.flags = flags;

        // read table definition
        tableBuffer = loadCompleteTableDefinitionBuffer(tableBuffer, null);

        rowCount = tableBuffer.getInt(getFormat().OFFSET_NUM_ROWS);
        lastLongAutoNumber = tableBuffer.getInt(getFormat().OFFSET_NEXT_AUTO_NUMBER);
        if (getFormat().OFFSET_NEXT_COMPLEX_AUTO_NUMBER >= 0) {
            lastComplexTypeAutoNumber = tableBuffer.getInt(getFormat().OFFSET_NEXT_COMPLEX_AUTO_NUMBER);
        }
        tableType = tableBuffer.get(getFormat().OFFSET_TABLE_TYPE);
        maxColumnCount = tableBuffer.getShort(getFormat().OFFSET_MAX_COLS);
        maxVarColumnCount = tableBuffer.getShort(getFormat().OFFSET_NUM_VAR_COLS);
        short columnCount = tableBuffer.getShort(getFormat().OFFSET_NUM_COLS);
        logicalIndexCount = tableBuffer.getInt(getFormat().OFFSET_NUM_INDEX_SLOTS);
        indexCount = tableBuffer.getInt(getFormat().OFFSET_NUM_INDEXES);

        tableBuffer.position(getFormat().OFFSET_OWNED_PAGES);
        ownedPages = UsageMap.read(getDatabase(), tableBuffer);
        tableBuffer.position(getFormat().OFFSET_FREE_SPACE_PAGES);
        freeSpacePages = UsageMap.read(getDatabase(), tableBuffer);

        for (int i = 0; i < indexCount; i++) {
            indexDatas.add(IndexData.create(this, tableBuffer, i, getFormat()));
        }

        readColumnDefinitions(tableBuffer, columnCount);

        validateColumnDefs();

        readIndexDefinitions(tableBuffer);

        // read column usage map info
        boolean keepReading;
        do {
            keepReading = tableBuffer.remaining() >= 2 && readColumnUsageMaps(tableBuffer);
        } while (keepReading);

        // re-sort columns if necessary
        if (getDatabase().getColumnOrder() != ColumnOrder.DATA) {
            columns.sort(DISPLAY_ORDER_COMPARATOR);
        }

        for (ColumnImpl col : columns) {
            // some columns need to do extra work after the table is completely
            // loaded
            col.postTableLoadInit();
        }

        fkEnforcer = new FKEnforcer(this);

        if (!isSystem()) {
            // after fully constructed, allow column/row validators to be configured
            // (but only for user tables)
            for (ColumnImpl col : columns) {
                col.initColumnValidator();
            }

            reloadRowValidator();
        }
    }

    /**
     * Sets up the row validator from the validation rule in the table properties. There is no validator if the table
     * has no rule or if expression evaluation is disabled.
     */
    private void reloadRowValidator() throws IOException {

        // reset table row validator before proceeding
        rowValidator = null;

        if (!getDatabase().isEvaluateExpressions()) {
            return;
        }

        PropertyMap tblProps = getProperties();

        String exprStr = PropertyMaps.getTrimmedStringProperty(tblProps, PropertyMap.VALIDATION_RULE_PROP);

        if (exprStr != null) {
            String helpStr = PropertyMaps.getTrimmedStringProperty(tblProps, PropertyMap.VALIDATION_TEXT_PROP);

            rowValidator = new RowValidatorEvalContext(this).withExpr(exprStr, helpStr);
        }
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public boolean isHidden() {
        return (flags & DatabaseImpl.HIDDEN_OBJECT_FLAG) != 0;
    }

    @Override
    public boolean isSystem() {
        return tableType != TYPE_USER;
    }

    /**
     * Returns the number of columns this table has ever had, including deleted ones.
     */
    public int getMaxColumnCount() {
        return maxColumnCount;
    }

    @Override
    public int getColumnCount() {
        return columns.size();
    }

    @Override
    public DatabaseImpl getDatabase() {
        return database;
    }

    /**
     * Returns the file format of the owning database.
     */
    public JetFormat getFormat() {
        return getDatabase().getFormat();
    }

    /**
     * Returns the page channel of the owning database.
     */
    public PageChannel getPageChannel() {
        return getDatabase().getPageChannel();
    }

    @Override
    public ErrorHandler getErrorHandler() {
        return tableErrorHandler != null ? tableErrorHandler : getDatabase().getErrorHandler();
    }

    @Override
    public void setErrorHandler(ErrorHandler newErrorHandler) {
        tableErrorHandler = newErrorHandler;
    }

    /**
     * Returns the number of the first page of the table definition.
     */
    public int getTableDefPageNumber() {
        return tableDefPageNumber;
    }

    @Override
    public boolean isAllowAutoNumberInsert() {
        return allowAutoNumInsert != null ? allowAutoNumInsert : getDatabase().isAllowAutoNumberInsert();
    }

    @Override
    public void setAllowAutoNumberInsert(Boolean newAllowAutoNumInsert) {
        allowAutoNumInsert = newAllowAutoNumInsert;
    }

    /**
     * Creates the state needed to read rows of this table independently of other readers.
     */
    public RowState createRowState() {
        return new RowState(TempBufferHolder.Type.HARD);
    }

    /**
     * Returns a new cursor over the data pages owned by this table.
     */
    public UsageMap.PageCursor getOwnedPagesCursor() {
        return ownedPages.cursor();
    }

    /**
     * Returns the approximate number of database pages owned by this table and its indexes. Pages used for large
     * OLE/MEMO fields are not included.
     * <p>
     * To calculate the approximate number of bytes owned by a table: {@code int approxTableBytes =
     * table.getApproximateOwnedPageCount() * table.getFormat().PAGE_SIZE;}
     */
    public int getApproximateOwnedPageCount() {

        // add a page for the table def (although that might actually be more than
        // one page)
        int count = ownedPages.getPageCount() + 1;

        for (ColumnImpl col : columns) {
            count += col.getOwnedPageCount();
        }

        // note, we count owned pages from _physical_ indexes, not logical indexes
        // (otherwise we could double count pages)
        for (IndexData indexData : indexDatas) {
            count += indexData.getOwnedPageCount();
        }

        return count;
    }

    /**
     * Returns the shared page buffer for writing long values which are stored outside of the row.
     */
    protected TempPageHolder getLongValueBuffer() {
        return longValueBufferH;
    }

    @Override
    public List<ColumnImpl> getColumns() {
        return Collections.unmodifiableList(columns);
    }

    @Override
    public ColumnImpl getColumn(String colName) {
        for (ColumnImpl column : columns) {
            if (column.getName().equalsIgnoreCase(colName)) {
                return column;
            }
        }
        throw new IllegalArgumentException(withErrorContext("Column with name " + colName + " does not exist in this table"));
    }

    /**
     * Checks whether this table has a column with the given name, ignoring case.
     */
    public boolean hasColumn(String colName) {
        for (ColumnImpl column : columns) {
            if (column.getName().equalsIgnoreCase(colName)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public PropertyMap getProperties() throws IOException {
        if (props == null) {
            props = getPropertyMaps().getDefault();
        }
        return props;
    }

    @Override
    public LocalDateTime getCreatedDate() throws IOException {
        return getDatabase().getCreateDateForObject(tableDefPageNumber);
    }

    @Override
    public LocalDateTime getUpdatedDate() throws IOException {
        return getDatabase().getUpdateDateForObject(tableDefPageNumber);
    }

    /**
     * Returns the properties of this table and its columns. They are read on first use.
     */
    public PropertyMaps getPropertyMaps() throws IOException {
        if (propertyMaps == null) {
            propertyMaps = getDatabase().getPropertiesForObject(tableDefPageNumber, this);
        }
        return propertyMaps;
    }

    @Override
    public void propertiesUpdated() throws IOException {
        // propagate update to columns
        for (ColumnImpl col : columns) {
            col.propertiesUpdated();
        }

        reloadRowValidator();

        // calculated columns will need to be re-sorted (their expressions may
        // have changed when their properties were updated)
        calcColEval.reSort();
    }

    @Override
    public List<IndexImpl> getIndexes() {
        return Collections.unmodifiableList(indexes);
    }

    @Override
    public IndexImpl getIndex(String indexName) {
        for (IndexImpl index : indexes) {
            if (index.getName().equalsIgnoreCase(indexName)) {
                return index;
            }
        }
        throw new IllegalArgumentException(withErrorContext("Index with name " + indexName + " does not exist on this table"));
    }

    @Override
    public IndexImpl getPrimaryKeyIndex() {
        for (IndexImpl index : indexes) {
            if (index.isPrimaryKey()) {
                return index;
            }
        }
        throw new IllegalArgumentException(withErrorContext("No primary key index found"));
    }

    @Override
    public IndexImpl getForeignKeyIndex(Table otherTable) {
        for (IndexImpl index : indexes) {
            if (index.isForeignKey() && index.getReference() != null && index.getReference().getOtherTablePageNumber() == ((TableImpl) otherTable).getTableDefPageNumber()) {
                return index;
            }
        }
        throw new IllegalArgumentException(withErrorContext("No foreign key reference to " + otherTable.getName() + " found"));
    }

    /**
     * Returns an unmodifiable list of the index datas of this table, i.e. the stored data behind the logical indexes.
     */
    public List<IndexData> getIndexDatas() {
        return Collections.unmodifiableList(indexDatas);
    }

    /**
     * Returns the number of logical indexes. Several logical indexes can share the same index data, see
     * {@link #getIndexDatas}.
     */
    public int getLogicalIndexCount() {
        return logicalIndexCount;
    }

    /**
     * Returns the number of index datas, which may be lower than the number of logical indexes.
     */
    int getIndexCount() {
        return indexCount;
    }

    /**
     * Returns the smallest index number which is not used by any index of this table. Access leaves gaps in the numbers
     * when an index is dropped and fills them again, so the number of indexes is not necessarily free.
     *
     * @param minNumber smallest number to consider
     * @return smallest unused index number, at least {@code minNumber}
     */
    int getUnusedIndexNumber(int minNumber) {
        Set<Integer> usedNumbers = new HashSet<>();
        for (IndexImpl index : indexes) {
            usedNumbers.add(index.getIndexNumber());
        }
        int number = minNumber;
        while (usedNumbers.contains(number)) {
            number++;
        }
        return number;
    }

    /**
     * Searches for an index which starts with the given columns in the given order. Column names are compared ignoring
     * case.
     *
     * @param searchColumns names of the columns to find an index for
     * @param feature       which indexes to accept
     * @return the first index on exactly these columns. If there is none and {@link IndexFeature#ANY_MATCH} is given,
     *         the index with the fewest additional columns. Otherwise {@code null}.
     */
    public IndexImpl findIndexForColumns(Collection<String> searchColumns, IndexFeature feature) {

        IndexImpl partialIndex = null;
        for (IndexImpl index : indexes) {

            Collection<? extends Index.Column> idxColumns = index.getColumns();
            if (idxColumns.size() < searchColumns.size()) {
                continue;
            }
            boolean exactMatch = idxColumns.size() == searchColumns.size();

            Iterator<? extends Index.Column> iIter = idxColumns.iterator();
            boolean searchMatches = true;
            for (String sColName : searchColumns) {
                String iColName = iIter.next().getName();
                if (!sColName.equals(iColName) && (sColName == null || !sColName.equalsIgnoreCase(iColName))) {
                    searchMatches = false;
                    break;
                }
            }

            if (searchMatches) {

                if (exactMatch && (feature != IndexFeature.EXACT_UNIQUE_ONLY || index.isUnique())) {
                    return index;
                }

                if (!exactMatch && feature == IndexFeature.ANY_MATCH && (partialIndex == null || idxColumns.size() < partialIndex.getColumnCount())) {
                    // this is a better partial index match
                    partialIndex = index;
                }
            }
        }

        return partialIndex;
    }

    /**
     * Returns the autonumber columns of this table, ordered by column number.
     */
    List<ColumnImpl> getAutoNumberColumns() {
        return autoNumColumns;
    }

    @Override
    public CursorImpl getDefaultCursor() {
        if (defaultCursor == null) {
            defaultCursor = CursorImpl.createCursor(this);
        }
        return defaultCursor;
    }

    @Override
    public CursorBuilder newCursor() {
        return new CursorBuilder(this);
    }

    @Override
    public void reset() {
        getDefaultCursor().reset();
    }

    @Override
    public Row deleteRow(Row row) throws IOException {
        deleteRow(row.getId());
        return row;
    }

    /**
     * Deletes the row with the given id, which must have been returned from this table.
     *
     * @return the given rowId
     * @throws IllegalArgumentException if the given row is not valid
     */
    public RowId deleteRow(RowId rowId) throws IOException {
        deleteRow(getDefaultCursor().getRowState(), (RowIdImpl) rowId);
        return rowId;
    }

    /**
     * Deletes the row for the given rowId and removes it from all indexes. Foreign keys are enforced first, which may
     * change or delete rows in other tables. Does nothing if the row is already deleted.
     */
    public void deleteRow(RowState rowState, RowIdImpl rowId) throws IOException {
        requireValidRowId(rowId);

        getPageChannel().startWrite();
        try {

            // ensure that the relevant row state is up-to-date
            ByteBuffer rowBuffer = rowState.positionAtRowHeader(rowId);

            if (rowState.isDeleted()) {
                // don't care about duplicate deletion
                return;
            }
            requireNonDeletedRow(rowState, rowId);

            // delete flag always gets set in the "header" row (even if data is on
            // overflow row)
            int pageNumber = rowState.getHeaderRowId().getPageNumber();
            int rowNumber = rowState.getHeaderRowId().getRowNumber();

            // attempt to fill in index column values
            Object[] rowValues = null;
            if (!indexDatas.isEmpty()) {

                // move to row data to get index values
                rowBuffer = positionAtRowData(rowState, rowId);

                for (ColumnImpl idxCol : indexColumns) {
                    getRowColumn(getFormat(), rowBuffer, idxCol, rowState, null);
                }

                // use any read rowValues to help update the indexes
                rowValues = rowState.getRowCacheValues();

                // check foreign keys before proceeding w/ deletion
                fkEnforcer.deleteRow(rowValues);

                // move back to the header
                rowBuffer = rowState.positionAtRowHeader(rowId);
            }

            // mark the row as deleted, its data stays on the page
            int rowIndex = getRowStartOffset(rowNumber, getFormat());
            rowBuffer.putShort(rowIndex, (short) (rowBuffer.getShort(rowIndex) | DELETED_ROW_MASK | OVERFLOW_ROW_MASK));
            writeDataPage(rowBuffer, pageNumber);

            // update the indexes
            for (IndexData indexData : indexDatas) {
                indexData.deleteRow(rowValues, rowId);
            }

            // make sure table def gets updated
            updateTableDefinition(-1);

        } finally {
            getPageChannel().finishWrite();
        }
    }

    @Override
    public Row getNextRow() throws IOException {
        return getDefaultCursor().getNextRow();
    }

    /**
     * Reads a single column from the given row.
     */
    public Object getRowValue(RowState rowState, RowIdImpl rowId, ColumnImpl column) throws IOException {
        if (this != column.getTable()) { // NOPMD CompareObjectsWithEquals - intentional identity check, must be the exact owning Table instance
            throw new IllegalArgumentException(withErrorContext("Given column " + column + " is not from this table"));
        }
        requireValidRowId(rowId);

        // position at correct row
        ByteBuffer rowBuffer = positionAtRowData(rowState, rowId);
        requireNonDeletedRow(rowState, rowId);

        return getRowColumn(getFormat(), rowBuffer, column, rowState, null);
    }

    /**
     * Reads some columns from the given row.
     *
     * @param columnNames Only column names in this collection will be returned
     */
    public RowImpl getRow(RowState rowState, RowIdImpl rowId, Collection<String> columnNames) throws IOException {
        requireValidRowId(rowId);

        // position at correct row
        ByteBuffer rowBuffer = positionAtRowData(rowState, rowId);
        requireNonDeletedRow(rowState, rowId);

        return getRow(getFormat(), rowState, rowBuffer, columns, columnNames);
    }

    /**
     * Reads the row data from the given row buffer. Leaves limit unchanged. Saves parsed row values to the given
     * rowState.
     */
    private static RowImpl getRow(JetFormat format, RowState rowState, ByteBuffer rowBuffer, Collection<ColumnImpl> columns, Collection<String> columnNames) throws IOException {
        RowImpl rtn = new RowImpl(rowState.getHeaderRowId(), columns.size());
        for (ColumnImpl column : columns) {

            if (columnNames == null || columnNames.contains(column.getName())) {
                // Add the value to the row data
                column.setRowValue(rtn, getRowColumn(format, rowBuffer, column, rowState, null));
            }
        }
        return rtn;
    }

    /**
     * Reads the column data from the given row buffer. Leaves limit unchanged. Caches the returned value in the
     * rowState.
     */
    private static Object getRowColumn(JetFormat format, ByteBuffer rowBuffer, ColumnImpl column, RowState rowState, Map<ColumnImpl, byte[]> rawVarValues) throws IOException {
        byte[] columnData = null;
        try {

            NullMask nullMask = rowState.getNullMask(rowBuffer);
            boolean isNull = nullMask.isNull(column);
            if (column.storeInNullMask()) {
                // boolean values are stored in the null mask. see note about
                // caching below
                return rowState.withRowCacheValue(column.getColumnIndex(), column.readFromNullMask(isNull));
            } else if (isNull) {
                // no need to cache null, it is the default in the cache
                return null;
            }

            Object cachedValue = rowState.withRowCacheValue(column.getColumnIndex());
            if (cachedValue != null) {
                // already parsed for this row
                return cachedValue;
            }

            // reset position to row start
            rowBuffer.reset();

            // locate the column data bytes
            int rowStart = rowBuffer.position();
            int colDataPos;
            int colDataLen;
            if (!column.isVariableLength()) {

                // read fixed length value (non-boolean at this point)
                int dataStart = rowStart + format.OFFSET_COLUMN_FIXED_DATA_ROW_OFFSET;
                colDataPos = dataStart + column.getFixedDataOffset();
                colDataLen = column.getFixedDataSize();

            } else {
                int varDataStart;
                int varDataEnd;

                if (format.SIZE_ROW_VAR_COL_OFFSET == 2) {

                    // the offsets are 2 byte values in reverse column order. they are followed by the
                    // number of variable length columns (2 bytes) and the null mask. the end of the
                    // value is the start of the next one
                    int varColumnOffsetPos = rowBuffer.limit() - nullMask.byteSize() - 4 - column.getVarLenTableIndex() * 2;

                    varDataStart = rowBuffer.getShort(varColumnOffsetPos);
                    varDataEnd = rowBuffer.getShort(varColumnOffsetPos - 2);

                } else {

                    // read jump-table based var length values
                    short[] varColumnOffsets = readJumpTableVarColOffsets(rowState, rowBuffer, rowStart, nullMask);

                    varDataStart = varColumnOffsets[column.getVarLenTableIndex()];
                    varDataEnd = varColumnOffsets[column.getVarLenTableIndex() + 1];
                }

                colDataPos = rowStart + varDataStart;
                colDataLen = varDataEnd - varDataStart;
            }

            // grab the column data
            rowBuffer.position(colDataPos);
            columnData = ByteUtil.getBytes(rowBuffer, colDataLen);

            if (rawVarValues != null && column.isVariableLength()) {
                // caller wants raw value as well
                rawVarValues.put(column, columnData);
            }

            // parse the column data. we cache the row values in order to be able
            // to update the index on row deletion. note, most of the returned
            // values are immutable, except for binary data (returned as byte[]),
            // but binary data shouldn't be indexed anyway.
            return rowState.withRowCacheValue(column.getColumnIndex(), column.read(columnData));

        } catch (Exception ex) {

            // cache "raw" row value. see note about caching above
            rowState.withRowCacheValue(column.getColumnIndex(), ColumnImpl.rawDataWrapper(columnData));

            Exception rowError = ex;
            if (ex instanceof IndexOutOfBoundsException || ex instanceof NegativeArraySizeException
                || ex instanceof BufferUnderflowException || ex instanceof BufferOverflowException) {
                // these particular runtime exceptions typically indicate corrupted or
                // inconsistent table metadata (e.g. bad column offsets) rather than a
                // normal, expected read failure. wrap them in a proper (checked)
                // IOException so that callers relying on the declared "throws
                // IOException" contract of the read methods do not have to also
                // anticipate an arbitrary unchecked exception escaping
                rowError = new JackcessException(
                    "Likely data corruption encountered reading column " + column.getName()
                        + " of table " + column.getTable().getName(),
                    ex);
            }

            return rowState.handleRowError(column, columnData, rowError);
        }
    }

    /**
     * Reads the offsets of the variable length columns from a row which uses a jump table. Offsets are stored as single
     * bytes, and the jump table tells at which columns to add another 256. The result is cached in the row state.
     *
     * @return offsets relative to the row start, with one more entry than there are variable length columns
     */
    private static short[] readJumpTableVarColOffsets(RowState rowState, ByteBuffer rowBuffer, int rowStart, NullMask nullMask) {
        short[] varColOffsets = rowState.getVarColOffsets();
        if (varColOffsets != null) {
            return varColOffsets;
        }

        // calculate offsets using jump-table info
        int nullMaskSize = nullMask.byteSize();
        int rowEnd = rowStart + rowBuffer.remaining() - 1;
        int numVarCols = ByteUtil.getUnsignedByte(rowBuffer, rowEnd - nullMaskSize);
        varColOffsets = new short[numVarCols + 1];

        int rowLen = rowEnd - rowStart + 1;
        int numJumps = (rowLen - 1) / MAX_BYTE;
        int colOffset = rowEnd - nullMaskSize - numJumps - 1;

        // if the last jump is a dummy value, ignore it
        if ((colOffset - rowStart - numVarCols) / MAX_BYTE < numJumps) {
            numJumps--;
        }

        int jumpsUsed = 0;
        for (int i = 0; i < numVarCols + 1; i++) {

            // each jump entry names the column from which on another 256 must be added
            while (jumpsUsed < numJumps && i == ByteUtil.getUnsignedByte(rowBuffer, rowEnd - nullMaskSize - jumpsUsed - 1)) {
                jumpsUsed++;
            }

            varColOffsets[i] = (short) (ByteUtil.getUnsignedByte(rowBuffer, colOffset - i) + jumpsUsed * MAX_BYTE);
        }

        rowState.setVarColOffsets(varColOffsets);
        return varColOffsets;
    }

    /**
     * Reads the null mask from the given row buffer. Leaves limit unchanged.
     */
    private NullMask getRowNullMask(ByteBuffer rowBuffer) {
        // reset position to row start
        rowBuffer.reset();

        // number of columns when the row was written, columns may have been added since
        int columnCount = ByteUtil.getUnsignedVarInt(rowBuffer, getFormat().SIZE_ROW_COLUMN_COUNT);

        // read null mask
        NullMask nullMask = new NullMask(columnCount);
        rowBuffer.position(rowBuffer.limit() - nullMask.byteSize()); // null mask is at the end of the row
        nullMask.read(rowBuffer);

        return nullMask;
    }

    /**
     * Moves the given state to the data of the given row, following overflow pointers as necessary.
     *
     * @return a buffer narrowed to the row data, {@code null} if the row is invalid or deleted
     */
    public static ByteBuffer positionAtRowData(RowState rowState, RowIdImpl rowId) throws IOException {
        rowState.positionAtRowHeader(rowId);
        if (!rowState.isValid() || rowState.isDeleted()) {
            // row is invalid or deleted
            rowState.setStatus(RowStateStatus.AT_FINAL);
            return null;
        }

        ByteBuffer rowBuffer = rowState.getFinalPage();
        int rowNum = rowState.getFinalRowId().getRowNumber();
        JetFormat format = rowState.getTable().getFormat();

        if (rowState.isAtFinalRow()) {
            // we've already found the final row data
            return PageChannel.narrowBuffer(rowBuffer, findRowStart(rowBuffer, rowNum, format), findRowEnd(rowBuffer, rowNum, format));
        }

        while (true) {

            // note, we don't use findRowStart here cause we need the unmasked value
            short rowStart = rowBuffer.getShort(getRowStartOffset(rowNum, format));
            short rowEnd = findRowEnd(rowBuffer, rowNum, format);

            // note, at this point we know the row is not deleted, so ignore any
            // subsequent deleted flags (as overflow rows are always marked deleted
            // anyway)
            boolean overflowRow = isOverflowRow(rowStart);

            // now, strip flags from rowStart offset
            rowStart = (short) (rowStart & OFFSET_MASK);

            if (overflowRow) {

                if (rowEnd - rowStart < 4) {
                    throw new IOException(rowState.getTable().withErrorContext("invalid overflow row info"));
                }

                // Overflow page. the "row" data in the current page points to
                // another page/row
                int overflowRowNum = ByteUtil.getUnsignedByte(rowBuffer, rowStart);
                int overflowPageNum = ByteUtil.get3ByteInt(rowBuffer, rowStart + 1);
                rowBuffer = rowState.withOverflowRow(new RowIdImpl(overflowPageNum, overflowRowNum));
                rowNum = overflowRowNum;

            } else {

                rowState.setStatus(RowStateStatus.AT_FINAL);
                return PageChannel.narrowBuffer(rowBuffer, rowStart, rowEnd);
            }
        }
    }

    @Override
    public Iterator<Row> iterator() {
        return getDefaultCursor().iterator();
    }

    /**
     * Writes a new table defined by the given TableCreator to the database.
     */
    protected static void writeTableDefinition(TableCreator creator) throws IOException {
        // first, create the usage map page
        createUsageMapDefinitionBuffer(creator);

        // next, determine how big the table def will be (in case it will be more
        // than one page)
        JetFormat format = creator.getFormat();
        int idxDataLen = creator.getIndexCount() * (format.SIZE_INDEX_DEFINITION + format.SIZE_INDEX_COLUMN_BLOCK) + creator.getLogicalIndexCount() * format.SIZE_INDEX_INFO_BLOCK;
        // column number (2 bytes) and references to two usage maps (4 bytes each)
        int colUmapLen = creator.getLongValueColumns().size() * 10;
        int totalTableDefSize = format.SIZE_TDEF_HEADER + format.SIZE_COLUMN_DEF_BLOCK * creator.getColumns().size() + idxDataLen + colUmapLen + format.SIZE_TDEF_TRAILER;

        // total up the amount of space used by the column and index names (2
        // bytes per char + 2 bytes for the length)
        for (ColumnBuilder col : creator.getColumns()) {
            totalTableDefSize += DBMutator.calculateNameLength(col.getName());
        }

        for (IndexBuilder idx : creator.getIndexes()) {
            totalTableDefSize += DBMutator.calculateNameLength(idx.getName());
        }

        // now, create the table definition
        ByteBuffer buffer = PageChannel.createBuffer(Math.max(totalTableDefSize, format.PAGE_SIZE));
        writeTableDefinitionHeader(creator, buffer, totalTableDefSize);

        if (creator.hasIndexes()) {
            // index row counts
            IndexData.writeRowCountDefinitions(creator, buffer);
        }

        // column definitions
        ColumnImpl.writeDefinitions(creator, buffer);

        if (creator.hasIndexes()) {
            // index and index data definitions
            IndexData.writeDefinitions(creator, buffer);
            IndexImpl.writeDefinitions(creator, buffer);
        }

        // column usage map references
        ColumnImpl.writeColUsageMapDefinitions(creator, buffer);

        // the list of column usage maps ends with an invalid column number (0xffff)
        buffer.put((byte) 0xff);
        buffer.put((byte) 0xff);
        buffer.flip();

        // write table buffer to database
        writeTableDefinitionBuffer(buffer, creator.getTdefPageNumber(), creator, Collections.emptyList());
    }

    /**
     * Writes a complete table definition to the database, split across several pages if necessary.
     *
     * @param buffer         buffer with the complete table definition
     * @param tdefPageNumber number of the first page
     * @param mutator        supplies the format and the page channel
     * @param reservedPages  pages to use after the first one, used pages are removed from the list. New pages are
     *                       allocated once the list is empty.
     */
    @SuppressWarnings("ListRemoveAmbiguous") // reservedPages.remove(0) takes the first page by index
    private static void writeTableDefinitionBuffer(ByteBuffer buffer, int tdefPageNumber, TableMutator mutator, List<Integer> reservedPages) throws IOException {
        buffer.rewind();
        int totalTableDefSize = buffer.remaining();
        JetFormat format = mutator.getFormat();
        PageChannel pageChannel = mutator.getPageChannel(); // NOPMD CloseResource - borrowed from Database, not owned/closed here

        // write table buffer to database
        if (totalTableDefSize <= format.PAGE_SIZE) {

            // easy case, fits on one page

            // overwrite page free space, which does not count the 8 byte page header
            buffer.putShort(format.OFFSET_FREE_SPACE, (short) Math.max(format.PAGE_SIZE - totalTableDefSize - 8, 0));
            // write the tdef page to disk
            buffer.clear();
            pageChannel.writePage(buffer, tdefPageNumber);

        } else {

            // need to split across multiple pages

            ByteBuffer partialTdef = pageChannel.createPageBuffer();
            buffer.rewind();
            int nextTdefPageNumber = PageChannel.INVALID_PAGE_NUMBER;
            while (buffer.hasRemaining()) {

                // reset for next write
                partialTdef.clear();

                if (nextTdefPageNumber == PageChannel.INVALID_PAGE_NUMBER) {

                    // this is the first page. note, the first page already has the
                    // page header, so no need to write it here
                    nextTdefPageNumber = tdefPageNumber;

                } else {

                    // write page header
                    writeTablePageHeader(partialTdef);
                }

                // copy the next page of tdef bytes
                int curTdefPageNumber = nextTdefPageNumber;
                int writeLen = Math.min(partialTdef.remaining(), buffer.remaining());
                partialTdef.put(buffer.array(), buffer.position(), writeLen);
                ByteUtil.forward(buffer, writeLen);

                if (buffer.hasRemaining()) {
                    // need a next page
                    if (reservedPages.isEmpty()) {
                        nextTdefPageNumber = pageChannel.allocateNewPage();
                    } else {
                        nextTdefPageNumber = reservedPages.remove(0);
                    }
                    partialTdef.putInt(format.OFFSET_NEXT_TABLE_DEF_PAGE, nextTdefPageNumber);
                }

                // update page free space
                partialTdef.putShort(format.OFFSET_FREE_SPACE, (short) Math.max(partialTdef.remaining() - 8, 0));

                // write partial page to disk
                pageChannel.writePage(partialTdef, curTdefPageNumber);
            }

        }

    }

    /**
     * Adds the column defined by the given updater to this table and its stored definition.
     */
    protected ColumnImpl mutateAddColumn(TableUpdater mutator) throws IOException {
        ColumnBuilder column = mutator.getColumn();
        JetFormat format = mutator.getFormat();
        boolean isVarCol = column.isVariableLength();
        boolean isLongVal = column.getType().isLongValue();

        // calculate how much more space we need in the table def
        if (isLongVal) {
            // column number (2 bytes) and references to two usage maps (4 bytes each)
            mutator.addTdefLen(10);
        }

        mutator.addTdefLen(format.SIZE_COLUMN_DEF_BLOCK);

        int nameByteLen = DBMutator.calculateNameLength(column.getName());
        mutator.addTdefLen(nameByteLen);

        // load current table definition and add space for new info
        ByteBuffer tableBuffer = loadCompleteTableDefinitionBufferForUpdate(mutator);

        ColumnImpl newCol;
        int umapPos = -1;
        boolean success = false;
        try {

            // the buffer is positioned after the tdef length, skip to the column counts and update them
            ByteUtil.forward(tableBuffer, 29);
            tableBuffer.putShort((short) (maxColumnCount + 1));
            short varColCount = (short) (maxVarColumnCount + (isVarCol ? 1 : 0));
            tableBuffer.putShort(varColCount);
            tableBuffer.putShort((short) (columns.size() + 1));

            // move to end of column def blocks
            tableBuffer.position(format.SIZE_TDEF_HEADER + indexCount * format.SIZE_INDEX_DEFINITION + columns.size() * format.SIZE_COLUMN_DEF_BLOCK);

            // figure out the data offsets for the new column
            int varOffset = 0;
            // use the next index in the variable length offset table
            for (ColumnImpl col : varColumns) {
                if (col.isVariableLength() && (col.getVarLenTableIndex() >= varOffset)) {
                    varOffset = col.getVarLenTableIndex() + 1;
                }
            }

            int fixedOffset = 0;
            if (!column.isVariableLength() && !column.storeInNullMask()) {
                // place the new column behind the last fixed length column
                for (ColumnImpl col : columns) {
                    if (!col.isVariableLength() && (col.getFixedDataOffset() >= fixedOffset)) {
                        fixedOffset = col.getFixedDataOffset() + col.getFixedDataSize();
                    }
                }
            }

            mutator.setColumnOffsets(fixedOffset, varOffset, varOffset);

            // insert space for the column definition and write it
            int colDefPos = tableBuffer.position();
            ByteUtil.insertEmptyData(tableBuffer, format.SIZE_COLUMN_DEF_BLOCK);
            ColumnImpl.writeDefinition(mutator, column, tableBuffer);

            // skip existing column names and write new name
            skipNames(tableBuffer, columns.size());
            ByteUtil.insertEmptyData(tableBuffer, nameByteLen);
            writeName(tableBuffer, column.getName(), mutator.getCharset());

            if (isLongVal) {

                // allocate usage maps for the long value col
                Map.Entry<Integer, Integer> umapInfo = addUsageMaps(2, null);
                TableMutator.ColumnState colState = mutator.getColumnState(column);
                colState.setUmapPageNumber(umapInfo.getKey());
                byte rowNum = umapInfo.getValue().byteValue();
                colState.setUmapOwnedRowNumber(rowNum);
                colState.setUmapFreeRowNumber((byte) (rowNum + 1));

                // skip past index defs
                ByteUtil.forward(tableBuffer, indexCount * format.SIZE_INDEX_COLUMN_BLOCK);
                ByteUtil.forward(tableBuffer, logicalIndexCount * format.SIZE_INDEX_INFO_BLOCK);
                skipNames(tableBuffer, logicalIndexCount);

                // skip existing column usage maps
                while (tableBuffer.remaining() >= 2) {
                    if (tableBuffer.getShort() == IndexData.COLUMN_UNUSED) {
                        // found end of tdef, we want to insert before this
                        ByteUtil.forward(tableBuffer, -2);
                        break;
                    }

                    // skip the references to the two usage maps of this column
                    ByteUtil.forward(tableBuffer, 8);
                }

                // write new column usage map info
                umapPos = tableBuffer.position();
                ByteUtil.insertEmptyData(tableBuffer, 10);
                ColumnImpl.writeColUsageMapDefinition(mutator, column, tableBuffer);
            }

            // sanity check the updates
            validateTableDefUpdate(mutator, tableBuffer);

            // create the column before writing the new table def, which stays unchanged if this fails
            newCol = ColumnImpl.create(this, tableBuffer, colDefPos, column.getName(), columns.size());
            newCol.setColumnIndex(columns.size());

            // write updated table def back to the database
            writeTableDefinitionBuffer(tableBuffer, tableDefPageNumber, mutator, mutator.getNextPages());
            success = true;

        } finally {
            if (!success) {
                // need to discard modified table buffer
                tableDefBufferH.invalidate();
            }
        }

        // the definition is on disk, now update this instance
        columns.add(newCol);
        ++maxColumnCount;
        if (newCol.isVariableLength()) {
            varColumns.add(newCol);
            ++maxVarColumnCount;
        }
        if (newCol.isAutoNumber()) {
            autoNumColumns.add(newCol);
        }
        if (newCol.isCalculated()) {
            calcColEval.add(newCol);
        }

        if (umapPos >= 0) {
            // read column usage map
            tableBuffer.position(umapPos);
            readColumnUsageMaps(tableBuffer);
        }

        newCol.postTableLoadInit();

        if (!isSystem()) {
            // after fully constructed, allow column validator to be configured (but
            // only for user tables)
            newCol.initColumnValidator();
        }

        // save any column properties
        Map<String, PropertyMap.Property> colProps = column.getProperties();
        if (colProps != null) {
            newCol.getProperties().putAll(colProps.values());
            getProperties().save();
        }

        completeTableMutation(tableBuffer);

        return newCol;
    }

    /**
     * Adds the index data defined by the given updater to this table and its stored definition, and fills it with the
     * existing rows.
     */
    protected IndexData mutateAddIndexData(TableUpdater mutator) throws IOException {
        IndexBuilder index = mutator.getIndex();
        JetFormat format = mutator.getFormat();

        // calculate how much more space we need in the table def
        mutator.addTdefLen(format.SIZE_INDEX_DEFINITION + format.SIZE_INDEX_COLUMN_BLOCK);

        // load current table definition and add space for new info
        ByteBuffer tableBuffer = loadCompleteTableDefinitionBufferForUpdate(mutator);

        IndexData newIdxData;
        boolean success = false;
        try {

            // the buffer is positioned after the tdef length, skip to the index data count and update it
            ByteUtil.forward(tableBuffer, 39);
            tableBuffer.putInt(indexCount + 1);

            // move to end of index data def blocks
            tableBuffer.position(format.SIZE_TDEF_HEADER + indexCount * format.SIZE_INDEX_DEFINITION);

            // write index row count definition (empty initially)
            ByteUtil.insertEmptyData(tableBuffer, format.SIZE_INDEX_DEFINITION);
            IndexData.writeRowCountDefinitions(mutator, tableBuffer, 1);

            // skip columns and column names
            ByteUtil.forward(tableBuffer, columns.size() * format.SIZE_COLUMN_DEF_BLOCK);
            skipNames(tableBuffer, columns.size());

            // move to end of current index datas
            ByteUtil.forward(tableBuffer, indexCount * format.SIZE_INDEX_COLUMN_BLOCK);

            // allocate usage maps and root page
            TableMutator.IndexDataState idxDataState = mutator.getIndexDataState(index);
            int rootPageNumber = getPageChannel().allocateNewPage();
            Map.Entry<Integer, Integer> umapInfo = addUsageMaps(1, rootPageNumber);
            idxDataState.setRootPageNumber(rootPageNumber);
            idxDataState.setUmapPageNumber(umapInfo.getKey());
            idxDataState.setUmapRowNumber(umapInfo.getValue().byteValue());

            // write index data def
            int idxDataDefPos = tableBuffer.position();
            ByteUtil.insertEmptyData(tableBuffer, format.SIZE_INDEX_COLUMN_BLOCK);
            IndexData.writeDefinition(mutator, tableBuffer, idxDataState, null);

            // sanity check the updates
            validateTableDefUpdate(mutator, tableBuffer);

            // create the index data before writing the new table def, which stays unchanged if this fails
            tableBuffer.position(0);
            newIdxData = IndexData.create(this, tableBuffer, idxDataState.getIndexDataNumber(), format);
            tableBuffer.position(idxDataDefPos);
            newIdxData.read(tableBuffer, columns);

            // write updated table def back to the database
            writeTableDefinitionBuffer(tableBuffer, tableDefPageNumber, mutator, mutator.getNextPages());
            success = true;

        } finally {
            if (!success) {
                // need to discard modified table buffer
                tableDefBufferH.invalidate();
            }
        }

        // the definition is on disk, now update this instance
        for (IndexData.ColumnDescriptor iCol : newIdxData.getColumns()) {
            indexColumns.add(iCol.getColumn());
        }

        ++indexCount;
        indexDatas.add(newIdxData);

        completeTableMutation(tableBuffer);

        // the new index is still empty, add the existing rows
        populateIndexData(newIdxData);

        return newIdxData;
    }

    /**
     * Adds all existing rows of this table to the given new index data.
     */
    private void populateIndexData(IndexData idxData) throws IOException {
        // grab the columns involved in this index
        List<ColumnImpl> idxCols = new ArrayList<>();
        for (IndexData.ColumnDescriptor col : idxData.getColumns()) {
            idxCols.add(col.getColumn());
        }

        // iterate through all the rows and add them to the index
        Object[] rowVals = new Object[columns.size()];
        for (Row row : getDefaultCursor().newIterable().addColumns(idxCols)) {
            for (Column col : idxCols) {
                col.setRowValue(rowVals, col.getRowValue(row));
            }

            IndexData.commitAll(idxData.prepareAddRow(rowVals, (RowIdImpl) row.getId(), null));
        }

        updateTableDefinition(0);
    }

    /**
     * Adds the logical index defined by the given updater to this table and its stored definition. The index data must
     * already exist.
     */
    protected IndexImpl mutateAddIndex(TableUpdater mutator) throws IOException {
        IndexBuilder index = mutator.getIndex();
        JetFormat format = mutator.getFormat();

        // calculate how much more space we need in the table def
        mutator.addTdefLen(format.SIZE_INDEX_INFO_BLOCK);

        int nameByteLen = DBMutator.calculateNameLength(index.getName());
        mutator.addTdefLen(nameByteLen);

        // load current table definition and add space for new info
        ByteBuffer tableBuffer = loadCompleteTableDefinitionBufferForUpdate(mutator);

        IndexImpl newIdx;
        boolean success = false;
        try {

            // the buffer is positioned after the tdef length, skip to the logical index count and update it
            ByteUtil.forward(tableBuffer, 35);
            tableBuffer.putInt(logicalIndexCount + 1);

            // move to end of index data def blocks
            tableBuffer.position(format.SIZE_TDEF_HEADER + indexCount * format.SIZE_INDEX_DEFINITION);

            // skip columns and column names
            ByteUtil.forward(tableBuffer, columns.size() * format.SIZE_COLUMN_DEF_BLOCK);
            skipNames(tableBuffer, columns.size());

            // move to end of current index datas
            ByteUtil.forward(tableBuffer, indexCount * format.SIZE_INDEX_COLUMN_BLOCK);
            // move to end of current indexes
            ByteUtil.forward(tableBuffer, logicalIndexCount * format.SIZE_INDEX_INFO_BLOCK);

            int idxDefPos = tableBuffer.position();
            ByteUtil.insertEmptyData(tableBuffer, format.SIZE_INDEX_INFO_BLOCK);
            IndexImpl.writeDefinition(mutator, index, tableBuffer);

            // skip existing index names and write new name
            skipNames(tableBuffer, logicalIndexCount);
            ByteUtil.insertEmptyData(tableBuffer, nameByteLen);
            writeName(tableBuffer, index.getName(), mutator.getCharset());

            // sanity check the updates
            validateTableDefUpdate(mutator, tableBuffer);

            // create the index before writing the new table def, which stays unchanged if this fails
            tableBuffer.position(idxDefPos);
            newIdx = new IndexImpl(tableBuffer, indexDatas, format);
            newIdx.setName(index.getName());

            // write updated table def back to the database
            writeTableDefinitionBuffer(tableBuffer, tableDefPageNumber, mutator, mutator.getNextPages());
            success = true;

        } finally {
            if (!success) {
                // need to discard modified table buffer
                tableDefBufferH.invalidate();
            }
        }

        // the definition is on disk, now update this instance
        ++logicalIndexCount;
        indexes.add(newIdx);
        // same order as after reading the table, the new index may have filled a gap in the numbers
        Collections.sort(indexes);

        completeTableMutation(tableBuffer);

        return newIdx;
    }

    /**
     * Checks the length of the updated table definition before it is written.
     *
     * @throws IllegalStateException if the length is not the expected one
     */
    private void validateTableDefUpdate(TableUpdater mutator, ByteBuffer tableBuffer) {
        if (!mutator.validateUpdatedTdef(tableBuffer)) {
            throw new IllegalStateException(withErrorContext("Failed updating table definition (unexpected length)"));
        }
    }

    /**
     * Brings the in-memory state up to date after the table definition has changed: clears the cached definition page
     * if necessary, resets the foreign key enforcer and makes active row states reload their data.
     */
    private void completeTableMutation(ByteBuffer tableBuffer) {
        // the cached definition page is outdated if the change was made in another buffer
        tableDefBufferH.possiblyInvalidate(tableDefPageNumber, tableBuffer);

        // update any foreign key enforcing
        fkEnforcer.reset();

        // update modification count so any active RowStates can keep themselves
        // up-to-date
        ++modCount;
    }

    /**
     * Skips the given number of names in the table buffer.
     */
    private static void skipNames(ByteBuffer tableBuffer, int count) {
        for (int i = 0; i < count; ++i) {
            ByteUtil.forward(tableBuffer, tableBuffer.getShort());
        }
    }

    /**
     * Loads the complete table definition with enough room for the data which the given updater is going to add. The
     * new length is already written to the buffer, its limit is still the original length.
     */
    private ByteBuffer loadCompleteTableDefinitionBufferForUpdate(TableUpdater mutator) throws IOException {
        // load complete table definition
        ByteBuffer tableBuffer = tableDefBufferH.withPage(getPageChannel(), tableDefPageNumber);
        tableBuffer = loadCompleteTableDefinitionBuffer(tableBuffer, mutator.getNextPages());

        // make sure the table buffer has enough room for the new info
        int addedLen = mutator.getAddedTdefLen();
        int origTdefLen = tableBuffer.getInt(8);
        mutator.setOrigTdefLen(origTdefLen);
        int newTdefLen = origTdefLen + addedLen;
        while (newTdefLen > tableBuffer.capacity()) {
            tableBuffer = expandTableBuffer(tableBuffer);
            tableBuffer.flip();
        }

        tableBuffer.limit(origTdefLen);

        // set new tdef length, which follows the 8 byte page header
        tableBuffer.position(8);
        tableBuffer.putInt(newTdefLen);

        return tableBuffer;
    }

    /**
     * Adds usage maps for this table, all of them on the same page. The number of maps must be small enough for that.
     *
     * @param numMaps       number of usage maps to add
     * @param firstUsedPage first page to record in each map, {@code null} to create empty maps
     * @return page number of the usage maps and row number of the first one
     */
    private Map.Entry<Integer, Integer> addUsageMaps(int numMaps, Integer firstUsedPage) throws IOException {
        JetFormat format = getFormat();
        PageChannel pageChannel = getPageChannel(); // NOPMD CloseResource - borrowed from Database, not owned/closed here
        int umapRowLength = format.OFFSET_USAGE_MAP_START + format.USAGE_MAP_TABLE_BYTE_LENGTH;
        int totalUmapSpaceUsage = getRowSpaceUsage(umapRowLength, format) * numMaps;
        int umapPageNumber = PageChannel.INVALID_PAGE_NUMBER;
        int firstRowNum = -1;
        int freeSpace = 0;

        // search currently known usage map buffers to find one with enough free
        // space (the numMaps should always be small enough to put them all on one
        // page). pages with free space will probably be newer pages (higher
        // numbers), so we sort in reverse order.
        Set<Integer> knownPages = new TreeSet<>(Collections.reverseOrder());
        collectUsageMapPages(knownPages);

        ByteBuffer umapBuf = pageChannel.createPageBuffer();
        for (Integer pageNum : knownPages) {
            pageChannel.readPage(umapBuf, pageNum);
            freeSpace = umapBuf.getShort(format.OFFSET_FREE_SPACE);
            if (freeSpace >= totalUmapSpaceUsage) {
                // found a page!
                umapPageNumber = pageNum;
                firstRowNum = getRowsOnDataPage(umapBuf, format);
                break;
            }
        }

        if (umapPageNumber == PageChannel.INVALID_PAGE_NUMBER) {

            // no existing page has enough free space, create a new one
            umapPageNumber = pageChannel.allocateNewPage();
            freeSpace = format.DATA_PAGE_INITIAL_FREE_SPACE;
            firstRowNum = 0;
            umapBuf = createUsageMapDefPage(pageChannel, freeSpace);
        }

        // write the actual usage map defs
        int rowStart = findRowEnd(umapBuf, firstRowNum, format) - umapRowLength;
        int umapRowNum = firstRowNum;
        for (int i = 0; i < numMaps; ++i) {
            umapBuf.putShort(getRowStartOffset(umapRowNum, format), (short) rowStart);
            umapBuf.put(rowStart, UsageMap.MAP_TYPE_INLINE);

            int dataOffset = rowStart + 1;
            if (firstUsedPage != null) {
                // an inline map starts with its first page number, followed by one bit per page.
                // set the bit of the first page
                umapBuf.putInt(dataOffset, firstUsedPage);
                dataOffset += 4;
                umapBuf.put(dataOffset, (byte) 1);
                dataOffset++;
            }

            // zero remaining row data
            ByteUtil.clearRange(umapBuf, dataOffset, rowStart + umapRowLength);

            rowStart -= umapRowLength;
            umapRowNum++;
        }

        // finish the page
        freeSpace -= totalUmapSpaceUsage;
        umapBuf.putShort(format.OFFSET_FREE_SPACE, (short) freeSpace);
        umapBuf.putShort(format.OFFSET_NUM_ROWS_ON_DATA_PAGE, (short) umapRowNum);
        pageChannel.writePage(umapBuf, umapPageNumber);

        return new AbstractMap.SimpleImmutableEntry<>(umapPageNumber, firstRowNum);
    }

    /**
     * Adds the numbers of all pages with usage maps of this table, its indexes and its columns to the given collection.
     */
    void collectUsageMapPages(Collection<Integer> pages) {
        pages.add(ownedPages.getTablePageNumber());
        pages.add(freeSpacePages.getTablePageNumber());

        for (IndexData idx : indexDatas) {
            idx.collectUsageMapPages(pages);
        }

        for (ColumnImpl col : columns) {
            col.collectUsageMapPages(pages);
        }
    }

    /**
     * Writes the header of a new table definition.
     *
     * @param creator           describes the new table
     * @param buffer            buffer to write to
     * @param totalTableDefSize length of the whole table definition in bytes
     */
    private static void writeTableDefinitionHeader(TableCreator creator, ByteBuffer buffer, int totalTableDefSize) {
        List<ColumnBuilder> columns = creator.getColumns();

        // Start writing the tdef
        writeTablePageHeader(buffer);
        buffer.putInt(totalTableDefSize); // Length of table def
        buffer.putInt(MAGIC_TABLE_NUMBER); // seemingly constant magic value
        buffer.putInt(0); // Number of rows
        buffer.putInt(0); // Last Autonumber
        buffer.put((byte) 1); // this makes autonumbering work in access
        for (int i = 0; i < 15; i++) { // Unknown
            buffer.put((byte) 0);
        }
        buffer.put(TYPE_USER); // Table type
        buffer.putShort((short) columns.size()); // Max columns a row will have
        buffer.putShort(ColumnImpl.countVariableLength(columns)); // Number of variable columns in table
        buffer.putShort((short) columns.size()); // Number of columns in table
        buffer.putInt(creator.getLogicalIndexCount()); // Number of logical indexes in table
        buffer.putInt(creator.getIndexCount()); // Number of indexes in table
        buffer.put((byte) 0); // Usage map row number
        ByteUtil.put3ByteInt(buffer, creator.getUmapPageNumber()); // Usage map page number
        buffer.put((byte) 1); // Free map row number
        ByteUtil.put3ByteInt(buffer, creator.getUmapPageNumber()); // Free map page number
    }

    /**
     * Writes the page header of a table definition page to the given buffer.
     */
    private static void writeTablePageHeader(ByteBuffer buffer) {
        buffer.put(PageTypes.TABLE_DEF); // Page type
        buffer.put((byte) 0x01); // Unknown
        buffer.put((byte) 0); // Unknown
        buffer.put((byte) 0); // Unknown
        buffer.putInt(0); // Next TDEF page pointer
    }

    /**
     * Writes the given name into the given buffer in the format as expected by {@link #readName}.
     */
    static void writeName(ByteBuffer buffer, String name, Charset charset) {
        ByteBuffer encName = ColumnImpl.encodeUncompressedText(name, charset);
        buffer.putShort((short) encName.remaining());
        buffer.put(encName);
    }

    /**
     * Creates and writes the usage maps of a new table. The map of owned pages is in row 0 and the map of pages with
     * free space in row 1, followed by the maps of the indexes.
     */
    private static void createUsageMapDefinitionBuffer(TableCreator creator) throws IOException {
        List<ColumnBuilder> lvalCols = creator.getLongValueColumns();

        // 2 table usage maps plus 1 for each index and 2 for each lval col
        int indexUmapEnd = 2 + creator.getIndexCount();
        int umapNum = indexUmapEnd + lvalCols.size() * 2;

        JetFormat format = creator.getFormat();
        int umapRowLength = format.OFFSET_USAGE_MAP_START + format.USAGE_MAP_TABLE_BYTE_LENGTH;
        int umapSpaceUsage = getRowSpaceUsage(umapRowLength, format);
        PageChannel pageChannel = creator.getPageChannel(); // NOPMD CloseResource - borrowed from Database, not owned/closed here
        int umapPageNumber = PageChannel.INVALID_PAGE_NUMBER;
        ByteBuffer umapBuf = null;
        int freeSpace = 0;
        int rowStart = 0;
        int umapRowNum = 0;

        for (int i = 0; i < umapNum; ++i) {

            if (umapBuf == null) {

                // need new page for usage maps
                if (umapPageNumber == PageChannel.INVALID_PAGE_NUMBER) {
                    // first umap page has already been reserved
                    umapPageNumber = creator.getUmapPageNumber();
                } else {
                    // need another umap page
                    umapPageNumber = creator.reservePageNumber();
                }

                freeSpace = format.DATA_PAGE_INITIAL_FREE_SPACE;

                umapBuf = createUsageMapDefPage(pageChannel, freeSpace);

                rowStart = findRowEnd(umapBuf, 0, format) - umapRowLength;
                umapRowNum = 0;
            }

            umapBuf.putShort(getRowStartOffset(umapRowNum, format), (short) rowStart);

            if (i == 0) {

                // table "owned pages" map definition
                umapBuf.put(rowStart, UsageMap.MAP_TYPE_REFERENCE);

            } else if (i == 1) {

                // table "free space pages" map definition
                umapBuf.put(rowStart, UsageMap.MAP_TYPE_INLINE);

            } else if (i < indexUmapEnd) {

                // index umap
                int indexIdx = i - 2;
                TableMutator.IndexDataState idxDataState = creator.getIndexDataStates().get(indexIdx);

                // allocate root page for the index
                int rootPageNumber = pageChannel.allocateNewPage();

                // stash info for later use
                idxDataState.setRootPageNumber(rootPageNumber);
                idxDataState.setUmapRowNumber((byte) umapRowNum);
                idxDataState.setUmapPageNumber(umapPageNumber);

                // index map definition, including initial root page
                umapBuf.put(rowStart, UsageMap.MAP_TYPE_INLINE);
                umapBuf.putInt(rowStart + 1, rootPageNumber);
                umapBuf.put(rowStart + 5, (byte) 1);

            } else {

                // long value column umaps
                int lvalColIdx = i - indexUmapEnd;
                int umapType = lvalColIdx % 2;
                lvalColIdx /= 2;

                ColumnBuilder lvalCol = lvalCols.get(lvalColIdx);
                TableMutator.ColumnState colState = creator.getColumnState(lvalCol);

                umapBuf.put(rowStart, UsageMap.MAP_TYPE_INLINE);

                if (umapType == 1 && umapPageNumber != colState.getUmapPageNumber()) {
                    // both usage maps of a column must be on the same page, but the first one is still
                    // on the previous page. write it again here and leave the old one unused
                    i--;
                    umapType = 0;
                }

                if (umapType == 0) {
                    // lval column "owned pages" usage map
                    colState.setUmapOwnedRowNumber((byte) umapRowNum);
                    colState.setUmapPageNumber(umapPageNumber);
                } else {
                    // lval column "free space pages" usage map (always on same page)
                    colState.setUmapFreeRowNumber((byte) umapRowNum);
                }
            }

            rowStart -= umapRowLength;
            freeSpace -= umapSpaceUsage;
            umapRowNum++;

            if (freeSpace <= umapSpaceUsage || i == umapNum - 1) {
                // finish current page
                umapBuf.putShort(format.OFFSET_FREE_SPACE, (short) freeSpace);
                umapBuf.putShort(format.OFFSET_NUM_ROWS_ON_DATA_PAGE, (short) umapRowNum);
                pageChannel.writePage(umapBuf, umapPageNumber);
                umapBuf = null;
            }
        }
    }

    /**
     * Creates the buffer for a new, empty page for usage maps.
     *
     * @param freeSpace free space to record in the page header, in bytes
     */
    private static ByteBuffer createUsageMapDefPage(PageChannel pageChannel, int freeSpace) {
        ByteBuffer umapBuf = pageChannel.createPageBuffer();
        umapBuf.put(PageTypes.DATA);
        umapBuf.put((byte) 0x1); // Unknown
        umapBuf.putShort((short) freeSpace); // Free space in page
        umapBuf.putInt(0); // Table definition
        umapBuf.putInt(0); // Unknown
        umapBuf.putShort((short) 0); // Number of records on this page
        return umapBuf;
    }

    /**
     * Returns a single buffer with the entire table definition, which may span several pages.
     *
     * @param tableBuffer buffer with the first page
     * @param pages       receives the numbers of the further pages, may be {@code null}
     */
    private ByteBuffer loadCompleteTableDefinitionBuffer(ByteBuffer tableBuffer, List<Integer> pages) throws IOException {
        int nextPage = tableBuffer.getInt(getFormat().OFFSET_NEXT_TABLE_DEF_PAGE);
        ByteBuffer nextPageBuffer = null;
        while (nextPage != 0) {
            if (pages != null) {
                pages.add(nextPage);
            }
            if (nextPageBuffer == null) {
                nextPageBuffer = getPageChannel().createPageBuffer();
            }
            getPageChannel().readPage(nextPageBuffer, nextPage);
            nextPage = nextPageBuffer.getInt(getFormat().OFFSET_NEXT_TABLE_DEF_PAGE);
            tableBuffer = expandTableBuffer(tableBuffer);
            // append the page without its 8 byte header
            tableBuffer.put(nextPageBuffer.array(), 8, getFormat().PAGE_SIZE - 8);
            tableBuffer.flip();
        }
        return tableBuffer;
    }

    /**
     * Copies the given buffer into a new one which has room for one more page of the table definition, without the 8
     * byte page header.
     */
    private ByteBuffer expandTableBuffer(ByteBuffer tableBuffer) {
        ByteBuffer newBuffer = PageChannel.createBuffer(tableBuffer.capacity() + getFormat().PAGE_SIZE - 8);
        newBuffer.put(tableBuffer);
        return newBuffer;
    }

    /**
     * Reads the columns from the table definition and initializes the column lists of this table.
     */
    private void readColumnDefinitions(ByteBuffer tableBuffer, short columnCount) throws IOException {
        int colOffset = getFormat().OFFSET_INDEX_DEF_BLOCK + indexCount * getFormat().SIZE_INDEX_DEFINITION;

        tableBuffer.position(colOffset + columnCount * getFormat().SIZE_COLUMN_HEADER);
        List<String> colNames = new ArrayList<>(columnCount);
        for (int i = 0; i < columnCount; i++) {
            colNames.add(readName(tableBuffer));
        }

        int dispIndex = 0;
        for (int i = 0; i < columnCount; i++) {
            ColumnImpl column = ColumnImpl.create(this, tableBuffer, colOffset + i * getFormat().SIZE_COLUMN_HEADER, colNames.get(i), dispIndex++);
            columns.add(column);
            if (column.isVariableLength()) {
                // the list of variable length columns has its own order, see below
                varColumns.add(column);
            }
        }

        Collections.sort(columns);
        initAutoNumberColumns();
        initCalculatedColumns();

        // the column index is the position of the value in a row array
        int colIdx = 0;
        for (ColumnImpl col : columns) {
            col.setColumnIndex(colIdx++);
        }

        // sort variable length columns based on their index into the variable
        // length offset table, because we will write the columns in this order
        varColumns.sort(VAR_LEN_COLUMN_COMPARATOR);
    }

    /**
     * Verifies that the column counts and sizes in the table definition cover the columns which are actually defined.
     * A damaged table definition can disagree, in which case writing a row would run off the end of the null mask, the
     * variable length offset table or the row buffer.
     * <p>
     * Rows can still be read from such a table, so this only records the problem, which is reported when a row write
     * is attempted.
     */
    private void validateColumnDefs() {
        int maxRowSize = getFormat().MAX_ROW_SIZE;

        for (ColumnImpl col : columns) {
            if (col.getColumnNumber() >= maxColumnCount) {
                setWriteDefError(String.format("column %s has number %d, which is outside the table column count %d",
                    col.getName(), col.getColumnNumber(), maxColumnCount));
            } else if (col.isVariableLength()) {
                if (col.getVarLenTableIndex() >= maxVarColumnCount) {
                    setWriteDefError(String.format("variable length column %s has offset index %d, which is outside the table variable length column count %d",
                        col.getName(), col.getVarLenTableIndex(), maxVarColumnCount));
                }
            } else if (col.getFixedDataOffset() + col.getLength() > maxRowSize) {
                setWriteDefError(String.format("fixed length column %s ends at offset %d, which is beyond the maximum row size %d",
                    col.getName(), col.getFixedDataOffset() + col.getLength(), maxRowSize));
            }
        }
    }

    /**
     * Records the first inconsistency found by {@link #validateColumnDefs}.
     *
     * @param reason description of the inconsistency
     */
    private void setWriteDefError(String reason) {
        if (writeDefError != null) {
            return;
        }
        writeDefError = String.format("Table definition is corrupt, %s", reason);
        LOGGER.log(Level.WARNING, () -> withErrorContext(String.format("%s. Table is read-only", writeDefError)));
    }

    /**
     * Reads the index datas and logical indexes from the table definition. The indexes are sorted by number.
     */
    private void readIndexDefinitions(ByteBuffer tableBuffer) throws IOException {
        // read index column information
        for (int i = 0; i < indexCount; i++) {
            IndexData idxData = indexDatas.get(i);
            idxData.read(tableBuffer, columns);
            // keep track of all columns involved in indexes
            for (IndexData.ColumnDescriptor iCol : idxData.getColumns()) {
                indexColumns.add(iCol.getColumn());
            }
        }

        // read logical index info (may be more logical indexes than index datas)
        for (int i = 0; i < logicalIndexCount; i++) {
            indexes.add(new IndexImpl(tableBuffer, indexDatas, getFormat()));
        }

        // read logical index names
        for (int i = 0; i < logicalIndexCount; i++) {
            indexes.get(i).setName(readName(tableBuffer));
        }

        Collections.sort(indexes);
    }

    /**
     * Reads the usage maps of a single column from the current position of the buffer. Invalid usage maps are logged
     * and ignored.
     *
     * @return {@code false} if the end of the list was reached, {@code true} otherwise
     */
    private boolean readColumnUsageMaps(ByteBuffer tableBuffer) throws IOException {
        short umapColNum = tableBuffer.getShort();
        if (umapColNum == IndexData.COLUMN_UNUSED) {
            return false;
        }

        int pos = tableBuffer.position();
        UsageMap colOwnedPages;
        UsageMap colFreeSpacePages;
        try {
            colOwnedPages = UsageMap.read(getDatabase(), tableBuffer);
            colFreeSpacePages = UsageMap.read(getDatabase(), tableBuffer);
        } catch (IllegalStateException ex) {
            // ignore invalid usage map info and continue after both references
            colOwnedPages = null;
            colFreeSpacePages = null;
            tableBuffer.position(pos + 8);
            LOGGER.log(Level.WARNING, withErrorContext("Invalid column " + umapColNum + " usage map definition: " + ex));
        }

        for (ColumnImpl col : columns) {
            if (col.getColumnNumber() == umapColNum) {
                col.setUsageMaps(colOwnedPages, colFreeSpacePages);
                break;
            }
        }

        return true;
    }

    /**
     * Writes a data page to disk. Clears the add row buffer if it holds an outdated copy of this page.
     */
    private void writeDataPage(ByteBuffer pageBuffer, int pageNumber) throws IOException {
        // write the page data
        getPageChannel().writePage(pageBuffer, pageNumber);

        // possibly invalidate the add row buffer if a different data buffer is
        // being written (e.g. this happens during deleteRow)
        addRowBufferH.possiblyInvalidate(pageNumber, pageBuffer);

        // update modification count so any active RowStates can keep themselves
        // up-to-date
        ++modCount;
    }

    /**
     * Returns a name read from the buffer at the current position. The expected name format is the name length followed
     * by the name encoded using the {@link JetFormat#CHARSET}
     */
    private String readName(ByteBuffer buffer) {
        int nameLength = readNameLength(buffer);
        byte[] nameBytes = ByteUtil.getBytes(buffer, nameLength);
        return ColumnImpl.decodeUncompressedText(nameBytes, getDatabase().getCharset());
    }

    /**
     * Returns a name length read from the buffer at the current position.
     */
    private int readNameLength(ByteBuffer buffer) {
        return ByteUtil.getUnsignedVarInt(buffer, getFormat().SIZE_NAME_LENGTH);
    }

    @Override
    public Object[] asRow(Map<String, ?> rowMap) {
        return asRow(rowMap, null, false);
    }

    /**
     * Converts a map of columnName -&gt; columnValue to an array of row values.
     */
    private Object[] asRow(Map<String, ?> rowMap, Object defaultValue, boolean returnRowId) {
        int len = columns.size();
        if (returnRowId) {
            len++;
        }
        Object[] row = new Object[len];
        if (defaultValue != null) {
            Arrays.fill(row, defaultValue);
        }
        if (returnRowId) {
            row[len - 1] = ColumnImpl.RETURN_ROW_ID;
        }
        if (rowMap == null) {
            return row;
        }
        for (ColumnImpl col : columns) {
            if (rowMap.containsKey(col.getName())) {
                col.setRowValue(row, col.getRowValue(rowMap));
            }
        }
        return row;
    }

    /**
     * Converts a map of columnName -&gt; columnValue to an array of row values appropriate for a call to
     * {@link #addRow(Object...)}, where the generated RowId will be an extra value at the end of the array.
     *
     * @see ColumnImpl#RETURN_ROW_ID
     */
    public Object[] asRowWithRowId(Map<String, ?> rowMap) {
        return asRow(rowMap, null, true);
    }

    @Override
    public Object[] asUpdateRow(Map<String, ?> rowMap) {
        return asRow(rowMap, Column.KEEP_VALUE, false);
    }

    /**
     * Returns the generated RowId from a row of values created via {@link #asRowWithRowId}.
     */
    public RowId getRowId(Object[] row) {
        return (RowId) row[columns.size()];
    }

    @Override
    public Object[] addRow(Object... row) throws IOException {
        return addRows(Collections.singletonList(row), false).get(0);
    }

    @Override
    public <M extends Map<String, Object>> M addRowFromMap(M row) throws IOException {
        Object[] rowValues = asRow(row);

        addRow(rowValues);

        returnRowValues(row, rowValues, columns);
        return row;
    }

    @Override
    public List<? extends Object[]> addRows(List<? extends Object[]> rows) throws IOException {
        return addRows(rows, true);
    }

    /**
     * Adds rows to this table. Data pages are written whenever one is full and after the last row.
     *
     * @param rows         row values
     * @param isBatchWrite {@code true} to report a failure as {@link BatchUpdateException} with the number of rows
     *                     written before it, {@code false} to throw the original exception
     * @return the given rows, or a copy if a row was too short or not an {@code Object[]}
     */
    protected List<? extends Object[]> addRows(List<? extends Object[]> rows, final boolean isBatchWrite) throws IOException {
        if (rows.isEmpty()) {
            return rows;
        }

        getPageChannel().startWrite();
        try {

            ByteBuffer dataPage = null;
            int pageNumber = PageChannel.INVALID_PAGE_NUMBER;
            int updateCount = 0;
            int autoNumAssignCount = 0;
            WriteRowState writeRowState = !autoNumColumns.isEmpty() ? new WriteRowState() : null;
            try {

                List<Object[]> dupeRows = null;
                final int numCols = columns.size();
                for (int i = 0; i < rows.size(); i++) {

                    // we need to make sure the row is the right length and is an
                    // Object[] (fill with null if too short). note, if the row is
                    // copied the caller will not be able to access any generated
                    // auto-number value, but if they need that info they should use a
                    // row array of the right size/type!
                    Object[] row = rows.get(i);
                    if (row.length < numCols || row.getClass() != Object[].class) {
                        row = dupeRow(row, numCols);
                        // copy the input rows to a modifiable list so we can update the
                        // elements
                        if (dupeRows == null) {
                            dupeRows = new ArrayList<>(rows);
                            rows = dupeRows;
                        }
                        // we copied the row, so put the copy back into the rows list
                        dupeRows.set(i, row);
                    }

                    // fill in default values and validate the input
                    for (ColumnImpl column : columns) {
                        if (!column.isAutoNumber()) {
                            Object val = column.getRowValue(row);
                            if (val == null) {
                                val = column.generateDefaultValue();
                            }
                            // pass input value through column validator
                            column.setRowValue(row, column.validate(val));
                        }
                    }

                    // fill in autonumbers
                    handleAutoNumbersForAdd(row, writeRowState);
                    autoNumAssignCount++;

                    // need to assign calculated values after all the other fields are
                    // filled in but before final validation
                    calcColEval.calculate(row);

                    // run row validation if enabled
                    if (rowValidator != null) {
                        rowValidator.validate(row);
                    }

                    // write the row of data to a temporary buffer
                    ByteBuffer rowData = createRow(row, writeRowBufferH.getPageBuffer(getPageChannel()));

                    int rowSize = rowData.remaining();
                    if (rowSize > getFormat().MAX_ROW_SIZE) {
                        throw new InvalidValueException(withErrorContext(String.format("Row size %s is too large (%s)", rowSize, getFormat().MAX_ROW_SIZE)));
                    }

                    // get page with space
                    dataPage = findFreeRowSpace(rowSize, dataPage, pageNumber);
                    pageNumber = addRowBufferH.getPageNumber();

                    // determine where this row will end up on the page
                    int rowNum = getRowsOnDataPage(dataPage, getFormat());

                    RowIdImpl rowId = new RowIdImpl(pageNumber, rowNum);

                    // before we actually write the row data, we verify all the database
                    // constraints.
                    if (!indexDatas.isEmpty()) {

                        IndexData.PendingChange idxChange = null;
                        try {

                            // handle foreign keys before adding to table
                            fkEnforcer.addRow(row);

                            // prepare index updates
                            for (IndexData indexData : indexDatas) {
                                idxChange = indexData.prepareAddRow(row, rowId, idxChange);
                            }

                            // complete index updates
                            IndexData.commitAll(idxChange);

                        } catch (ConstraintViolationException ex) {
                            IndexData.rollbackAll(idxChange);
                            throw ex;
                        }
                    }

                    // we have satisfied all the constraints, write the row
                    addDataPageRow(dataPage, rowSize, getFormat(), 0);
                    dataPage.put(rowData);

                    // return rowId if desired
                    if (row.length > numCols && row[numCols] == ColumnImpl.RETURN_ROW_ID) {
                        row[numCols] = rowId;
                    }

                    updateCount++;
                }

                writeDataPage(dataPage, pageNumber);

                // update tdef page
                updateTableDefinition(rows.size());

            } catch (Exception ex2) {

                boolean isWriteFailure = isWriteFailure(ex2);

                if (!isWriteFailure && autoNumAssignCount > updateCount) {
                    // we assigned some autonumbers which won't get written. attempt to
                    // recover them so we don't get ugly "holes"
                    restoreAutoNumbersFromAdd(rows.get(autoNumAssignCount - 1));
                }

                if (!isBatchWrite) {
                    // just re-throw the original exception
                    if (ex2 instanceof IOException) {
                        throw (IOException) ex2;
                    }
                    throw (RuntimeException) ex2;
                }

                // attempt to resolve a partial batch write
                if (isWriteFailure) {

                    // we don't really know the status of any of the rows, so clear the
                    // update count
                    updateCount = 0;

                } else if (updateCount > 0) {

                    // the rows before the failed one are fine, attempt to write them to disk
                    try {

                        writeDataPage(dataPage, pageNumber);

                        // update tdef page
                        updateTableDefinition(updateCount);

                    } catch (Exception ex) {
                        // the flush failure is "worse" as it implies possible database
                        // corruption (failed write vs. a row failure which was not a
                        // write failure). we don't know the status of any rows at this
                        // point (and the original failure is probably irrelevant)
                        LOGGER.log(Level.WARNING, withErrorContext("Secondary row failure which preceded the write failure"), ex2);
                        updateCount = 0;
                        ex2 = ex;
                    }
                }

                throw new BatchUpdateException(updateCount, withErrorContext("Failed adding rows"), ex2);
            }

        } finally {
            getPageChannel().finishWrite();
        }

        return rows;
    }

    @Override
    public <M extends Map<String, Object>> List<M> addRowsFromMaps(List<M> rows) throws IOException {
        List<Object[]> rowValuesList = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            rowValuesList.add(asRow(row));
        }

        addRows(rowValuesList);

        for (int i = 0; i < rowValuesList.size(); ++i) {
            Map<String, Object> row = rows.get(i);
            Object[] rowValues = rowValuesList.get(i);
            returnRowValues(row, rowValues, columns);
        }
        return rows;
    }

    /**
     * Copies the values of the given columns from the array into the map.
     */
    private static void returnRowValues(Map<String, Object> row, Object[] rowValues, List<ColumnImpl> cols) {
        for (ColumnImpl col : cols) {
            col.setRowValue(row, col.getRowValue(rowValues));
        }
    }

    /**
     * Checks whether writing to the file failed, i.e. whether the exception or one of its causes is an
     * {@link IOException} other than {@link JackcessException}.
     */
    private static boolean isWriteFailure(Throwable t) {
        while (t != null) {
            if (t instanceof IOException && !(t instanceof JackcessException)) {
                return true;
            }
            t = t.getCause();
        }
        // some other sort of exception which is not a write failure
        return false;
    }

    @Override
    public Row updateRow(Row row) throws IOException {
        return updateRowFromMap(getDefaultCursor().getRowState(), (RowIdImpl) row.getId(), row);
    }

    /**
     * Updates the row with the given id, which must have been returned from this table.
     *
     * @return the given row, updated with the current row values
     * @throws IllegalArgumentException if the given row is not valid
     * @throws IllegalStateException    if the given row is deleted
     */
    public Object[] updateRow(RowId rowId, Object... row) throws IOException {
        return updateRow(getDefaultCursor().getRowState(), (RowIdImpl) rowId, row);
    }

    /**
     * Updates the row for the given rowId and all indexes. Foreign keys are enforced first, which may change rows in
     * other tables. Columns set to {@link Column#KEEP_VALUE} keep their value.
     *
     * @return the row with the current values, a new array if the given one is too short or not an {@code Object[]}
     */
    public Object[] updateRow(RowState rowState, RowIdImpl rowId, Object... row) throws IOException {
        requireValidRowId(rowId);

        getPageChannel().startWrite();
        try {

            // ensure that the relevant row state is up-to-date
            ByteBuffer rowBuffer = positionAtRowData(rowState, rowId);
            requireNonDeletedRow(rowState, rowId);
            if (rowBuffer == null) {
                throw new IllegalStateException(withErrorContext("Unable to position at row data for " + rowId));
            }
            int oldRowSize = rowBuffer.remaining();

            // we need to make sure the row is the right length & type (fill with
            // null if too short).
            if (row.length < columns.size() || row.getClass() != Object[].class) {
                row = dupeRow(row, columns.size());
            }

            // hang on to the raw values of var length columns we are "keeping". this
            // will allow us to re-use pre-written var length data, which can save
            // space for things like long value columns. starts out as the shared empty
            // map (createRow() always expects a non-null map) and is only swapped for a
            // real, mutable HashMap on the first KEEP_VALUE column, since most callers
            // (e.g. read-modify-write via a fully populated Row) never hit one.
            Map<ColumnImpl, byte[]> keepRawVarValues = Collections.emptyMap();
            boolean keepRawVarValuesInitialized = false;

            // determine the new value of each column and validate it if it has changed
            for (ColumnImpl column : columns) {

                if (column.isAutoNumber()) {
                    // handle these separately (below)
                    continue;
                }

                Object rowValue = column.getRowValue(row);
                if (rowValue == Column.KEEP_VALUE) {

                    if (!keepRawVarValuesInitialized && !varColumns.isEmpty()) {
                        keepRawVarValues = new HashMap<>();
                        keepRawVarValuesInitialized = true;
                    }

                    // fill in any "keep value" fields (restore old value)
                    rowValue = getRowColumn(getFormat(), rowBuffer, column, rowState, keepRawVarValues);

                } else {

                    // set oldValue to something that could not possibly be a real value
                    Object oldValue;
                    if (indexColumns.contains(column)) {
                        // read (old) row value to help update indexes
                        oldValue = getRowColumn(getFormat(), rowBuffer, column, rowState, null);
                    } else {
                        oldValue = rowState.withRowCacheValue(column.getColumnIndex());
                    }

                    // if the old value was passed back in, we don't need to validate
                    if (oldValue != rowValue) { // NOPMD CompareObjectsWithEquals - intentional identity check: caller echoed back the exact same (unchanged) reference
                        // pass input value through column validator
                        rowValue = column.validate(rowValue);
                    }
                }

                column.setRowValue(row, rowValue);
            }

            // fill in autonumbers
            handleAutoNumbersForUpdate(row, rowBuffer, rowState);

            // need to assign calculated values after all the other fields are
            // filled in but before final validation
            calcColEval.calculate(row);

            // run row validation if enabled
            if (rowValidator != null) {
                rowValidator.validate(row);
            }

            // generate new row bytes
            ByteBuffer newRowData = createRow(row, writeRowBufferH.getPageBuffer(getPageChannel()), oldRowSize, keepRawVarValues);

            if (newRowData.limit() > getFormat().MAX_ROW_SIZE) {
                throw new InvalidValueException(withErrorContext(String.format("Row size %s is too large (%s)", newRowData.limit(), getFormat().MAX_ROW_SIZE)));
            }

            if (!indexDatas.isEmpty()) {

                IndexData.PendingChange idxChange = null;
                try {

                    Object[] oldRowValues = rowState.getRowCacheValues();

                    // check foreign keys before actually updating
                    fkEnforcer.updateRow(rowId, oldRowValues, row);

                    // prepare index updates
                    for (IndexData indexData : indexDatas) {
                        idxChange = indexData.prepareUpdateRow(oldRowValues, rowId, row, idxChange);
                    }

                    // complete index updates
                    IndexData.commitAll(idxChange);

                } catch (ConstraintViolationException ex) {
                    IndexData.rollbackAll(idxChange);
                    throw ex;
                }
            }

            // see if we can squeeze the new row data into the existing row
            rowBuffer.reset();
            int rowSize = newRowData.remaining();

            ByteBuffer dataPage;
            int pageNumber;

            if (oldRowSize >= rowSize) {

                // the new data fits into the space of the old row
                rowBuffer.put(newRowData);

                // grab the page we just updated
                dataPage = rowState.getFinalPage();
                pageNumber = rowState.getFinalRowId().getPageNumber();

            } else {

                // the row has grown, so its data must go to other free space
                dataPage = findFreeRowSpace(rowSize, null, PageChannel.INVALID_PAGE_NUMBER);
                pageNumber = addRowBufferH.getPageNumber();

                RowIdImpl headerRowId = rowState.getHeaderRowId();
                ByteBuffer headerPage = rowState.getHeaderPage();
                if (pageNumber == headerRowId.getPageNumber()) {
                    // new row is on the same page as header row, share page
                    dataPage = headerPage;
                }

                // write out the new row data (set the deleted flag on the new data row
                // so that it is ignored during normal table traversal)
                int rowNum = addDataPageRow(dataPage, rowSize, getFormat(), DELETED_ROW_MASK);
                dataPage.put(newRowData);

                // write the overflow info into the header row and clear out the
                // remaining header data
                rowBuffer = PageChannel.narrowBuffer(headerPage, findRowStart(headerPage, headerRowId.getRowNumber(), getFormat()), findRowEnd(headerPage, headerRowId.getRowNumber(), getFormat()));
                rowBuffer.put((byte) rowNum);
                ByteUtil.put3ByteInt(rowBuffer, pageNumber);
                ByteUtil.clearRemaining(rowBuffer);

                // set the overflow flag on the header row
                int headerRowIndex = getRowStartOffset(headerRowId.getRowNumber(), getFormat());
                headerPage.putShort(headerRowIndex, (short) (headerPage.getShort(headerRowIndex) | OVERFLOW_ROW_MASK));
                if (pageNumber != headerRowId.getPageNumber()) {
                    writeDataPage(headerPage, headerRowId.getPageNumber());
                }
            }

            writeDataPage(dataPage, pageNumber);

            updateTableDefinition(0);

        } finally {
            getPageChannel().finishWrite();
        }

        return row;
    }

    /**
     * Updates a single column of the row with the given id, which must have been returned from this table.
     *
     * @throws IllegalArgumentException if the given row is not valid
     * @throws IllegalStateException    if the given row is deleted
     */
    public void updateValue(Column column, RowId rowId, Object value) throws IOException {
        Object[] row = new Object[columns.size()];
        Arrays.fill(row, Column.KEEP_VALUE);
        column.setRowValue(row, value);

        updateRow(rowId, row);
    }

    /**
     * Updates the row for the given rowId with the values from the map. Columns missing in the map keep their value.
     *
     * @return the given map, updated with the current row values
     */
    public <M extends Map<String, Object>> M updateRowFromMap(RowState rowState, RowIdImpl rowId, M row) throws IOException {
        Object[] rowValues = updateRow(rowState, rowId, asUpdateRow(row));
        returnRowValues(row, rowValues, columns);
        return row;
    }

    /**
     * Returns a data page with room for a row of the given size. Creates a new page if the given page, or the last page
     * with free space, is too full.
     *
     * @param rowSize    size of the row in bytes
     * @param dataPage   page which is currently being filled, {@code null} to look for one. It is written to disk if
     *                   the row does not fit.
     * @param pageNumber number of the given page
     * @return page to add the row to, its number is available from the add row buffer
     */
    private ByteBuffer findFreeRowSpace(int rowSize, ByteBuffer dataPage, int pageNumber) throws IOException {
        // assume incoming page is modified
        boolean modifiedPage = true;

        if (dataPage == null) {

            // find owned page w/ free space
            dataPage = findFreeRowSpace(ownedPages, freeSpacePages, addRowBufferH);

            if (dataPage == null) {
                // there is no data page with free space, create a new one
                return newDataPage();
            }

            // found a page, see if it will work
            pageNumber = addRowBufferH.getPageNumber();
            // since we just loaded this page, it is not yet modified
            modifiedPage = false;
        }

        if (!rowFitsOnDataPage(rowSize, dataPage, getFormat())) {

            // the page is too full for this row. write it if necessary and create a new one
            if (modifiedPage) {
                writeDataPage(dataPage, pageNumber);
            }
            freeSpacePages.removePageNumber(pageNumber);

            dataPage = newDataPage();
        }

        return dataPage;
    }

    /**
     * Searches backwards for the last data page which is listed as having free space. Does not check how much space is
     * left.
     *
     * @return the page, {@code null} if there is none
     */
    static ByteBuffer findFreeRowSpace(UsageMap ownedPages, UsageMap freeSpacePages, TempPageHolder rowBufferH) throws IOException {
        // take the last data page with free space, earlier pages are not considered
        UsageMap.PageCursor revPageCursor = ownedPages.cursor();
        revPageCursor.afterLast();
        while (true) {
            int tmpPageNumber = revPageCursor.getPreviousPage();
            if (tmpPageNumber < 0) {
                break;
            }
            // only use if actually listed in free space pages
            if (!freeSpacePages.containsPageNumber(tmpPageNumber)) {
                continue;
            }
            ByteBuffer dataPage = rowBufferH.withPage(ownedPages.getPageChannel(), tmpPageNumber);
            if (dataPage.get() == PageTypes.DATA) {
                // found last data page with free space
                return dataPage;
            }
        }

        return null;
    }

    /**
     * Writes the row count, autonumbers and index changes to disk after rows were modified.
     *
     * @param rowCountInc number of rows added, negative if rows were deleted
     */
    private void updateTableDefinition(int rowCountInc) throws IOException {
        // load table definition
        ByteBuffer tdefPage = tableDefBufferH.withPage(getPageChannel(), tableDefPageNumber);

        // make sure rowcount and autonumber are up-to-date
        rowCount += rowCountInc;
        tdefPage.putInt(getFormat().OFFSET_NUM_ROWS, rowCount);
        tdefPage.putInt(getFormat().OFFSET_NEXT_AUTO_NUMBER, lastLongAutoNumber);
        int ctypeOff = getFormat().OFFSET_NEXT_COMPLEX_AUTO_NUMBER;
        if (ctypeOff >= 0) {
            tdefPage.putInt(ctypeOff, lastComplexTypeAutoNumber);
        }

        // write any index changes
        for (IndexData indexData : indexDatas) {
            // write the unique entry count for the index to the table definition
            // page
            tdefPage.putInt(indexData.getUniqueEntryCountOffset(), indexData.getUniqueEntryCount());
            // write the entry page for the index
            indexData.update();
        }

        // write modified table definition
        getPageChannel().writePage(tdefPage, tableDefPageNumber);
    }

    /**
     * Creates an empty data page and adds it to the usage maps of this table.
     *
     * @return the new page, its number is available from the add row buffer
     */
    private ByteBuffer newDataPage() throws IOException {
        ByteBuffer dataPage = addRowBufferH.withNewPage(getPageChannel());
        dataPage.put(PageTypes.DATA); // Page type
        dataPage.put((byte) 1); // Unknown
        dataPage.putShort((short) getFormat().DATA_PAGE_INITIAL_FREE_SPACE); // Free space in this page
        dataPage.putInt(tableDefPageNumber); // Page pointer to table definition
        dataPage.putInt(0); // Unknown
        dataPage.putShort((short) 0); // Number of rows on this page
        int pageNumber = addRowBufferH.getPageNumber();
        getPageChannel().writePage(dataPage, pageNumber);
        ownedPages.addPageNumber(pageNumber);
        freeSpacePages.addPageNumber(pageNumber);
        return dataPage;
    }

    /**
     * Serializes a row into a byte buffer. Exposed for unit tests.
     */
    protected ByteBuffer createRow(Object[] rowArray, ByteBuffer buffer) throws IOException {
        return createRow(rowArray, buffer, 0, Collections.emptyMap());
    }

    /**
     * Serializes a row into a byte buffer.
     *
     * @param rowArray     row data, expected to have the correct length for this table
     * @param buffer       buffer to write the row data to
     * @param minRowSize   minimum size of the resulting row
     * @param rawVarValues already serialized values of variable length columns, which are reused instead of writing
     *                     them again
     * @return the given buffer, filled with the row data
     */
    private ByteBuffer createRow(Object[] rowArray, ByteBuffer buffer, int minRowSize, Map<ColumnImpl, byte[]> rawVarValues) throws IOException {
        if (writeDefError != null) {
            // we cannot lay out a row without a table definition which matches the columns
            throw new JackcessException(withErrorContext(writeDefError));
        }

        buffer.putShort(maxColumnCount);
        NullMask nullMask = new NullMask(maxColumnCount);

        // fixed length column data comes first
        int fixedDataStart = buffer.position();
        int fixedDataEnd = fixedDataStart;
        for (ColumnImpl col : columns) {

            if (col.isVariableLength()) {
                continue;
            }

            Object rowValue = col.getRowValue(rowArray);

            if (col.storeInNullMask()) {

                // a boolean is stored as its null mask bit and has no data of its own
                if (col.writeToNullMask(rowValue)) {
                    nullMask.markNotNull(col);
                }
                rowValue = null;
            }

            if (rowValue != null) {

                // we have a value to write
                nullMask.markNotNull(col);

                // remainingRowLength is ignored when writing fixed length data
                buffer.position(fixedDataStart + col.getFixedDataOffset());
                buffer.put(col.write(rowValue, 0));
            }

            // always insert space for the entire fixed data column length
            // (including null values), Access expects the row to always be at least
            // big enough to hold all fixed values
            buffer.position(fixedDataStart + col.getFixedDataOffset() + col.getLength());

            // keep track of the end of fixed data
            if (buffer.position() > fixedDataEnd) {
                fixedDataEnd = buffer.position();
            }

        }

        // reposition at end of fixed data
        buffer.position(fixedDataEnd);

        // only need this info if this table contains any var length data
        if (maxVarColumnCount > 0) {

            int maxRowSize = getFormat().MAX_ROW_SIZE;

            // figure out how much space remains for var length data. first,
            // account for already written space
            maxRowSize -= buffer.position();
            // now, account for the trailer: end of data offset (2 bytes), one offset per
            // variable length column, number of these columns (2 bytes) and null mask
            int trailerSize = nullMask.byteSize() + 4 + maxVarColumnCount * 2;
            maxRowSize -= trailerSize;

            // for each non-null long value column we need to reserve a small
            // amount of space so that we don't end up running out of row space
            // later by being too greedy
            for (ColumnImpl varCol : varColumns) {
                if (varCol.getType().isLongValue() && varCol.getRowValue(rowArray) != null) {
                    maxRowSize -= getFormat().SIZE_LONG_VALUE_DEF;
                }
            }

            // now write out variable length column data
            short[] varColumnOffsets = new short[maxVarColumnCount];
            int varColumnOffsetsIndex = 0;
            for (ColumnImpl varCol : varColumns) {
                if (varCol.getVarLenTableIndex() >= varColumnOffsets.length) {
                    // this indicates an inconsistency between the number of variable
                    // length columns recorded in the table definition and the actual
                    // columns present (e.g. a corrupted table definition); fail with a
                    // clear, checked exception instead of an opaque
                    // ArrayIndexOutOfBoundsException
                    throw new JackcessException(withErrorContext(
                        "Table definition is inconsistent: variable length column " + varCol.getName()
                            + " has an out of range column offset index; the table definition may be corrupted"));
                }

                short offset = (short) buffer.position();
                Object rowValue = varCol.getRowValue(rowArray);
                if (rowValue != null) {
                    // we have a value
                    nullMask.markNotNull(varCol);

                    byte[] rawValue = rawVarValues.get(varCol);
                    ByteBuffer varDataBuf;
                    if (rawValue != null && rawValue.length <= maxRowSize) {
                        // save time and potentially db space, re-use raw value
                        varDataBuf = ByteBuffer.wrap(rawValue);
                    } else {
                        // write column value
                        varDataBuf = varCol.write(rowValue, maxRowSize);
                    }

                    maxRowSize -= varDataBuf.remaining();
                    if (varCol.getType().isLongValue()) {
                        // we already accounted for some amount of the long value data
                        // above. add that space back so we don't double count
                        maxRowSize += getFormat().SIZE_LONG_VALUE_DEF;
                    }
                    try {
                        buffer.put(varDataBuf);
                    } catch (BufferOverflowException ex) {
                        // if the data is too big for the buffer, then we have gone over
                        // the max row size
                        throw new InvalidValueException(withErrorContext(String.format("Row size %s is too large", buffer.limit())));
                    }
                }

                // we do a loop here so that we fill in offsets for deleted columns
                while (varColumnOffsetsIndex <= varCol.getVarLenTableIndex()) {
                    varColumnOffsets[varColumnOffsetsIndex++] = offset;
                }
            }

            // fill in offsets for any remaining deleted columns
            while (varColumnOffsetsIndex < varColumnOffsets.length) {
                varColumnOffsets[varColumnOffsetsIndex++] = (short) buffer.position();
            }

            // record where we stopped writing
            int eod = buffer.position();

            // insert padding if necessary
            padRowBuffer(buffer, minRowSize, trailerSize);

            buffer.putShort((short) eod); // end of data

            try {
                // now write out the variable length offsets, in reverse order
                for (int i = maxVarColumnCount - 1; i >= 0; i--) {
                    buffer.putShort(varColumnOffsets[i]);
                }
                buffer.putShort(maxVarColumnCount); // number of variable length columns
            } catch (BufferOverflowException ex) {
                // if the data is too big for the buffer, then we have gone over the max row size
                throw new InvalidValueException(withErrorContext(String.format("Row size %s is too large", buffer.limit())));
            }

        } else {

            // insert padding for row w/ no var cols
            padRowBuffer(buffer, minRowSize, nullMask.byteSize());
        }

        nullMask.write(buffer); // Null mask
        buffer.flip();
        return buffer;
    }

    /**
     * Fill in all autonumber column values for add.
     */
    private void handleAutoNumbersForAdd(Object[] row, WriteRowState writeRowState) throws IOException {
        if (autoNumColumns.isEmpty()) {
            return;
        }

        boolean enableInsert = isAllowAutoNumberInsert();
        writeRowState.resetAutoNumber();
        for (ColumnImpl col : autoNumColumns) {

            // ignore input row value, generate the next number (unless inserting is
            // explicitly enabled)
            Object inRowValue = getInputAutoNumberRowValue(enableInsert, col, row);

            ColumnImpl.AutoNumberGenerator autoNumGen = col.getAutoNumberGenerator();
            Object rowValue = inRowValue == null ? autoNumGen.getNext(writeRowState) : autoNumGen.handleInsert(writeRowState, inRowValue);

            col.setRowValue(row, rowValue);
        }
    }

    /**
     * Fill in all autonumber column values for update.
     */
    private void handleAutoNumbersForUpdate(Object[] row, ByteBuffer rowBuffer, RowState rowState) throws IOException {
        if (autoNumColumns.isEmpty()) {
            return;
        }

        boolean enableInsert = isAllowAutoNumberInsert();
        rowState.resetAutoNumber();
        for (ColumnImpl col : autoNumColumns) {

            // ignore input row value, use original row value (unless explicitly
            // enabled)
            Object inRowValue = getInputAutoNumberRowValue(enableInsert, col, row);

            Object rowValue = inRowValue == null ? getRowColumn(getFormat(), rowBuffer, col, rowState, null) : col.getAutoNumberGenerator().handleInsert(rowState, inRowValue);

            col.setRowValue(row, rowValue);
        }
    }

    /**
     * Returns the value given for an autonumber column, {@code null} if none was given or if inserting autonumbers is
     * not enabled.
     */
    private static Object getInputAutoNumberRowValue(boolean enableInsert, ColumnImpl col, Object[] row) {
        if (!enableInsert) {
            return null;
        }

        Object inRowValue = col.getRowValue(row);
        if (inRowValue == Column.KEEP_VALUE || inRowValue == Column.AUTO_NUMBER) {
            // these "special" values both behave like nothing was given
            inRowValue = null;
        }
        return inRowValue;
    }

    /**
     * Takes back the autonumbers assigned to a row which could not be added, so that they are used again.
     */
    private void restoreAutoNumbersFromAdd(Object[] row) {
        if (autoNumColumns.isEmpty()) {
            return;
        }

        for (ColumnImpl col : autoNumColumns) {
            // restore the last value from the row
            col.getAutoNumberGenerator().restoreLast(col.getRowValue(row));
        }
    }

    /**
     * Fills the row with zeros up to the minimum size.
     *
     * @param buffer      buffer positioned after the row data written so far
     * @param minRowSize  minimum size of the whole row in bytes
     * @param trailerSize number of bytes which will still be written after the padding
     */
    private static void padRowBuffer(ByteBuffer buffer, int minRowSize, int trailerSize) {
        int pos = buffer.position();
        if (pos + trailerSize < minRowSize) {
            // pad the row to get to the min byte size
            int padSize = minRowSize - (pos + trailerSize);
            ByteUtil.clearRange(buffer, pos, pos + padSize);
            ByteUtil.forward(buffer, padSize);
        }
    }

    @Override
    public int getRowCount() {
        return rowCount;
    }

    /**
     * Increments the last long autonumber and returns the new value.
     */
    int getNextLongAutoNumber() {
        // note, the saved value is the last one handed out, so pre-increment
        return ++lastLongAutoNumber;
    }

    /**
     * Returns the last long autonumber handed out, without changing it.
     */
    int getLastLongAutoNumber() {
        return lastLongAutoNumber;
    }

    /**
     * Raises the last long autonumber to the given value if that is higher.
     */
    void adjustLongAutoNumber(int inLongAutoNumber) {
        if (inLongAutoNumber > lastLongAutoNumber) {
            lastLongAutoNumber = inLongAutoNumber;
        }
    }

    /**
     * Takes back the given long autonumber, so that it is handed out again next.
     */
    void restoreLastLongAutoNumber(int newLastLongAutoNumber) {
        // the given number was handed out but not used, so the one before it is the last
        lastLongAutoNumber = newLastLongAutoNumber - 1;
    }

    /**
     * Increments the last complex type autonumber and returns the new value.
     */
    int getNextComplexTypeAutoNumber() {
        // note, the saved value is the last one handed out, so pre-increment
        return ++lastComplexTypeAutoNumber;
    }

    /**
     * Returns the last complex type autonumber handed out, without changing it.
     */
    int getLastComplexTypeAutoNumber() {
        return lastComplexTypeAutoNumber;
    }

    /**
     * Raises the last complex type autonumber to the given value if that is higher.
     */
    void adjustComplexTypeAutoNumber(int inComplexTypeAutoNumber) {
        if (inComplexTypeAutoNumber > lastComplexTypeAutoNumber) {
            lastComplexTypeAutoNumber = inComplexTypeAutoNumber;
        }
    }

    /**
     * Takes back the given complex type autonumber, so that it is handed out again next.
     */
    void restoreLastComplexTypeAutoNumber(int newLastComplexTypeAutoNumber) {
        // the given number was handed out but not used, so the one before it is the last
        lastComplexTypeAutoNumber = newLastComplexTypeAutoNumber - 1;
    }

    @Override
    public String toString() {
        return ToStringBuilder.builder(this).append("type", tableType + (!isSystem() ? " (USER)" : " (SYSTEM)")).append("name", name).append("rowCount", rowCount)
            .append("columnCount", columns.size()).append("indexCount(data)", indexCount).append("logicalIndexCount", logicalIndexCount).appendIgnoreNull("validator", rowValidator)
            .append("columns", columns).append("indexes", indexes).append("ownedPages", ownedPages).toString();
    }

    /**
     * Returns all rows of this table as tab-delimited text with a header line.
     */
    public String display() throws IOException {
        return display(Long.MAX_VALUE);
    }

    /**
     * Returns all rows of this table as tab-delimited text with a header line.
     *
     * @param limit intended as the maximum number of rows, but currently ignored
     */
    public String display(long limit) throws IOException {
        reset();
        StringWriter rtn = new StringWriter();
        new ExportUtil.Builder(getDefaultCursor()).withDelimiter("\t").withHeader(true).exportWriter(new BufferedWriter(rtn));
        return rtn.toString();
    }

    /**
     * Updates free space and row info for a new row of the given size in the given data page. Positions the page for
     * writing the row data.
     *
     * @return the row number of the new row
     */
    public static int addDataPageRow(ByteBuffer dataPage, int rowSize, JetFormat format, int rowFlags) {
        int rowSpaceUsage = getRowSpaceUsage(rowSize, format);

        // Decrease free space record.
        short freeSpaceInPage = dataPage.getShort(format.OFFSET_FREE_SPACE);
        dataPage.putShort(format.OFFSET_FREE_SPACE, (short) (freeSpaceInPage - rowSpaceUsage));

        // Increment row count record.
        short rowCount = dataPage.getShort(format.OFFSET_NUM_ROWS_ON_DATA_PAGE);
        dataPage.putShort(format.OFFSET_NUM_ROWS_ON_DATA_PAGE, (short) (rowCount + 1));

        // determine row position
        short rowLocation = findRowEnd(dataPage, rowCount, format);
        rowLocation = (short) (rowLocation - rowSize);

        // write row position
        dataPage.putShort(getRowStartOffset(rowCount, format), (short) (rowLocation | rowFlags));

        // set position for row data
        dataPage.position(rowLocation);

        return rowCount;
    }

    /**
     * Returns the number of rows on the given page, 0 if it is {@code null} or not a data page.
     */
    static int getRowsOnDataPage(ByteBuffer rowBuffer, JetFormat format) {
        int rowsOnPage = 0;
        if (rowBuffer != null && rowBuffer.get(0) == PageTypes.DATA) {
            rowsOnPage = rowBuffer.getShort(format.OFFSET_NUM_ROWS_ON_DATA_PAGE);
        }
        return rowsOnPage;
    }

    /**
     * Checks that the given rowId is valid.
     *
     * @throws IllegalArgumentException if it is not
     */
    private void requireValidRowId(RowIdImpl rowId) {
        if (!rowId.isValid()) {
            throw new IllegalArgumentException(withErrorContext("Given rowId is invalid: " + rowId));
        }
    }

    /**
     * Checks that the given row exists and is not deleted.
     *
     * @throws IllegalArgumentException if it is invalid
     * @throws IllegalStateException    if it is deleted
     */
    private void requireNonDeletedRow(RowState rowState, RowIdImpl rowId) {
        if (!rowState.isValid()) {
            throw new IllegalArgumentException(withErrorContext("Given rowId is invalid for this table: " + rowId));
        }
        if (rowState.isDeleted()) {
            throw new IllegalStateException(withErrorContext("Row is deleted: " + rowId));
        }
    }

    /**
     * Checks whether the deleted flag is set in the given row start, which must still contain its flags.
     */
    public static boolean isDeletedRow(short rowStart) {
        return (rowStart & DELETED_ROW_MASK) != 0;
    }

    /**
     * Checks whether the overflow flag is set in the given row start, which must still contain its flags. The data of
     * an overflow row is on another page.
     */
    public static boolean isOverflowRow(short rowStart) {
        return (rowStart & OVERFLOW_ROW_MASK) != 0;
    }

    /**
     * Removes the flags from the given row start and returns the plain offset.
     */
    public static short cleanRowStart(short rowStart) {
        return (short) (rowStart & OFFSET_MASK);
    }

    /**
     * Returns the offset at which the given row starts on the page, without flags.
     */
    public static short findRowStart(ByteBuffer buffer, int rowNum, JetFormat format) {
        return cleanRowStart(buffer.getShort(getRowStartOffset(rowNum, format)));
    }

    /**
     * Returns the position on the page which holds the start of the given row.
     */
    public static int getRowStartOffset(int rowNum, JetFormat format) {
        return format.OFFSET_ROW_START + format.SIZE_ROW_LOCATION * rowNum;
    }

    /**
     * Returns the offset at which the given row ends on the page (exclusive). Rows are stored from the end of the page
     * backwards, so this is the start of the previous row, or the page size for the first row.
     */
    public static short findRowEnd(ByteBuffer buffer, int rowNum, JetFormat format) {
        return (short) (rowNum == 0 ? format.PAGE_SIZE : cleanRowStart(buffer.getShort(getRowEndOffset(rowNum, format))));
    }

    /**
     * Returns the position on the page which holds the end of the given row, which is the start of the previous row.
     * Not valid for row 0.
     */
    public static int getRowEndOffset(int rowNum, JetFormat format) {
        return format.OFFSET_ROW_START + format.SIZE_ROW_LOCATION * (rowNum - 1);
    }

    /**
     * Returns the space a row of the given size takes up on a data page, including its entry in the row offset table.
     */
    public static int getRowSpaceUsage(int rowSize, JetFormat format) {
        return rowSize + format.SIZE_ROW_LOCATION;
    }

    /**
     * Collects the autonumber columns of this table.
     */
    private void initAutoNumberColumns() {
        for (ColumnImpl c : columns) {
            if (c.isAutoNumber()) {
                autoNumColumns.add(c);
            }
        }
    }

    /**
     * Passes the calculated columns of this table to the evaluator.
     */
    private void initCalculatedColumns() {
        for (ColumnImpl c : columns) {
            if (c.isCalculated()) {
                calcColEval.add(c);
            }
        }
    }

    /**
     * Checks whether the identifier belongs to this table, which is also the case if it does not name a table.
     */
    boolean isThisTable(Identifier identifier) {
        String collectionName = identifier.getCollectionName();
        return collectionName == null || collectionName.equalsIgnoreCase(getName());
    }

    /**
     * Checks whether a row of the given size fits on the given data page.
     */
    public static boolean rowFitsOnDataPage(int rowLength, ByteBuffer dataPage, JetFormat format) {
        int rowSpaceUsage = getRowSpaceUsage(rowLength, format);
        short freeSpaceInPage = dataPage.getShort(format.OFFSET_FREE_SPACE);
        int rowsOnPage = getRowsOnDataPage(dataPage, format);
        return rowSpaceUsage <= freeSpaceInPage && rowsOnPage < format.MAX_NUM_ROWS_ON_DATA_PAGE;
    }

    /**
     * Copies a row into an array of the given length. Missing values are {@code null}.
     */
    static Object[] dupeRow(Object[] row, int newRowLength) {
        Object[] copy = new Object[newRowLength];
        System.arraycopy(row, 0, copy, 0, Math.min(row.length, newRowLength));
        return copy;
    }

    /**
     * Appends the names of the database and this table to the given message.
     */
    String withErrorContext(String msg) {
        return msg + " (Db=" + getDatabase().getName() + "; Table=" + getName() + ")";
    }

    /**
     * What is known about a row. The order matters, because {@link RowState} compares ordinals: everything from
     * {@code VALID} on is an existing row.
     */
    private enum RowStatus {
        INIT,
        INVALID_PAGE,
        INVALID_ROW,
        VALID,
        DELETED,
        NORMAL,
        OVERFLOW
    }

    /**
     * How far a row has been located, in this order.
     */
    private enum RowStateStatus {
        INIT,
        AT_HEADER,
        AT_FINAL
    }

    /**
     * Maintains the state for writing a new row of data.
     */
    protected static class WriteRowState {
        private int complexAutoNumber = ColumnImpl.INVALID_AUTO_NUMBER;

        /**
         * Returns the autonumber shared by the complex columns of the row, {@link ColumnImpl#INVALID_AUTO_NUMBER} if
         * none has been assigned yet.
         */
        public int getComplexAutoNumber() {
            return complexAutoNumber;
        }

        /**
         * Sets the autonumber shared by the complex columns of the row.
         */
        public void setComplexAutoNumber(int complexAutoNumber) {
            this.complexAutoNumber = complexAutoNumber;
        }

        /**
         * Clears the complex autonumber before the next row is written.
         */
        public void resetAutoNumber() {
            complexAutoNumber = ColumnImpl.INVALID_AUTO_NUMBER;
        }
    }

    /**
     * Maintains the state of reading or updating a row of data. A row is known by its header row. If it has grown too
     * large for its page, the header row only points to the final row with the data.
     */
    public final class RowState extends WriteRowState implements ErrorHandler.Location {
        /** Buffer used for reading the header row data pages */
        private final TempPageHolder headerRowBufferH;
        /** the header rowId */
        private RowIdImpl            headerRowId        = RowIdImpl.FIRST_ROW_ID;
        /** the number of rows on the header page */
        private int                  rowsOnHeaderPage;
        /** the rowState status */
        private RowStateStatus       status             = RowStateStatus.INIT;
        /** the row status */
        private RowStatus            rowStatus          = RowStatus.INIT;
        /** buffer used for reading overflow pages */
        private final TempPageHolder overflowRowBufferH = TempPageHolder.newHolder(TempBufferHolder.Type.SOFT);
        /**
         * the row buffer which contains the final data (after following any overflow pointers)
         */
        private ByteBuffer           finalRowBuffer;
        /**
         * the rowId which contains the final data (after following any overflow pointers)
         */
        private RowIdImpl            finalRowId         = null;
        /** true if the row values array has data */
        private boolean              haveRowValues;
        /** values read from the last row */
        private Object[]             rowValues;
        /** null mask for the last row */
        private NullMask             nullMask;
        /**
         * last modification count seen on the table, used to detect updates to the table and re-read any buffered data
         */
        private int                  lastModCount;
        /** optional error handler to use when row errors are encountered */
        private ErrorHandler         errorHandler;
        /** cached variable column offsets for jump-table based rows */
        private short[]              varColOffsets;

        /**
         * Creates a row state, using the given type of buffer for the header page.
         */
        private RowState(TempBufferHolder.Type headerType) {
            headerRowBufferH = TempPageHolder.newHolder(headerType);
            rowValues = new Object[getColumnCount()];
            lastModCount = modCount;
        }

        @Override
        public TableImpl getTable() {
            return TableImpl.this;
        }

        /**
         * Returns the error handler of this row state, or the one of the table if none was set.
         */
        public ErrorHandler getErrorHandler() {
            return errorHandler != null ? errorHandler : getTable().getErrorHandler();
        }

        /**
         * Sets the error handler for this row state, {@code null} to use the one of the table.
         */
        public void setErrorHandler(ErrorHandler newErrorHandler) {
            errorHandler = newErrorHandler;
        }

        /**
         * Discards everything known about the current row. The page buffers are kept.
         */
        public void reset() {
            resetAutoNumber();
            finalRowId = null;
            finalRowBuffer = null;
            rowsOnHeaderPage = 0;
            status = RowStateStatus.INIT;
            rowStatus = RowStatus.INIT;
            varColOffsets = null;
            nullMask = null;
            if (haveRowValues) {
                Arrays.fill(rowValues, null);
                haveRowValues = false;
            }
        }

        /**
         * Returns {@code true} if the table has not been modified since this state last looked at it.
         */
        public boolean isUpToDate() {
            return modCount == lastModCount;
        }

        /**
         * Discards the current row and the page buffers if the table was modified in the meantime.
         */
        private void checkForModification() {
            if (!isUpToDate()) {
                reset();
                headerRowBufferH.invalidate();
                overflowRowBufferH.invalidate();
                int colCount = getColumnCount();
                if (colCount != rowValues.length) {
                    // columns added or removed from table
                    rowValues = new Object[colCount];
                }
                lastModCount = modCount;
            }
        }

        /**
         * Returns the page with the row data, which is the header page unless the row has overflowed.
         */
        private ByteBuffer getFinalPage() throws IOException {
            if (finalRowBuffer == null) {
                // (re)load current page
                finalRowBuffer = getHeaderPage();
            }
            return finalRowBuffer;
        }

        /**
         * Returns the id of the row with the actual data, which is the header row unless the row has overflowed.
         */
        public RowIdImpl getFinalRowId() {
            if (finalRowId == null) {
                finalRowId = getHeaderRowId();
            }
            return finalRowId;
        }

        /**
         * Sets what is known about the row itself.
         */
        private void setRowStatus(RowStatus rowStatus) {
            this.rowStatus = rowStatus;
        }

        /**
         * Returns {@code true} if the row exists, even if it is deleted.
         */
        public boolean isValid() {
            return rowStatus.ordinal() >= RowStatus.VALID.ordinal();
        }

        /**
         * Returns {@code true} if the row is deleted.
         */
        public boolean isDeleted() {
            return rowStatus == RowStatus.DELETED;
        }

        /**
         * Returns {@code true} if the row data is on another page.
         */
        public boolean isOverflow() {
            return rowStatus == RowStatus.OVERFLOW;
        }

        /**
         * Returns {@code true} if the page number of the row belongs to this table.
         */
        public boolean isHeaderPageNumberValid() {
            return rowStatus.ordinal() > RowStatus.INVALID_PAGE.ordinal();
        }

        /**
         * Returns {@code true} if the row number exists on the page.
         */
        public boolean isHeaderRowNumberValid() {
            return rowStatus.ordinal() > RowStatus.INVALID_ROW.ordinal();
        }

        /**
         * Sets how far the row has been located.
         */
        private void setStatus(RowStateStatus status) {
            this.status = status;
        }

        /**
         * Returns {@code true} if the header row has been read.
         */
        public boolean isAtHeaderRow() {
            return status.ordinal() >= RowStateStatus.AT_HEADER.ordinal();
        }

        /**
         * Returns {@code true} if all overflow pointers have been followed.
         */
        public boolean isAtFinalRow() {
            return status.ordinal() >= RowStateStatus.AT_FINAL.ordinal();
        }

        /**
         * Caches the value of the column with the given index and returns it.
         */
        private Object withRowCacheValue(int idx, Object value) {
            haveRowValues = true;
            rowValues[idx] = value;
            return value;
        }

        /**
         * Returns the cached value of the column with the given index. Mutable values may have been changed by the
         * caller, so {@code null} is returned for them, as for values which are not cached.
         */
        private Object withRowCacheValue(int idx) {
            Object value = rowValues[idx];
            // only return immutable values. mutable values could have been
            // modified externally and therefore could return an incorrect value
            return ColumnImpl.isImmutableValue(value) ? value : null;
        }

        /**
         * Returns a copy of the cached row values. Columns which have not been read yet are {@code null}.
         */
        public Object[] getRowCacheValues() {
            return dupeRow(rowValues, rowValues.length);
        }

        /**
         * Returns the null mask of the current row and reads it from the given buffer the first time.
         */
        public NullMask getNullMask(ByteBuffer rowBuffer) {
            if (nullMask == null) {
                nullMask = getRowNullMask(rowBuffer);
            }
            return nullMask;
        }

        /**
         * Returns the cached offsets of the variable length columns, {@code null} if they have not been read yet.
         */
        private short[] getVarColOffsets() {
            return varColOffsets;
        }

        /**
         * Caches the offsets of the variable length columns.
         */
        private void setVarColOffsets(short[] varColOffsets) {
            this.varColOffsets = varColOffsets;
        }

        /**
         * Returns the id of the header row, which is the id by which the row is known outside of this class.
         */
        public RowIdImpl getHeaderRowId() {
            return headerRowId;
        }

        /**
         * Returns the number of rows on the header page, including deleted ones.
         */
        public int getRowsOnHeaderPage() {
            return rowsOnHeaderPage;
        }

        /**
         * Returns the header page, reloaded if the table was modified.
         */
        private ByteBuffer getHeaderPage() throws IOException {
            checkForModification();
            return headerRowBufferH.getPage(getPageChannel());
        }

        /**
         * Moves to the page of the given row and checks that the page and row number exist. Does nothing if this state
         * is already at that row.
         *
         * @return the header page, {@code null} if the page or row number is not valid
         */
        private ByteBuffer withHeaderRow(RowIdImpl rowId) throws IOException {
            checkForModification();

            // don't do any work if we are already positioned correctly
            if (isAtHeaderRow() && getHeaderRowId().equals(rowId)) {
                return isValid() ? getHeaderPage() : null;
            }

            // start over with the new row
            reset();
            headerRowId = rowId;
            finalRowId = rowId;

            int pageNumber = rowId.getPageNumber();
            int rowNumber = rowId.getRowNumber();
            if (pageNumber < 0 || !ownedPages.containsPageNumber(pageNumber)) {
                setRowStatus(RowStatus.INVALID_PAGE);
                return null;
            }

            finalRowBuffer = headerRowBufferH.withPage(getPageChannel(), pageNumber);
            rowsOnHeaderPage = getRowsOnDataPage(finalRowBuffer, getFormat());

            if (rowNumber < 0 || rowNumber >= rowsOnHeaderPage) {
                setRowStatus(RowStatus.INVALID_ROW);
                return null;
            }

            setRowStatus(RowStatus.VALID);
            return finalRowBuffer;
        }

        /**
         * Moves to the page an overflow pointer refers to.
         *
         * @return the page with the given row
         * @throws IllegalStateException if the table was modified or the current row has no overflow
         */
        private ByteBuffer withOverflowRow(RowIdImpl rowId) throws IOException {
            // this should never see modifications because it only happens within
            // the positionAtRowData method
            if (!isUpToDate()) {
                throw new IllegalStateException(getTable().withErrorContext("Table modified while searching?"));
            }
            if (rowStatus != RowStatus.OVERFLOW) {
                throw new IllegalStateException(getTable().withErrorContext("Row is not an overflow row?"));
            }
            finalRowId = rowId;
            finalRowBuffer = overflowRowBufferH.withPage(getPageChannel(), rowId.getPageNumber());
            return finalRowBuffer;
        }

        /**
         * Passes an error while reading a column to the error handler and returns the value to use for it.
         */
        private Object handleRowError(ColumnImpl column, byte[] columnData, Exception error) throws IOException {
            return getErrorHandler().handleRowError(column, columnData, this, error);
        }

        /**
         * Moves to the header row with the given id and reads its flags. Overflow pointers are not followed.
         *
         * @return the page with the header row, {@code null} if the row is invalid
         */
        public ByteBuffer positionAtRowHeader(RowIdImpl rowId) throws IOException {
            ByteBuffer rowBuffer = withHeaderRow(rowId);

            if (isAtHeaderRow()) {
                // this task has already been accomplished
                return rowBuffer;
            }

            if (!isValid()) {
                // this was an invalid page/row
                setStatus(RowStateStatus.AT_HEADER);
                return null;
            }

            // note, we don't use findRowStart here cause we need the unmasked value
            short rowStart = rowBuffer.getShort(getRowStartOffset(rowId.getRowNumber(), getTable().getFormat()));

            // check the deleted, overflow flags for the row (the "real" flags are
            // always set on the header row)
            RowStatus newRowStatus = RowStatus.NORMAL;
            if (isDeletedRow(rowStart)) {
                newRowStatus = RowStatus.DELETED;
            } else if (isOverflowRow(rowStart)) {
                newRowStatus = RowStatus.OVERFLOW;
            }

            setRowStatus(newRowStatus);
            setStatus(RowStateStatus.AT_HEADER);
            return rowBuffer;
        }

        @Override
        public String toString() {
            return ToStringBuilder.valueBuilder(this).append("headerRowId", headerRowId).append("finalRowId", finalRowId).toString();
        }
    }

    /**
     * Evaluates the calculated columns of a table. A calculated column can use others, so they are evaluated in
     * dependency order.
     */
    private final class CalcColEvaluator {
        /**
         * List of calculated columns in this table, ordered by calculation dependency
         */
        private final List<ColumnImpl> calcColumns = new ArrayList<>(1);
        private boolean                sorted;

        /**
         * Adds a calculated column. Ignored if expression evaluation is disabled.
         */
        public void add(ColumnImpl col) {
            if (!getDatabase().isEvaluateExpressions()) {
                return;
            }
            calcColumns.add(col);
            // whenever we add new columns, we need to re-sort
            sorted = false;
        }

        /**
         * Causes the columns to be sorted again before the next calculation.
         */
        public void reSort() {
            // mark columns for re-sort on next use
            sorted = false;
        }

        /**
         * Evaluates all calculated columns and stores the results in the given row.
         */
        public void calculate(Object[] row) throws IOException {
            if (!sorted) {
                sortColumnsByDeps();
                sorted = true;
            }

            for (ColumnImpl col : calcColumns) {
                Object rowValue = col.getCalculationContext().eval(row);
                col.setRowValue(row, rowValue);
            }
        }

        /**
         * Sorts the calculated columns so that each one comes after the calculated columns it uses.
         */
        private void sortColumnsByDeps() {

            // a topological sort sorts nodes where A -> B such that A ends up in
            // the list before B (assuming that we are working with a DAG). In our
            // case, we return "descendent" info as Field1 -> Field2 (where Field1
            // uses Field2 in its calculation). This means that in order to
            // correctly calculate Field1, we need to calculate Field2 first, and
            // hence essentially need the reverse topo sort (a list where Field2
            // comes before Field1).
            new TopoSorter<ColumnImpl>(calcColumns, TopoSorter.REVERSE) {
                @Override
                protected void fillDescendents(ColumnImpl from, List<ColumnImpl> descendents) {

                    Set<Identifier> identifiers = new LinkedHashSet<>();
                    from.getCalculationContext().collectIdentifiers(identifiers);

                    for (Identifier identifier : identifiers) {
                        if (isThisTable(identifier)) {
                            String colName = identifier.getObjectName();
                            for (ColumnImpl calcCol : calcColumns) {
                                // we only care if the identifier is another calc field
                                if (calcCol.getName().equalsIgnoreCase(colName)) {
                                    descendents.add(calcCol);
                                }
                            }
                        }
                    }
                }
            }.sort();
        }
    }
}
