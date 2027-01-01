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

import io.github.spannm.jackcess.ConstraintViolationException;
import io.github.spannm.jackcess.IndexBuilder;
import io.github.spannm.jackcess.IndexCursor;
import io.github.spannm.jackcess.Relationship;
import io.github.spannm.jackcess.RelationshipBuilder;
import io.github.spannm.jackcess.Row;
import io.github.spannm.jackcess.util.ToStringBuilder;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Creates a relationship between two tables and keeps the state needed while doing so.
 */
public class RelationshipCreator extends DBMutator {
    private static final int CASCADE_FLAGS = RelationshipImpl.CASCADE_DELETES_FLAG | RelationshipImpl.CASCADE_UPDATES_FLAG | RelationshipImpl.CASCADE_NULL_FLAG;

    // for the purposes of choosing a backing index for a foreign key, there are
    // certain index flags that can be ignored (we don't care how they are set)
    private static final byte IGNORED_PRIMARY_INDEX_FLAGS   = IndexData.IGNORE_NULLS_INDEX_FLAG | IndexData.REQUIRED_INDEX_FLAG;
    private static final byte IGNORED_SECONDARY_INDEX_FLAGS = IGNORED_PRIMARY_INDEX_FLAGS | IndexData.UNIQUE_INDEX_FLAG;

    private TableImpl           primaryTable;
    private TableImpl           secondaryTable;
    private RelationshipBuilder relationship;
    private List<ColumnImpl>    primaryCols;
    private List<ColumnImpl>    secondaryCols;
    private int                 flags;
    private String              name;
    private int                 primaryIndexNumber;
    private int                 secondaryIndexNumber;

    /**
     * Creates an instance for a single relationship in the given database.
     */
    public RelationshipCreator(DatabaseImpl database) {
        super(database);
    }

    /**
     * Returns the name of the relationship, {@code null} if it was not given and has not been generated yet.
     */
    public String getName() {
        return name;
    }

    /**
     * Returns the table which is referenced, i.e. the "from" table of the relationship.
     */
    public TableImpl getPrimaryTable() {
        return primaryTable;
    }

    /**
     * Returns the table which holds the foreign key, i.e. the "to" table of the relationship.
     */
    public TableImpl getSecondaryTable() {
        return secondaryTable;
    }

    /**
     * Returns {@code true} if the database must enforce the relationship.
     */
    public boolean hasReferentialIntegrity() {
        return relationship.hasReferentialIntegrity();
    }

    /**
     * Creates the relationship object from the current state. Nothing is written to the database.
     *
     * @param relName final name of the relationship, also used for the index on the secondary table
     * @return the new relationship
     */
    public RelationshipImpl createRelationshipImpl(String relName) {
        name = relName;
        return new RelationshipImpl(relName, primaryTable, secondaryTable, flags, primaryCols, secondaryCols);
    }

    /**
     * Creates the relationship in the database. With referential integrity, both tables also get a foreign key index.
     *
     * @param relBuilder definition of the relationship
     * @return the new relationship
     * @throws IllegalArgumentException     if the definition is not valid
     * @throws ConstraintViolationException if existing rows violate the relationship
     */
    public RelationshipImpl createRelationship(RelationshipBuilder relBuilder) throws IOException {
        relationship = relBuilder;
        name = relBuilder.getName();

        validate();

        flags = relationship.getFlags();
        // the builder does not know the indexes, so determine the one-to-one flag here
        if (isOneToOne()) {
            flags |= RelationshipImpl.ONE_TO_ONE_FLAG;
        }

        getPageChannel().startExclusiveWrite();
        try {

            RelationshipImpl newRel = getDatabase().writeRelationship(this);

            if (hasReferentialIntegrity()) {
                initIndexNumbers();
                addPrimaryIndex();
                addSecondaryIndex();
            }

            return newRel;

        } finally {
            getPageChannel().finishWrite();
        }
    }

    /**
     * Determines the numbers the new indexes will get, as each index refers to the other one by number.
     */
    private void initIndexNumbers() {
        primaryIndexNumber = primaryTable.getUnusedIndexNumber(0);
        // the primary index is added first, so in a self-referencing relationship its number is taken
        boolean isSelfReferencing = primaryTable.getTableDefPageNumber() == secondaryTable.getTableDefPageNumber();
        secondaryIndexNumber = secondaryTable.getUnusedIndexNumber(isSelfReferencing ? primaryIndexNumber + 1 : 0);
    }

    /**
     * Adds the foreign key index to the primary table. Must be called before {@link #addSecondaryIndex}.
     */
    private void addPrimaryIndex() throws IOException {
        TableUpdater updater = new TableUpdater(primaryTable);
        updater.setForeignKey(createFKReference(true));
        updater.addIndex(createPrimaryIndex(), true, IGNORED_PRIMARY_INDEX_FLAGS, (byte) 0);
    }

    /**
     * Adds the foreign key index to the secondary table.
     */
    private void addSecondaryIndex() throws IOException {
        TableUpdater updater = new TableUpdater(secondaryTable);
        updater.setForeignKey(createFKReference(false));
        updater.addIndex(createSecondaryIndex(), true, IGNORED_SECONDARY_INDEX_FLAGS, (byte) 0);
    }

    /**
     * Creates the reference which one foreign key index holds to its counterpart on the other table.
     *
     * @param isPrimary {@code true} for the index on the primary table, {@code false} for the one on the secondary
     *                  table
     * @return reference to the index on the other table
     */
    private IndexImpl.ForeignKeyReference createFKReference(boolean isPrimary) {
        byte tableType;
        int otherTableNum;
        int otherIdxNum;
        if (isPrimary) {
            tableType = IndexImpl.FK_PRIMARY_TABLE_TYPE;
            otherTableNum = secondaryTable.getTableDefPageNumber();
            otherIdxNum = secondaryIndexNumber;
        } else {
            tableType = IndexImpl.FK_SECONDARY_TABLE_TYPE;
            otherTableNum = primaryTable.getTableDefPageNumber();
            otherIdxNum = primaryIndexNumber;
        }
        boolean cascadeUpdates = (flags & RelationshipImpl.CASCADE_UPDATES_FLAG) != 0;
        boolean cascadeDeletes = (flags & RelationshipImpl.CASCADE_DELETES_FLAG) != 0;
        boolean cascadeNull = (flags & RelationshipImpl.CASCADE_NULL_FLAG) != 0;

        return new IndexImpl.ForeignKeyReference(tableType, otherIdxNum, otherTableNum, cascadeUpdates, cascadeDeletes, cascadeNull);
    }

    /**
     * Looks up the tables and columns of the relationship and checks that it can be created. With referential integrity
     * this includes reading all rows of the secondary table.
     *
     * @throws IllegalArgumentException     if the definition of the relationship is not valid
     * @throws ConstraintViolationException if a row of the secondary table has no matching row in the primary table
     */
    private void validate() throws IOException {

        primaryTable = getDatabase().getTable(relationship.getFromTable());
        secondaryTable = getDatabase().getTable(relationship.getToTable());

        if (primaryTable == null || secondaryTable == null) {
            throw new IllegalArgumentException(withErrorContext("Two valid tables are required in relationship"));
        }

        if (name != null) {
            DatabaseImpl.validateIdentifierName(name, primaryTable.getFormat().MAX_INDEX_NAME_LENGTH, "relationship");
        }

        primaryCols = getColumns(primaryTable, relationship.getFromColumns());
        secondaryCols = getColumns(secondaryTable, relationship.getToColumns());

        if (primaryCols == null || primaryCols.isEmpty() || secondaryCols == null || secondaryCols.isEmpty()) {
            throw new IllegalArgumentException(withErrorContext("Missing columns in relationship"));
        }

        if (primaryCols.size() != secondaryCols.size()) {
            throw new IllegalArgumentException(withErrorContext("Must have same number of columns on each side of relationship"));
        }

        for (int i = 0; i < primaryCols.size(); i++) {
            if (primaryCols.get(i).getType() != secondaryCols.get(i).getType()) {
                throw new IllegalArgumentException(withErrorContext("Matched columns must have the same data type"));
            }
        }

        if (!hasReferentialIntegrity()) {

            if ((relationship.getFlags() & CASCADE_FLAGS) != 0) {
                throw new IllegalArgumentException(withErrorContext("Cascade flags cannot be enabled if referential integrity is not enforced"));
            }

            return;
        }

        // like Access, require an existing unique index on the primary table instead of
        // creating one
        IndexImpl primaryIdx = getUniqueIndex(primaryTable, primaryCols);
        if (primaryIdx == null) {
            throw new IllegalArgumentException(withErrorContext("Missing unique index on primary table required to enforce integrity"));
        }

        // while relationships can have duplicate columns, indexes (and therefore
        // integrity enforced relationships) cannot
        if (new HashSet<>(getColumnNames(primaryCols)).size() != primaryCols.size() || new HashSet<>(getColumnNames(secondaryCols)).size() != secondaryCols.size()) {
            throw new IllegalArgumentException(withErrorContext("Cannot have duplicate columns in an integrity enforced relationship"));
        }

        // cascading updates/deletes are executed transitively by the Access
        // engine, so a chain of cascading relationships which loops back to the
        // primary table would cause an infinite cascade; reject such cycles
        // up front (this includes a table cascading to itself)
        checkForCascadeCycle();

        // check that the existing rows satisfy the new relationship
        IndexCursor primaryCursor = primaryIdx.newCursor().toIndexCursor();
        Object[] entryValues = new Object[secondaryCols.size()];
        for (Row row : secondaryTable.newCursor().toCursor().newIterable().addColumns(secondaryCols)) {
            // grab the secondary table values
            boolean hasValues = false;
            for (int i = 0; i < secondaryCols.size(); ++i) {
                entryValues[i] = secondaryCols.get(i).getRowValue(row);
                hasValues = hasValues || entryValues[i] != null;
            }

            if (!hasValues) {
                // rows without any foreign key value do not refer to the primary table
                continue;
            }

            // check that they exist in the primary table
            if (!primaryCursor.findFirstRowByEntry(entryValues)) {
                throw new ConstraintViolationException(withErrorContext("Integrity constraint violation found for relationship"));
            }
        }

    }

    /**
     * Verifies that the new relationship does not close a cycle of cascading relationships, which would cascade
     * endlessly once it is enforced. A table which cascades to itself is such a cycle too.
     *
     * @throws IllegalArgumentException if the relationship would create a cycle
     */
    private void checkForCascadeCycle() throws IOException {
        // note, the "flags" field is not populated until after validate() completes, so we must consult the
        // relationship builder directly here
        if ((relationship.getFlags() & CASCADE_FLAGS) == 0) {
            // this relationship does not cascade, so it cannot participate in a cascade cycle
            return;
        }

        String fromName = DatabaseImpl.toLookupName(primaryTable.getName());
        String toName = DatabaseImpl.toLookupName(secondaryTable.getName());

        // build the graph of existing cascading relationships (fromTable -> toTable), then add the edge for the
        // relationship currently being created
        Map<String, List<String>> cascadeEdges = new HashMap<>();
        for (Relationship rel : getDatabase().getRelationships()) {
            if (!rel.cascadeUpdates() && !rel.cascadeDeletes()) {
                continue;
            }
            String relFrom = DatabaseImpl.toLookupName(rel.getFromTable().getName());
            String relTo = DatabaseImpl.toLookupName(rel.getToTable().getName());
            cascadeEdges.computeIfAbsent(relFrom, k -> new ArrayList<>()).add(relTo);
        }
        cascadeEdges.computeIfAbsent(fromName, k -> new ArrayList<>()).add(toName);

        // starting from the secondary table, follow cascade edges and see if we can get back to the primary table
        Set<String> visited = new HashSet<>();
        Deque<String> toVisit = new ArrayDeque<>();
        toVisit.add(toName);

        while (!toVisit.isEmpty()) {
            String cur = toVisit.remove();
            if (cur.equals(fromName)) {
                throw new IllegalArgumentException(withErrorContext("Relationship would create a cascading relationship cycle"));
            }
            if (!visited.add(cur)) {
                continue;
            }
            List<String> next = cascadeEdges.get(cur);
            if (next != null) {
                toVisit.addAll(next);
            }
        }
    }

    /**
     * Creates the definition of the unique foreign key index on the primary table.
     */
    private IndexBuilder createPrimaryIndex() {
        String idxName = createPrimaryIndexName();
        return createIndex(idxName, primaryCols).withUnique().withType(IndexImpl.FOREIGN_KEY_INDEX_TYPE);
    }

    /**
     * Creates the definition of the foreign key index on the secondary table.
     */
    private IndexBuilder createSecondaryIndex() {
        // secondary index uses relationship name
        return createIndex(name, secondaryCols).withType(IndexImpl.FOREIGN_KEY_INDEX_TYPE);
    }

    /**
     * Creates an index definition with the given name and columns.
     */
    private static IndexBuilder createIndex(String name, List<ColumnImpl> cols) {
        IndexBuilder idx = new IndexBuilder(name);
        for (ColumnImpl col : cols) {
            idx.withColumns(col.getName());
        }
        return idx;
    }

    /**
     * Creates an unused name for the index on the primary table. The names are {@code .rB} to {@code .rZ}, then
     * {@code .ra} and so on.
     */
    private String createPrimaryIndexName() {
        Set<String> idxNames = TableUpdater.getIndexNames(primaryTable, null);

        // naming scheme used by Access: ".rB", ".rC", ".rD", ...
        String baseName = ".r";
        String suffix = "B";

        while (true) {
            String idxName = baseName + suffix;
            if (!idxNames.contains(DatabaseImpl.toLookupName(idxName))) {
                return idxName;
            }

            char c = (char) (suffix.charAt(0) + 1);
            if (c == '[') {
                // '[' follows 'Z', continue with lower case letters
                c = 'a';
            }
            suffix = "" + c;
        }
    }

    /**
     * Returns the columns with the given names, in the same order.
     */
    private static List<ColumnImpl> getColumns(TableImpl table, List<String> colNames) {
        List<ColumnImpl> cols = new ArrayList<>();
        for (String colName : colNames) {
            cols.add(table.getColumn(colName));
        }
        return cols;
    }

    /**
     * Returns the names of the given columns, in the same order.
     */
    private static List<String> getColumnNames(List<ColumnImpl> cols) {
        List<String> colNames = new ArrayList<>();
        for (ColumnImpl col : cols) {
            colNames.add(col.getName());
        }
        return colNames;
    }

    /**
     * Checks whether the columns on both sides of the relationship have a unique index.
     */
    private boolean isOneToOne() {
        // a relationship is one to one if the two sides of the relationship have
        // unique indexes on the relevant columns
        if (getUniqueIndex(primaryTable, primaryCols) == null) {
            return false;
        }
        IndexImpl idx = getUniqueIndex(secondaryTable, secondaryCols);
        return idx != null;
    }

    /**
     * Returns the unique index on exactly the given columns, {@code null} if there is none.
     */
    private static IndexImpl getUniqueIndex(TableImpl table, List<ColumnImpl> cols) {
        return table.findIndexForColumns(getColumnNames(cols), TableImpl.IndexFeature.EXACT_UNIQUE_ONLY);
    }

    /**
     * Describes one side of the relationship for error messages. Uses the given names as long as the table and columns
     * have not been looked up.
     */
    private static String getTableErrorContext(TableImpl table, List<ColumnImpl> cols, String tableName, Collection<String> colNames) {
        if (table != null) {
            tableName = table.getName();
        }
        if (cols != null) {
            colNames = getColumnNames(cols);
        }

        return ToStringBuilder.valueBuilder(tableName).append(null, colNames).toString();
    }

    /**
     * Appends both sides of the relationship to the given message.
     */
    private String withErrorContext(String msg) {
        return msg
            + "(Rel="
            + getTableErrorContext(primaryTable, primaryCols, relationship.getFromTable(), relationship.getFromColumns())
            + " -> "
            + getTableErrorContext(secondaryTable, secondaryCols, relationship.getToTable(), relationship.getToColumns())
            + ")";
    }
}
