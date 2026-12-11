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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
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
 * <li>the rows of each table are sorted, so a regenerated file only differs where the data differs</li>
 * <li>PostgreSQL: {@code dml.xml} ends with a changeset that moves every sequence to its position in the source
 * database (from the {@code sequences.tsv} the generator writes), because inserts with explicit ids don't move
 * them</li>
 * </ul>
 * It only reads files, so it can be run again without a database. Arguments:
 * {@code <postgresql|mysql> <raw dir> <output dir> <release>}, where both directories hold {@code tenant/} and
 * {@code tenant-store/} of one variant.
 */
public final class AggregatedChangelogPostProcessor {

    static final String NAMESPACE = "http://www.liquibase.org/xml/ns/dbchangelog";
    static final String AUTHOR = "fineract";
    static final List<String> DATABASES = List.of("tenant", "tenant-store");
    static final String SEQUENCES_FILE = "sequences.tsv";

    private static final Pattern RELEASE = Pattern.compile("\\d+\\.\\d+\\.\\d+");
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
        if (args.length != 4) {
            throw new IllegalArgumentException(
                    "Usage: AggregatedChangelogPostProcessor <postgresql|mysql> <raw dir> <output dir> <release>");
        }
        process(args[0].toLowerCase(Locale.ROOT), Path.of(args[1]), Path.of(args[2]), args[3]);
    }

    static void process(String dbType, Path rawDir, Path outputDir, String release) throws Exception {
        if (!RELEASE.matcher(release).matches()) {
            throw new IllegalArgumentException("Release must look like 1.18.0, not " + release);
        }
        String dbms = dbms(dbType);
        for (String database : DATABASES) {
            Path raw = rawDir.resolve(database);
            Path out = outputDir.resolve(database);
            Files.createDirectories(out);

            Document ddl = parse(raw.resolve("ddl.xml"));
            Document dml = parse(raw.resolve("dml.xml"));
            Document fk = emptyCopy(ddl);
            moveForeignKeys(ddl, fk);
            sortRows(dml);
            Path sequences = raw.resolve(SEQUENCES_FILE);
            if ("postgresql".equals(dbType) && Files.exists(sequences)) {
                addSetvalChangeSet(dml, Files.readAllLines(sequences, StandardCharsets.UTF_8));
            }

            String logicalDir = "db/changelog/" + database + "/aggregated/" + dbType + "/";
            finish(ddl, release, "ddl", logicalDir + "ddl.xml", dbms);
            finish(dml, release, "dml", logicalDir + "dml.xml", dbms);
            finish(fk, release, "fk", logicalDir + "fk.xml", dbms);
            write(ddl, out.resolve("ddl.xml"));
            write(dml, out.resolve("dml.xml"));
            write(fk, out.resolve("fk.xml"));
        }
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
