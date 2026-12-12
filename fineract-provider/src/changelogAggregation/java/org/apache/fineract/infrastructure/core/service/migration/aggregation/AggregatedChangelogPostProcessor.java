/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.infrastructure.core.service.migration.aggregation;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerException;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/**
 * Turns the raw {@code generateChangelog} output of {@link AggregatedChangelogGenerator} into the aggregated
 * changelogs:
 * <ul>
 * <li>changeset ids become {@code <release>-<ddl|dml|fk>-<n>}, the author {@code fineract}, and every changeset gets
 * the {@code dbms} of its variant</li>
 * <li>each file gets a fixed {@code logicalFilePath}, so the changesets keep their identity wherever the file is loaded
 * from</li>
 * <li>foreign keys move from {@code ddl.xml} to their own {@code fk.xml}, which runs after the data</li>
 * <li>default values the database would not take back as written are fixed ({@code curdate()} on MySQL,
 * {@code DEFAULT NULL::character varying} on PostgreSQL)</li>
 * <li>indexes and unique constraints keep their source names, and indexes that {@code generateChangelog} leaves out are
 * added back (from the {@code indexes.tsv} the generator writes)</li>
 * <li>check constraints, which {@code generateChangelog} leaves out, are added, and foreign keys get the update and
 * delete rules of the source database</li>
 * <li>the tenant store rows that depend on runtime properties are left out (see
 * {@link #RUNTIME_TENANT_STORE_TABLES})</li>
 * <li>values that the changelogs set to the time of the install ({@code ${current_datetime}}, {@code ${current_date}})
 * get that function back instead of the time the source database was built, see {@link #restoreInstallTimeValues}</li>
 * <li>the rows of each table are sorted, so a regenerated file only differs where the data differs</li>
 * <li>PostgreSQL: {@code dml.xml} ends with a changeset that moves every sequence to its position in the source
 * database (from the {@code sequences.tsv} the generator writes), because inserts with explicit ids don't move
 * them</li>
 * <li>every changeset gets the precondition that skips it (MARK_RAN) on a database that already has the previous
 * release, see {@link #addPreconditions}</li>
 * </ul>
 * It only reads files, so it can be run again without a database. Arguments:
 * {@code <postgresql|mysql> <raw dir> <output dir> <release> <previous release|none>}, where both directories hold
 * {@code tenant/} and {@code tenant-store/} of one variant.
 */
public final class AggregatedChangelogPostProcessor {

    static final String NAMESPACE = "http://www.liquibase.org/xml/ns/dbchangelog";
    static final String AUTHOR = "fineract";
    static final List<String> DATABASES = List.of("tenant", "tenant-store");
    static final String SEQUENCES_FILE = "sequences.tsv";
    static final String INDEXES_FILE = "indexes.tsv";
    static final String FOREIGN_KEY_RULES_FILE = "foreign-key-rules.tsv";
    static final String CHECK_CONSTRAINTS_FILE = "check-constraints.tsv";
    static final String TINYINT1_COLUMNS_FILE = "tinyint1-columns.tsv";
    static final String BUILD_WINDOW_FILE = "build-window.tsv";
    /** Value of the previous release argument that leaves the preconditions out. */
    static final String NO_PREVIOUS_RELEASE = "none";

    /**
     * Tenant store tables whose rows depend on runtime properties and the encryption key (the default tenant and its
     * connection). They are left out of the generated data; the hand-kept
     * {@code db/changelog/tenant-store/aggregated/default-tenant.xml} inserts them from the changelog parameters.
     */
    static final Set<String> RUNTIME_TENANT_STORE_TABLES = Set.of("tenant_server_connections", "tenants");

    private static final Pattern RELEASE = Pattern.compile("\\d+\\.\\d+\\.\\d+");
    private static final Pattern POSTGRESQL_NULL_DEFAULT = Pattern.compile("(?i)NULL::[a-z ]+");
    private static final Pattern MYSQL_DEFAULT_WITHOUT_PARENTHESES = Pattern
            .compile("(?i)(CURRENT_TIMESTAMP|NOW|LOCALTIME|LOCALTIMESTAMP)(\\(\\d*\\))?");
    private static final Pattern DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");
    private static final Pattern DATE_TIME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?");
    private static final String LICENSE = """

                Licensed to the Apache Software Foundation (ASF) under one
                or more contributor license agreements. See the NOTICE file
                distributed with this work for additional information
                regarding copyright ownership. The ASF licenses this file
                to you under the Apache License, Version 2.0 (the
                "License"); you may not use this file except in compliance
                with the License. You may obtain a copy of the License at

                http://www.apache.org/licenses/LICENSE-2.0

                Unless required by applicable law or agreed to in writing,
                software distributed under the License is distributed on an
                "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
                KIND, either express or implied. See the License for the
                specific language governing permissions and limitations
                under the License.

            """;

    private AggregatedChangelogPostProcessor() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 5) {
            throw new IllegalArgumentException(
                    "Usage: AggregatedChangelogPostProcessor <postgresql|mysql> <raw dir> <output dir> <release> <previous release|none>");
        }
        process(args[0].toLowerCase(Locale.ROOT), Path.of(args[1]), Path.of(args[2]), args[3], args[4]);
    }

    /**
     * Same as {@link #process(String, Path, Path, String, String)} without preconditions.
     */
    static void process(String dbType, Path rawDir, Path outputDir, String release) throws Exception {
        process(dbType, rawDir, outputDir, release, NO_PREVIOUS_RELEASE);
    }

    /**
     * Writes the aggregated changelogs of one variant. {@code previousRelease} is the release whose marker makes the
     * changesets MARK_RAN (for example {@code 1.17.0}), or {@link #NO_PREVIOUS_RELEASE} to leave the preconditions out.
     */
    static void process(String dbType, Path rawDir, Path outputDir, String release, String previousRelease) throws Exception {
        checkReleases(release, previousRelease);
        String dbms = dbms(dbType);
        for (String database : DATABASES) {
            Path raw = rawDir.resolve(database);
            Path out = outputDir.resolve(database);
            Files.createDirectories(out);

            Document ddl = parse(raw.resolve("ddl.xml"));
            Document dml = parse(raw.resolve("dml.xml"));
            Document fk = emptyCopy(ddl);
            fixDefaultValues(ddl, dbType);
            moveForeignKeys(ddl, fk);
            restoreIndexes(ddl, fk, readSourceFile(raw, INDEXES_FILE));
            addCheckConstraints(ddl, readSourceFile(raw, CHECK_CONSTRAINTS_FILE));
            setTinyint1Types(ddl, readSourceFile(raw, TINYINT1_COLUMNS_FILE));
            applyForeignKeyRules(fk, readSourceFile(raw, FOREIGN_KEY_RULES_FILE));
            if ("tenant-store".equals(database)) {
                removeRows(dml, RUNTIME_TENANT_STORE_TABLES);
            }
            restoreInstallTimeValues(dml, dbType, readSourceFile(raw, BUILD_WINDOW_FILE));
            sortRows(dml);
            if ("postgresql".equals(dbType)) {
                addSetvalChangeSet(dml, readSourceFile(raw, SEQUENCES_FILE));
            }

            String logicalDir = "db/changelog/" + database + "/aggregated/" + dbType + "/";
            finish(ddl, release, "ddl", logicalDir + "ddl.xml", dbms);
            finish(dml, release, "dml", logicalDir + "dml.xml", dbms);
            finish(fk, release, "fk", logicalDir + "fk.xml", dbms);
            if (!NO_PREVIOUS_RELEASE.equals(previousRelease)) {
                for (Document changelog : List.of(ddl, dml, fk)) {
                    addPreconditions(changelog, database, previousRelease);
                }
            }
            write(ddl, out.resolve("ddl.xml"));
            write(dml, out.resolve("dml.xml"));
            write(fk, out.resolve("fk.xml"));
        }
    }

    static void checkReleases(String release, String previousRelease) {
        if (!RELEASE.matcher(release).matches()) {
            throw new IllegalArgumentException("Release must look like 1.18.0, not " + release);
        }
        if (!NO_PREVIOUS_RELEASE.equals(previousRelease) && !RELEASE.matcher(previousRelease).matches()) {
            throw new IllegalArgumentException(
                    "Previous release must look like 1.17.0 or be " + NO_PREVIOUS_RELEASE + ", not " + previousRelease);
        }
    }

    /**
     * The lines of one of the files the generator writes next to the raw changelogs, or none if it did not write it.
     */
    private static List<String> readSourceFile(Path rawDir, String fileName) throws IOException {
        Path file = rawDir.resolve(fileName);
        return Files.exists(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
    }

    static String dbms(String dbType) {
        return switch (dbType) {
            case "postgresql" -> "postgresql";
            case "mysql" -> "mysql,mariadb";
            default -> throw new IllegalArgumentException("Database type must be postgresql or mysql, not " + dbType);
        };
    }

    /**
     * Moves every changeset that only adds foreign keys to {@code fk}, in the same order. The aggregated data is
     * inserted table by table, so the foreign keys can only be added after it.
     */
    static void moveForeignKeys(Document ddl, Document fk) {
        for (Element changeSet : changeSets(ddl)) {
            List<Element> changes = childElements(changeSet);
            boolean onlyForeignKeys = !changes.isEmpty()
                    && changes.stream().allMatch(change -> "addForeignKeyConstraint".equals(change.getLocalName()));
            if (onlyForeignKeys) {
                changeSet.getParentNode().removeChild(changeSet);
                fk.getDocumentElement().appendChild(fk.importNode(changeSet, true));
            }
        }
    }

    /**
     * Fixes default values that {@code generateChangelog} writes in a form the database does not take back:
     * <ul>
     * <li>PostgreSQL: a column with an explicit {@code DEFAULT NULL::character varying} comes out as
     * {@code defaultValue}, which would make the default the string {@code 'NULL::character varying'}. It becomes a
     * {@code defaultValueComputed}, like the {@code NULL::numeric} ones already are.</li>
     * <li>MySQL: an expression default such as {@code curdate()} must be in parentheses; only the
     * {@code CURRENT_TIMESTAMP} family may be written without them.</li>
     * </ul>
     */
    static void fixDefaultValues(Document ddl, String dbType) {
        for (Element column : elements(ddl, "column")) {
            if ("postgresql".equals(dbType)) {
                String value = column.getAttribute("defaultValue");
                if (POSTGRESQL_NULL_DEFAULT.matcher(value).matches()) {
                    column.removeAttribute("defaultValue");
                    column.setAttribute("defaultValueComputed", value);
                }
            } else {
                String computed = column.getAttribute("defaultValueComputed");
                if (!computed.isEmpty() && !computed.startsWith("(") && !MYSQL_DEFAULT_WITHOUT_PARENTHESES.matcher(computed).matches()) {
                    column.setAttribute("defaultValueComputed", "(" + computed + ")");
                }
            }
        }
    }

    /**
     * Gives every index and unique constraint of the source database its source name, and adds the ones that
     * {@code generateChangelog} leaves out. Each line of {@code indexes.tsv} is
     * {@code table<TAB>index<TAB>unique<TAB>columns<TAB>filter}, with the columns comma separated (a descending one
     * ends with {@code " DESC"}); primary keys are not listed.
     * <p>
     * Two things are fixed here. MySQL: single-column unique constraints come out inline on the column, without their
     * name, so the database would name them after the column (for example {@code username} instead of
     * {@code username_org}), and error handling that matches on the name breaks. Both databases: an index with the same
     * columns as another index or unique constraint is left out (for example
     * {@code portfolio_command_source_composite_index}); such an index is added back as a {@code createIndex} changeset
     * at the end of the schema.
     */
    static void restoreIndexes(Document ddl, Document fk, List<String> indexLines) {
        List<SourceIndex> sourceIndexes = new ArrayList<>();
        for (String line : indexLines) {
            if (!line.isBlank()) {
                sourceIndexes.add(SourceIndex.parse(line));
            }
        }
        Set<String> generated = new HashSet<>();
        for (Document changelog : List.of(ddl, fk)) {
            for (Element element : elements(changelog, "*")) {
                String table = element.hasAttribute("baseTableName") ? element.getAttribute("baseTableName")
                        : element.getAttribute("tableName");
                for (String attribute : List.of("indexName", "constraintName")) {
                    if (element.hasAttribute(attribute)) {
                        generated.add(key(table, element.getAttribute(attribute)));
                    }
                }
            }
        }
        Map<String, Set<String>> tableColumns = new HashMap<>();
        for (Element createTable : elements(ddl, "createTable")) {
            String table = createTable.getAttribute("tableName");
            Set<String> columns = tableColumns.computeIfAbsent(table.toLowerCase(Locale.ROOT), name -> new HashSet<>());
            for (Element column : childElements(createTable)) {
                columns.add(column.getAttribute("name").toLowerCase(Locale.ROOT));
                Element constraints = firstChild(column, "constraints");
                if (constraints == null || !"true".equals(constraints.getAttribute("unique"))) {
                    continue;
                }
                if (constraints.hasAttribute("uniqueConstraintName")) {
                    generated.add(key(table, constraints.getAttribute("uniqueConstraintName")));
                    continue;
                }
                String columnName = column.getAttribute("name");
                sourceIndexes.stream()
                        .filter(index -> index.unique() && index.filter().isEmpty() && index.table().equalsIgnoreCase(table)
                                && index.columns().size() == 1 && index.columns().get(0).equalsIgnoreCase(columnName)
                                && !generated.contains(key(table, index.name())))
                        .min(Comparator.comparing((SourceIndex index) -> !index.name().equalsIgnoreCase(columnName))
                                .thenComparing(SourceIndex::name))
                        .ifPresent(index -> {
                            constraints.setAttribute("uniqueConstraintName", index.name());
                            generated.add(key(table, index.name()));
                        });
            }
        }
        for (SourceIndex index : sourceIndexes) {
            if (!generated.contains(key(index.table(), index.name()))) {
                ddl.getDocumentElement().appendChild(createIndexChangeSet(ddl, index, tableColumns));
            }
        }
    }

    private static Element createIndexChangeSet(Document ddl, SourceIndex index, Map<String, Set<String>> tableColumns) {
        Set<String> columns = tableColumns.getOrDefault(index.table().toLowerCase(Locale.ROOT), Set.of());
        if (!index.filter().isEmpty() || !index.columns().stream()
                .allMatch(column -> columns.contains(column.replaceFirst(" DESC$", "").toLowerCase(Locale.ROOT)))) {
            throw new IllegalStateException("Index " + index.name() + " on " + index.table()
                    + " is missing from the generated changelog and is not a plain column index, so it can't be added back: " + index);
        }
        Element createIndex = ddl.createElementNS(NAMESPACE, "createIndex");
        createIndex.setAttribute("indexName", index.name());
        createIndex.setAttribute("tableName", index.table());
        if (index.unique()) {
            createIndex.setAttribute("unique", "true");
        }
        for (String column : index.columns()) {
            Element columnElement = ddl.createElementNS(NAMESPACE, "column");
            columnElement.setAttribute("name", column.replaceFirst(" DESC$", ""));
            if (column.endsWith(" DESC")) {
                columnElement.setAttribute("descending", "true");
            }
            createIndex.appendChild(columnElement);
        }
        Element changeSet = ddl.createElementNS(NAMESPACE, "changeSet");
        changeSet.appendChild(createIndex);
        return changeSet;
    }

    private static String key(String table, String name) {
        return (table + "." + name).toLowerCase(Locale.ROOT);
    }

    record SourceIndex(String table, String name, boolean unique, List<String> columns, String filter) {

        static SourceIndex parse(String line) {
            String[] fields = line.split("\t", -1);
            if (fields.length != 5 || fields[3].isEmpty()) {
                throw new IllegalArgumentException("Bad line in " + INDEXES_FILE + ": " + line);
            }
            return new SourceIndex(fields[0], fields[1], Boolean.parseBoolean(fields[2]), List.of(fields[3].split(",")), fields[4]);
        }
    }

    /**
     * Adds the check constraints of the source database at the end of the schema, one {@code sql} changeset each,
     * because {@code generateChangelog} leaves them out. Each line of {@code check-constraints.tsv} is
     * {@code table<TAB>constraint<TAB>CHECK (condition)}, in the database's own SQL.
     */
    static void addCheckConstraints(Document ddl, List<String> checkLines) {
        for (String line : checkLines) {
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            if (fields.length != 3 || !fields[2].startsWith("CHECK")) {
                throw new IllegalArgumentException("Bad line in " + CHECK_CONSTRAINTS_FILE + ": " + line);
            }
            Element sql = ddl.createElementNS(NAMESPACE, "sql");
            sql.setTextContent("ALTER TABLE " + fields[0] + " ADD CONSTRAINT " + fields[1] + " " + fields[2]);
            Element changeSet = ddl.createElementNS(NAMESPACE, "changeSet");
            changeSet.appendChild(sql);
            ddl.getDocumentElement().appendChild(changeSet);
        }
    }

    /**
     * MySQL: gives the {@code TINYINT(1)} columns of the source database (one {@code table<TAB>column} per line) that
     * type again.
     */
    static void setTinyint1Types(Document ddl, List<String> columnLines) {
        Set<String> columns = new HashSet<>();
        for (String line : columnLines) {
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            if (fields.length != 2) {
                throw new IllegalArgumentException("Bad line in " + TINYINT1_COLUMNS_FILE + ": " + line);
            }
            columns.add(key(fields[0], fields[1]));
        }
        for (Element createTable : elements(ddl, "createTable")) {
            for (Element column : childElements(createTable)) {
                if (columns.contains(key(createTable.getAttribute("tableName"), column.getAttribute("name")))) {
                    column.setAttribute("type", "TINYINT(1)");
                }
            }
        }
    }

    /**
     * Sets the update and delete rule of every foreign key to the one in the source database. Each line of
     * {@code foreign-key-rules.tsv} is {@code table<TAB>constraint<TAB>on update<TAB>on delete}. Needed on MySQL, where
     * the driver reports {@code NO ACTION} as {@code RESTRICT}.
     */
    static void applyForeignKeyRules(Document fk, List<String> ruleLines) {
        Map<String, String[]> rules = new HashMap<>();
        for (String line : ruleLines) {
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            if (fields.length != 4) {
                throw new IllegalArgumentException("Bad line in " + FOREIGN_KEY_RULES_FILE + ": " + line);
            }
            rules.put(key(fields[0], fields[1]), fields);
        }
        for (Element foreignKey : elements(fk, "addForeignKeyConstraint")) {
            String[] rule = rules.get(key(foreignKey.getAttribute("baseTableName"), foreignKey.getAttribute("constraintName")));
            if (rule != null) {
                foreignKey.setAttribute("onUpdate", rule[2]);
                foreignKey.setAttribute("onDelete", rule[3]);
            }
        }
    }

    /**
     * Removes the inserts into the given tables, and the changesets that are then empty.
     */
    static void removeRows(Document dml, Set<String> tables) {
        for (Element changeSet : changeSets(dml)) {
            for (Element change : childElements(changeSet)) {
                if ("insert".equals(change.getLocalName()) && tables.contains(change.getAttribute("tableName").toLowerCase(Locale.ROOT))) {
                    changeSet.removeChild(change);
                }
            }
            if (childElements(changeSet).isEmpty()) {
                changeSet.getParentNode().removeChild(changeSet);
            }
        }
    }

    /**
     * Gives the values that the changelogs set to the time of the install their function back. Some rows are inserted
     * with {@code ${current_datetime}} or {@code ${current_date}} (for example {@code job.create_time} and
     * {@code m_appuser.last_time_password_updated}), and {@code generateChangelog} writes them as the time the source
     * database was built. Every insert value in the build window ({@code build-window.tsv}: {@code start<TAB>end}, in
     * database time, as written by the generator) becomes {@code NOW()} again, and a date between the start and the end
     * date becomes {@code CURRENT_DATE} ({@code CURDATE()} on MySQL), the same functions as the
     * {@code current_datetime} and {@code current_date} properties of {@code db.changelog-master.xml}. Without the
     * window file the values stay as they are.
     */
    static void restoreInstallTimeValues(Document dml, String dbType, List<String> windowLines) {
        List<String> lines = windowLines.stream().filter(line -> !line.isBlank()).toList();
        if (lines.isEmpty()) {
            return;
        }
        String[] window = lines.get(0).split("\t", -1);
        if (lines.size() != 1 || window.length != 2) {
            throw new IllegalArgumentException("Bad " + BUILD_WINDOW_FILE + ": " + lines);
        }
        // MySQL keeps whole seconds, so the window is widened to whole seconds
        LocalDateTime start = LocalDateTime.parse(window[0]).truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime end = LocalDateTime.parse(window[1]).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
        String currentDate = "postgresql".equals(dbType) ? "CURRENT_DATE" : "CURDATE()";
        for (Element insert : elements(dml, "insert")) {
            for (Element column : childElements(insert)) {
                for (String attribute : List.of("valueDate", "value")) {
                    String value = column.getAttribute(attribute);
                    String function = null;
                    if (DATE_TIME.matcher(value).matches()) {
                        LocalDateTime time = LocalDateTime.parse(value);
                        function = time.isBefore(start) || time.isAfter(end) ? null : "NOW()";
                    } else if (DATE.matcher(value).matches()) {
                        LocalDate date = LocalDate.parse(value);
                        function = date.isBefore(start.toLocalDate()) || date.isAfter(end.toLocalDate()) ? null : currentDate;
                    }
                    if (function != null) {
                        column.removeAttribute(attribute);
                        column.setAttribute("valueComputed", function);
                    }
                }
            }
        }
    }

    /**
     * Sorts the inserts of each data changeset by their column values, in column order (numbers as numbers). For most
     * tables that is the id. Liquibase reads the rows without an {@code ORDER BY}, so their order is otherwise up to
     * the database.
     */
    static void sortRows(Document dml) {
        for (Element changeSet : changeSets(dml)) {
            List<Element> inserts = childElements(changeSet);
            if (!inserts.stream().allMatch(change -> "insert".equals(change.getLocalName()))) {
                continue;
            }
            inserts.forEach(changeSet::removeChild);
            inserts.sort(AggregatedChangelogPostProcessor::compareRows);
            inserts.forEach(changeSet::appendChild);
        }
    }

    private static int compareRows(Element left, Element right) {
        List<Element> leftColumns = childElements(left);
        List<Element> rightColumns = childElements(right);
        for (int i = 0; i < Math.min(leftColumns.size(), rightColumns.size()); i++) {
            int result = compareValues(leftColumns.get(i), rightColumns.get(i));
            if (result != 0) {
                return result;
            }
        }
        return Integer.compare(leftColumns.size(), rightColumns.size());
    }

    private static int compareValues(Element left, Element right) {
        String leftNumber = left.getAttribute("valueNumeric");
        String rightNumber = right.getAttribute("valueNumeric");
        if (!leftNumber.isEmpty() && !rightNumber.isEmpty()) {
            return new BigDecimal(leftNumber).compareTo(new BigDecimal(rightNumber));
        }
        return Comparator.nullsFirst(Comparator.<String>naturalOrder()).compare(value(left), value(right));
    }

    private static String value(Element column) {
        for (String attribute : List.of("valueNumeric", "value", "valueBoolean", "valueDate", "valueComputed")) {
            if (column.hasAttribute(attribute)) {
                return column.getAttribute(attribute);
            }
        }
        return null;
    }

    /**
     * Adds one changeset at the end of the data that sets every sequence to its state in the source database. Each line
     * of {@code sequences.tsv} is {@code sequence<TAB>table<TAB>column<TAB>last value<TAB>is called}; table and column
     * are empty for a sequence that no column owns. Owned sequences are found with {@code pg_get_serial_sequence}, so
     * the name of an identity sequence in the installed database does not matter.
     */
    static void addSetvalChangeSet(Document dml, List<String> sequenceLines) {
        StringBuilder sql = new StringBuilder();
        for (String line : sequenceLines) {
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", -1);
            if (fields.length != 5) {
                throw new IllegalArgumentException("Bad line in " + SEQUENCES_FILE + ": " + line);
            }
            String sequence = fields[1].isEmpty() ? quote(fields[0])
                    : "pg_get_serial_sequence(" + quote(fields[1]) + ", " + quote(fields[2]) + ")";
            sql.append("\nSELECT setval(").append(sequence).append(", ").append(Long.parseLong(fields[3])).append(", ")
                    .append(Boolean.parseBoolean(fields[4])).append(");");
        }
        if (sql.isEmpty()) {
            return;
        }
        Element changeSet = dml.createElementNS(NAMESPACE, "changeSet");
        Element sqlElement = dml.createElementNS(NAMESPACE, "sql");
        sqlElement.setTextContent(sql.append('\n').toString());
        changeSet.appendChild(sqlElement);
        dml.getDocumentElement().appendChild(changeSet);
    }

    private static String quote(String identifier) {
        return "'" + identifier.replace("'", "''") + "'";
    }

    /**
     * Sets the fixed {@code logicalFilePath} and gives every changeset its final id, author and {@code dbms}.
     */
    static void finish(Document changelog, String release, String kind, String logicalFilePath, String dbms) {
        Element root = changelog.getDocumentElement();
        root.setAttribute("logicalFilePath", logicalFilePath);
        int number = 1;
        for (Element changeSet : changeSets(changelog)) {
            changeSet.setAttribute("id", release + "-" + kind + "-" + number++);
            changeSet.setAttribute("author", AUTHOR);
            changeSet.setAttribute("dbms", dbms);
        }
    }

    /**
     * The release marker changelog of a database, as written by FINERACT-3381. Its {@code logicalFilePath} is what
     * {@code DATABASECHANGELOG.FILENAME} holds for the marker changesets.
     */
    static String releaseMarkerFile(String database) {
        return "db/changelog/" + database + "/release-markers.xml";
    }

    /**
     * Gives every changeset the precondition that skips it on a database that is already on the previous release, so
     * the aggregated changesets only run on a fresh database:
     *
     * <pre>
     * &lt;preConditions onFail="MARK_RAN"&gt;
     *   &lt;not&gt;&lt;changeSetExecuted id="release-1.17.0" author="fineract" changeLogFile="db/changelog/tenant/release-markers.xml"/&gt;&lt;/not&gt;
     * &lt;/preConditions&gt;
     * </pre>
     *
     * This is the precondition proposed in FINERACT-3383. The rules are to be agreed on dev@; if they change, this is
     * the one place to change (the hand-kept {@code tenant-store/aggregated/default-tenant.xml} has the same
     * precondition).
     */
    static void addPreconditions(Document changelog, String database, String previousRelease) {
        for (Element changeSet : changeSets(changelog)) {
            if (firstChild(changeSet, "preConditions") != null) {
                throw new IllegalStateException("Changeset " + changeSet.getAttribute("id") + " already has preconditions");
            }
            Element changeSetExecuted = changelog.createElementNS(NAMESPACE, "changeSetExecuted");
            changeSetExecuted.setAttribute("id", "release-" + previousRelease);
            changeSetExecuted.setAttribute("author", AUTHOR);
            changeSetExecuted.setAttribute("changeLogFile", releaseMarkerFile(database));
            Element not = changelog.createElementNS(NAMESPACE, "not");
            not.appendChild(changeSetExecuted);
            Element preConditions = changelog.createElementNS(NAMESPACE, "preConditions");
            preConditions.setAttribute("onFail", "MARK_RAN");
            preConditions.appendChild(not);
            changeSet.insertBefore(preConditions, changeSet.getFirstChild());
        }
    }

    static List<Element> changeSets(Document changelog) {
        return childElements(changelog.getDocumentElement()).stream().filter(element -> "changeSet".equals(element.getLocalName()))
                .toList();
    }

    private static List<Element> childElements(Node parent) {
        List<Element> elements = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element element) {
                elements.add(element);
            }
        }
        return elements;
    }

    /**
     * All elements with the given local name ({@code *} for all), anywhere in the document, as a list that stays the
     * same while the document changes.
     */
    private static List<Element> elements(Document changelog, String localName) {
        List<Element> elements = new ArrayList<>();
        NodeList nodes = changelog.getElementsByTagNameNS(NAMESPACE, localName);
        for (int i = 0; i < nodes.getLength(); i++) {
            elements.add((Element) nodes.item(i));
        }
        return elements;
    }

    private static Element firstChild(Element parent, String localName) {
        return childElements(parent).stream().filter(child -> localName.equals(child.getLocalName())).findFirst().orElse(null);
    }

    static Document parse(Path file) throws ParserConfigurationException, SAXException, IOException {
        Document document = documentBuilder().parse(file.toFile());
        removeWhitespace(document.getDocumentElement());
        return document;
    }

    /**
     * A changelog with the same root element (namespaces, schema locations) as {@code changelog}, but no changesets.
     */
    static Document emptyCopy(Document changelog) throws ParserConfigurationException {
        Document document = documentBuilder().newDocument();
        document.appendChild(document.importNode(changelog.getDocumentElement(), false));
        return document;
    }

    private static DocumentBuilder documentBuilder() throws ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        return factory.newDocumentBuilder();
    }

    /**
     * Drops the indentation of the raw file, so the output is indented the same way everywhere, including around moved
     * and added nodes.
     */
    private static void removeWhitespace(Node node) {
        NodeList children = node.getChildNodes();
        for (int i = children.getLength() - 1; i >= 0; i--) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE && child.getTextContent().isBlank() && node.getNodeType() == Node.ELEMENT_NODE
                    && !"sql".equals(node.getLocalName())) {
                node.removeChild(child);
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                removeWhitespace(child);
            }
        }
    }

    static void write(Document changelog, Path file) throws TransformerException, IOException {
        TransformerFactory factory = TransformerFactory.newInstance();
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
        Transformer transformer = factory.newTransformer();
        transformer.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes");
        transformer.setOutputProperty(OutputKeys.INDENT, "yes");
        transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "4");
        try (Writer writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!--\n" + LICENSE + "-->\n");
            writer.write("<!-- Generated by the generateAggregatedChangelogs Gradle task. Do not edit by hand. -->\n");
            transformer.transform(new DOMSource(changelog.getDocumentElement()), new StreamResult(writer));
            writer.write("\n");
        }
    }
}
