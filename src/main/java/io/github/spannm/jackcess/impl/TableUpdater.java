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

import io.github.spannm.jackcess.ColumnBuilder;
import io.github.spannm.jackcess.DataType;
import io.github.spannm.jackcess.IndexBuilder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Adds a column or an index to an existing table and keeps the state needed while doing so. New tables are written by
 * {@link TableCreator}.
 */
public class TableUpdater extends TableMutator {
    private final TableImpl table;

    private ColumnBuilder                 column;
    private IndexBuilder                  index;
    private int                           origTdefLen;
    private int                           addedTdefLen;
    private final List<Integer>           nextPages = new ArrayList<>(1);
    private ColumnState                   colState;
    private IndexDataState                idxDataState;
    private IndexImpl.ForeignKeyReference fkReference;

    /**
     * Creates an updater for the given table. Each instance adds a single column or index.
     */
    public TableUpdater(TableImpl table) {
        super(table.getDatabase());
        this.table = table;
    }

    /**
     * Returns the column being added, {@code null} if an index is being added.
     */
    public ColumnBuilder getColumn() {
        return column;
    }

    /**
     * Returns the index being added, {@code null} if a column is being added.
     */
    public IndexBuilder getIndex() {
        return index;
    }

    @Override
    String getTableName() {
        return table.getName();
    }

    @Override
    public int getTdefPageNumber() {
        return table.getTableDefPageNumber();
    }

    @Override
    short getColumnNumber(String colName) {
        for (ColumnImpl col : table.getColumns()) {
            if (col.getName().equalsIgnoreCase(colName)) {
                return col.getColumnNumber();
            }
        }
        return IndexData.COLUMN_UNUSED;
    }

    @Override
    boolean isComplexColumn(String colName) {
        return table.getColumns().stream()
            .filter(col -> col.getName().equalsIgnoreCase(colName))
            .findFirst()
            .map(col -> col.getType() == DataType.COMPLEX_TYPE)
            .orElse(false);
    }

    @Override
    public ColumnState getColumnState(ColumnBuilder col) {
        return col == column ? colState : null; // NOPMD CompareObjectsWithEquals - intentional identity lookup for the exact builder instance
    }

    @Override
    public IndexDataState getIndexDataState(IndexBuilder idx) {
        return idx == index ? idxDataState : null; // NOPMD CompareObjectsWithEquals - intentional identity lookup for the exact builder instance
    }

    /**
     * Sets the reference to the other table. Required before adding an index of type foreign key.
     */
    void setForeignKey(IndexImpl.ForeignKeyReference newFkReference) {
        fkReference = newFkReference;
    }

    @Override
    public IndexImpl.ForeignKeyReference getForeignKey(IndexBuilder idx) {
        return idx == index ? fkReference : null; // NOPMD CompareObjectsWithEquals - intentional identity lookup for the exact builder instance
    }

    /**
     * Returns the number of bytes by which the table definition grows.
     */
    int getAddedTdefLen() {
        return addedTdefLen;
    }

    /**
     * Adds to the number of bytes by which the table definition grows.
     */
    void addTdefLen(int add) {
        addedTdefLen += add;
    }

    /**
     * Sets the length of the table definition before the update, in bytes.
     */
    void setOrigTdefLen(int len) {
        origTdefLen = len;
    }

    /**
     * Returns the numbers of the pages which hold the table definition after its first page. The list is modifiable: it
     * is filled when the definition is loaded, and the pages are taken from it again when the definition is written
     * back.
     */
    List<Integer> getNextPages() {
        return nextPages;
    }

    /**
     * Clears the recorded lengths and pages of the table definition, so that it can be modified a second time by the
     * same updater.
     */
    void resetTdefInfo() {
        addedTdefLen = 0;
        origTdefLen = 0;
        nextPages.clear();
    }

    /**
     * Adds a column to the table and writes the changed table definition.
     *
     * @param newColumn definition of the new column, its number and id are assigned here
     * @return the new column
     * @throws IllegalArgumentException if the column is not valid for this table
     */
    public ColumnImpl addColumn(ColumnBuilder newColumn) throws IOException {

        column = newColumn;

        validateAddColumn();

        // deleted columns keep their number, so continue after the highest number ever used
        short columnNumber = (short) table.getMaxColumnCount();
        this.column.setColumnNumber(columnNumber);
        this.column.setColumnId(getNextColumnId());
        if (this.column.getType().isLongValue()) {
            // long value columns have their own usage maps
            colState = new ColumnState();
        }

        getPageChannel().startExclusiveWrite();
        try {

            return table.mutateAddColumn(this);

        } finally {
            getPageChannel().finishWrite();
        }
    }

    /**
     * Returns the id for a new column, which is one past the highest id in use.
     * <p>
     * Access never reuses or renumbers column ids. If a column was deleted, the ids have a gap and the highest id can
     * be larger than the last column number.
     */
    private short getNextColumnId() {
        int maxId = table.getColumns().stream().mapToInt(ColumnImpl::getColumnId).max().orElse(-1);
        return (short) (maxId + 1);
    }

    /**
     * Adds an index to the table and fills it with the existing rows.
     *
     * @param newIndex definition of the new index, its number is assigned here
     * @return the new index
     * @throws IllegalArgumentException if the index is not valid for this table
     */
    public IndexImpl addIndex(IndexBuilder newIndex) throws IOException {
        return addIndex(newIndex, false, (byte) 0, (byte) 0);
    }

    /**
     * Adds an index to the table. If the table already has index data with the same columns and flags, the new index
     * shares it, otherwise new index data is created and filled with the existing rows.
     *
     * @param newIndex       definition of the new index, its number is assigned here
     * @param isInternal     {@code true} if this is part of a larger operation which already holds the exclusive write
     *                       lock. The index is not validated in this case.
     * @param ignoreIdxFlags index flags to ignore when looking for index data to share
     * @param ignoreColFlags column flags to ignore when looking for index data to share
     * @return the new index
     */
    IndexImpl addIndex(IndexBuilder newIndex, boolean isInternal, byte ignoreIdxFlags, byte ignoreColFlags) throws IOException {
        index = newIndex;

        if (!isInternal) {
            validateAddIndex();
        }

        // assign index number and do some assorted index bookkeeping
        int indexNumber = table.getLogicalIndexCount();
        this.index.setIndexNumber(indexNumber);

        // initialize backing index state
        initIndexDataState(ignoreIdxFlags, ignoreColFlags);

        if (!isInternal) {
            getPageChannel().startExclusiveWrite();
        } else {
            // if "internal" update, this is part of a larger operation which
            // already holds an exclusive write lock
            getPageChannel().startWrite();
        }
        try {

            if (idxDataState.getIndexDataNumber() == table.getIndexCount()) {
                // no existing index data matched, so create it first
                table.mutateAddIndexData(this);

                // the index itself is a second change to the table def, so start over
                resetTdefInfo();
            }

            return table.mutateAddIndex(this);

        } finally {
            getPageChannel().finishWrite();
        }
    }

    /**
     * Checks whether the updated table definition has the expected length.
     *
     * @param tableBuffer buffer with the updated table definition
     * @return {@code true} if the limit of the buffer is the original length plus the added length
     */
    boolean validateUpdatedTdef(ByteBuffer tableBuffer) {
        return origTdefLen + addedTdefLen == tableBuffer.limit();
    }

    /**
     * Validates the new column against the columns the table already has.
     */
    private void validateAddColumn() {

        if (column == null) {
            throw new IllegalArgumentException(withErrorContext("Cannot add column with no column"));
        }
        if (table.getColumnCount() + 1 > getFormat().MAX_COLUMNS_PER_TABLE) {
            throw new IllegalArgumentException(withErrorContext("Cannot add column to table with " + getFormat().MAX_COLUMNS_PER_TABLE + " columns"));
        }

        Set<String> colNames = getColumnNames();
        // next, validate the column definition
        validateColumn(colNames, column);

        if (column.isAutoNumber()) {
            // most autonumber types are only allowed once per table
            Set<DataType> autoTypes = EnumSet.noneOf(DataType.class);
            for (ColumnImpl autoCol : table.getAutoNumberColumns()) {
                autoTypes.add(autoCol.getType());
            }

            validateAutoNumberColumn(autoTypes, column);
        }
    }

    /**
     * Validates the new index against the columns and indexes the table already has.
     */
    private void validateAddIndex() {

        if (index == null) {
            throw new IllegalArgumentException(withErrorContext("Cannot add index with no index"));
        }
        if (table.getLogicalIndexCount() + 1 > getFormat().MAX_INDEXES_PER_TABLE) {
            throw new IllegalArgumentException(withErrorContext("Cannot add index to table with " + getFormat().MAX_INDEXES_PER_TABLE + " indexes"));
        }

        boolean[] foundPk = new boolean[1];
        Set<String> idxNames = getIndexNames(table, foundPk);
        // next, validate the index definition
        validateIndex(getColumnNames(), idxNames, foundPk, index);
    }

    /**
     * Returns the names of all columns of the table, converted by {@link DatabaseImpl#toLookupName}.
     */
    private Set<String> getColumnNames() {
        Set<String> colNames = new HashSet<>();
        for (ColumnImpl col : table.getColumns()) {
            colNames.add(DatabaseImpl.toLookupName(col.getName()));
        }
        return colNames;
    }

    /**
     * Returns the names of all indexes of the given table, converted by {@link DatabaseImpl#toLookupName}.
     *
     * @param table   table to get the index names from
     * @param foundPk if not {@code null}, the first element is set to {@code true} if the table has a primary key
     * @return modifiable set of index names
     */
    static Set<String> getIndexNames(TableImpl table, boolean[] foundPk) {
        Set<String> idxNames = new HashSet<>();
        for (IndexImpl index : table.getIndexes()) {
            idxNames.add(DatabaseImpl.toLookupName(index.getName()));
            if (index.isPrimaryKey() && foundPk != null) {
                foundPk[0] = true;
            }
        }
        return idxNames;
    }

    /**
     * Chooses the index data for the new index: existing data if it matches, otherwise the next free data number.
     */
    private void initIndexDataState(byte ignoreIdxFlags, byte ignoreColFlags) {

        idxDataState = new IndexDataState();
        idxDataState.addIndex(index);

        // Access stores the entries of equivalent indexes only once, so look for existing
        // index data first
        IndexData idxData = findIndexData(index, table, ignoreIdxFlags, ignoreColFlags);

        int idxDataNumber = idxData != null ? idxData.getIndexDataNumber() : table.getIndexCount();

        idxDataState.setIndexDataNumber(idxDataNumber);
    }

    /**
     * Searches the table for index data which the given index could share.
     *
     * @param idx            index to find data for
     * @param table          table to search
     * @param ignoreIdxFlags index flags to ignore in the comparison
     * @param ignoreColFlags column flags to ignore in the comparison
     * @return the first matching index data, {@code null} if there is none
     */
    static IndexData findIndexData(IndexBuilder idx, TableImpl table, byte ignoreIdxFlags, byte ignoreColFlags) {
        for (IndexData idxData : table.getIndexDatas()) {
            if (sameIndexData(idx, idxData, ignoreIdxFlags, ignoreColFlags)) {
                return idxData;
            }
        }
        return null;
    }

    /**
     * Checks whether the index and the index data have the same flags and the same columns in the same order, apart
     * from the ignored flags.
     */
    private static boolean sameIndexData(IndexBuilder idx1, IndexData idx2, byte ignoreIdxFlags, byte ignoreColFlags) {
        // setting the ignored flags on both sides removes them from the comparison
        if (((idx1.getFlags() | ignoreIdxFlags) != (idx2.getIndexFlags() | ignoreIdxFlags)) || (idx1.getColumns().size() != idx2.getColumnCount())) {
            return false;
        }

        for (int i = 0; i < idx1.getColumns().size(); ++i) {
            IndexBuilder.Column col1 = idx1.getColumns().get(i);
            IndexData.ColumnDescriptor col2 = idx2.getColumns().get(i);

            if (!sameIndexData(col1, col2, ignoreColFlags)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Checks whether both index columns have the same name and flags, apart from the ignored flags.
     */
    private static boolean sameIndexData(IndexBuilder.Column col1, IndexData.ColumnDescriptor col2, int ignoreColFlags) {
        return col1.getName().equals(col2.getName()) && (col1.getFlags() | ignoreColFlags) == (col2.getFlags() | ignoreColFlags);
    }

    @Override
    protected String withErrorContext(String msg) {
        String objStr = "";
        if (column != null) {
            objStr = ";Column=" + column.getName();
        } else if (index != null) {
            objStr = ";Index=" + index.getName();
        }
        return msg + "(Table=" + table.getName() + objStr + ")";
    }
}
