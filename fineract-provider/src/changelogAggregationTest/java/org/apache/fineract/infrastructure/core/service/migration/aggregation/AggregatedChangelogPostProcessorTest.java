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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

class AggregatedChangelogPostProcessorTest {

    private static final String HEADER = """
            <?xml version="1.1" encoding="UTF-8" standalone="no"?>
            <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog" \
            xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" \
            xsi:schemaLocation="http://www.liquibase.org/xml/ns/dbchangelog \
            http://www.liquibase.org/xml/ns/dbchangelog/dbchangelog-latest.xsd">
            """;

    private static final String RAW_DDL = HEADER + """
                <changeSet author="someone" id="1796898832689-1">
                    <createTable tableName="m_office">
                        <column autoIncrement="true" name="id" type="BIGINT"/>
                        <column name="parent_id" type="BIGINT"/>
                    </createTable>
                </changeSet>
                <changeSet author="someone" id="1796898832689-2">
                    <addForeignKeyConstraint baseColumnNames="parent_id" baseTableName="m_office" constraintName="fk_parent" \
            referencedColumnNames="id" referencedTableName="m_office"/>
                </changeSet>
                <changeSet author="someone" id="1796898832689-3">
                    <createIndex indexName="ix_parent" tableName="m_office">
                        <column name="parent_id"/>
                    </createIndex>
                </changeSet>
            </databaseChangeLog>
            """;

    private static final String RAW_DML = HEADER + """
                <changeSet author="someone" id="1796898834227-1">
                    <insert tableName="m_office">
                        <column name="id" valueNumeric="10"/>
                        <column name="name" value="ten"/>
                    </insert>
                    <insert tableName="m_office">
                        <column name="id" valueNumeric="9"/>
                        <column name="name" value="nine&#10;second line"/>
                    </insert>
                </changeSet>
                <changeSet author="someone" id="1796898834227-2">
                    <insert tableName="m_role_permission">
                        <column name="role_id" valueNumeric="2"/>
                        <column name="permission_id" valueNumeric="1"/>
                    </insert>
                    <insert tableName="m_role_permission">
                        <column name="role_id" valueNumeric="1"/>
                        <column name="permission_id" valueNumeric="7"/>
                    </insert>
                    <insert tableName="m_role_permission">
                        <column name="role_id" valueNumeric="1"/>
                        <column name="permission_id" valueNumeric="3"/>
                    </insert>
                </changeSet>
            </databaseChangeLog>
            """;

    private static final String SEQUENCES = """
            m_office_id_seq\tm_office\tid\t11\tfalse
            batch_job_seq\t\t\t5\ttrue
            """;

    @TempDir
    Path raw;

    @TempDir
    Path out;

    @BeforeEach
    void writeRawFiles() throws Exception {
        for (String database : AggregatedChangelogPostProcessor.DATABASES) {
            Path dir = Files.createDirectories(raw.resolve(database));
            Files.writeString(dir.resolve("ddl.xml"), RAW_DDL, StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("dml.xml"), RAW_DML, StandardCharsets.UTF_8);
            Files.writeString(dir.resolve(AggregatedChangelogPostProcessor.SEQUENCES_FILE), SEQUENCES, StandardCharsets.UTF_8);
        }
    }

    @Test
    void setsIdsAuthorDbmsAndLogicalFilePath() throws Exception {
        AggregatedChangelogPostProcessor.process("mysql", raw, out, "1.18.0");

        for (String database : AggregatedChangelogPostProcessor.DATABASES) {
            for (String kind : List.of("ddl", "dml", "fk")) {
                Document changelog = AggregatedChangelogPostProcessor.parse(out.resolve(database).resolve(kind + ".xml"));
                assertThat(changelog.getDocumentElement().getAttribute("logicalFilePath"))
                        .isEqualTo("db/changelog/" + database + "/aggregated/mysql/" + kind + ".xml");
                List<Element> changeSets = AggregatedChangelogPostProcessor.changeSets(changelog);
                assertThat(changeSets).isNotEmpty();
                for (int i = 0; i < changeSets.size(); i++) {
                    Element changeSet = changeSets.get(i);
                    assertThat(changeSet.getAttribute("id")).isEqualTo("1.18.0-" + kind + "-" + (i + 1));
                    assertThat(changeSet.getAttribute("author")).isEqualTo("fineract");
                    assertThat(changeSet.getAttribute("dbms")).isEqualTo("mysql,mariadb");
                }
            }
        }
    }

    @Test
    void movesForeignKeysToTheirOwnFile() throws Exception {
        AggregatedChangelogPostProcessor.process("postgresql", raw, out, "1.18.0");

        String ddl = Files.readString(out.resolve("tenant/ddl.xml"), StandardCharsets.UTF_8);
        String fk = Files.readString(out.resolve("tenant/fk.xml"), StandardCharsets.UTF_8);
        assertThat(ddl).contains("<createTable", "<createIndex").doesNotContain("addForeignKeyConstraint");
        assertThat(fk).contains("constraintName=\"fk_parent\"").doesNotContain("createTable");
        assertThat(fk).contains("Licensed to the Apache Software Foundation");
        assertThat(AggregatedChangelogPostProcessor.changeSets(AggregatedChangelogPostProcessor.parse(out.resolve("tenant/ddl.xml"))))
                .hasSize(2);
    }

    @Test
    void sortsRowsByTheirColumnValues() throws Exception {
        AggregatedChangelogPostProcessor.process("postgresql", raw, out, "1.18.0");

        String dml = Files.readString(out.resolve("tenant/dml.xml"), StandardCharsets.UTF_8);
        assertThat(dml.indexOf("valueNumeric=\"9\"")).isLessThan(dml.indexOf("valueNumeric=\"10\""));
        assertThat(dml.indexOf("valueNumeric=\"3\"")).isLessThan(dml.indexOf("valueNumeric=\"7\""));
        assertThat(dml.indexOf("valueNumeric=\"7\"")).isLessThan(dml.indexOf("<column name=\"role_id\" valueNumeric=\"2\""));
        // a line break inside a value survives the round trip
        assertThat(dml).contains("value=\"nine&#10;second line\"");
    }

    @Test
    void addsSequencePositionsAtTheEndOfThePostgresqlData() throws Exception {
        AggregatedChangelogPostProcessor.process("postgresql", raw, out, "1.18.0");

        Document dml = AggregatedChangelogPostProcessor.parse(out.resolve("tenant/dml.xml"));
        List<Element> changeSets = AggregatedChangelogPostProcessor.changeSets(dml);
        Element last = changeSets.get(changeSets.size() - 1);
        assertThat(last.getAttribute("id")).isEqualTo("1.18.0-dml-3");
        assertThat(last.getTextContent()).contains("SELECT setval(pg_get_serial_sequence('m_office', 'id'), 11, false);",
                "SELECT setval('batch_job_seq', 5, true);");
    }

    @Test
    void addsNoSequencePositionsToTheMysqlData() throws Exception {
        AggregatedChangelogPostProcessor.process("mysql", raw, out, "1.18.0");

        assertThat(Files.readString(out.resolve("tenant/dml.xml"), StandardCharsets.UTF_8)).doesNotContain("setval");
    }

    @Test
    void rejectsABadReleaseOrDatabaseType() {
        assertThatThrownBy(() -> AggregatedChangelogPostProcessor.process("postgresql", raw, out, "1.18"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AggregatedChangelogPostProcessor.process("oracle", raw, out, "1.18.0"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
