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
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ChangelogArchiverTest {

    private static final String PROVIDER = "fineract-provider/src/main/resources/db/changelog/";
    private static final String LOAN = "fineract-loan/src/main/resources/db/changelog/tenant/module/loan/";

    @TempDir
    Path root;

    @BeforeEach
    void writeChangelogs() throws Exception {
        write(PROVIDER + "db.changelog-master.xml", changelog(
                """
                            <include file="tenant/initial-switch-changelog-tenant.xml" relativeToChangelogFile="true" context="tenant_db AND initial_switch"/>
                            <include file="tenant/changelog-tenant.xml" relativeToChangelogFile="true" context="tenant_db AND !initial_switch"/>
                            <!-- <include file="tenant/commented-out.xml" relativeToChangelogFile="true"/> -->
                            <include file="db/changelog/tenant/module/loan/module-changelog-master.xml" context="tenant_db AND !initial_switch"/>
                            <includeAll path="db/custom-changelog" errorIfMissingOrEmpty="false" context="tenant_db AND custom_changelog"/>
                            <include file="tenant/release-markers.xml" relativeToChangelogFile="true" context="tenant_db AND !initial_switch"/>
                        """));
        write(PROVIDER + "tenant/initial-switch-changelog-tenant.xml", changelog("""
                    <include file="parts/0001_initial_schema.xml" relativeToChangelogFile="true" context="initial_switch"/>
                """));
        write(PROVIDER + "tenant/changelog-tenant.xml", changelog("""
                    <include file="parts/0003_shipped.xml" relativeToChangelogFile="true"/>
                    <!--
                    <include file="parts/0099_commented_out.xml" relativeToChangelogFile="true"/>
                    -->
                    <include file="parts/0004_added_after_the_release.xml" relativeToChangelogFile="true" />
                """));
        write(LOAN + "module-changelog-master.xml", changelog("""
                  <include relativeToChangelogFile="true" file="parts/1001_shipped.xml"/>
                """));
        write(PROVIDER + "tenant/release-markers.xml", """
                <databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog"
                                   logicalFilePath="db/changelog/tenant/release-markers.xml">
                    <changeSet author="fineract" id="release-1.17.0"><tagDatabase tag="1.17.0"/></changeSet>
                </databaseChangeLog>
                """);
        for (String part : List.of(PROVIDER + "tenant/parts/0001_initial_schema.xml", PROVIDER + "tenant/parts/0003_shipped.xml",
                PROVIDER + "tenant/parts/0004_added_after_the_release.xml", LOAN + "parts/1001_shipped.xml",
                PROVIDER + "tenant/upgrades/0000_upgrade_to_1.6.xml")) {
            write(part, changelog("    <changeSet author=\"fineract\" id=\"1\"><sql>SELECT 1</sql></changeSet>\n"));
        }
    }

    private static final Set<String> RELEASE_FILES = Set.of(PROVIDER + "db.changelog-master.xml",
            PROVIDER + "tenant/initial-switch-changelog-tenant.xml", PROVIDER + "tenant/changelog-tenant.xml",
            PROVIDER + "tenant/release-markers.xml", PROVIDER + "tenant/parts/0001_initial_schema.xml",
            PROVIDER + "tenant/parts/0003_shipped.xml", LOAN + "module-changelog-master.xml", LOAN + "parts/1001_shipped.xml");

    @Test
    void archivesWhatShippedAndKeepsTheRest() throws Exception {
        ChangelogArchiver.Plan plan = ChangelogArchiver.plan(root, RELEASE_FILES, "src/archive",
                List.of("fineract-provider/src/main/resources/db/changelog/tenant/upgrades"));

        assertThat(plan.moves().keySet()).containsExactlyInAnyOrder(file(PROVIDER + "tenant/parts/0001_initial_schema.xml"),
                file(PROVIDER + "tenant/initial-switch-changelog-tenant.xml"), file(PROVIDER + "tenant/parts/0003_shipped.xml"),
                file(LOAN + "parts/1001_shipped.xml"), file(PROVIDER + "tenant/upgrades/0000_upgrade_to_1.6.xml"));
        assertThat(plan.moves()).containsEntry(file(LOAN + "parts/1001_shipped.xml"),
                file("fineract-loan/src/archive/db/changelog/tenant/module/loan/parts/1001_shipped.xml"));
        assertThat(plan.kept()).containsExactlyInAnyOrder(file(PROVIDER + "tenant/parts/0004_added_after_the_release.xml"),
                file(PROVIDER + "tenant/release-markers.xml"));

        plan.apply();

        assertThat(file("fineract-provider/src/archive/db/changelog/tenant/parts/0003_shipped.xml")).exists();
        assertThat(file("fineract-provider/src/archive/db/changelog/tenant/initial-switch-changelog-tenant.xml")).exists();
        assertThat(file("fineract-provider/src/archive/db/changelog/tenant/parts/0001_initial_schema.xml")).exists();
        assertThat(file(PROVIDER + "tenant/parts/0003_shipped.xml")).doesNotExist();
        assertThat(file(PROVIDER + "tenant/parts/0004_added_after_the_release.xml")).exists();

        String master = read(PROVIDER + "db.changelog-master.xml");
        assertThat(master).doesNotContain("initial-switch-changelog-tenant.xml").contains("tenant/changelog-tenant.xml")
                .contains("module/loan/module-changelog-master.xml").contains("includeAll").contains("release-markers.xml")
                .contains("commented-out.xml");
        assertThat(read(PROVIDER + "tenant/changelog-tenant.xml")).doesNotContain("0003_shipped").contains("0004_added_after_the_release")
                .contains("0099_commented_out");
        assertThat(read(LOAN + "module-changelog-master.xml")).doesNotContain("<include ").contains("</databaseChangeLog>");
    }

    @Test
    void archivesEverythingReachableWithoutARelease() throws Exception {
        ChangelogArchiver.Plan plan = ChangelogArchiver.plan(root, null, "src/archive", List.of());

        assertThat(plan.moves()).containsKey(file(PROVIDER + "tenant/parts/0004_added_after_the_release.xml"));
        assertThat(plan.kept()).containsExactly(file(PROVIDER + "tenant/release-markers.xml"));
    }

    @Test
    void refusesAnArchiveThatLiquibaseCouldLoad() {
        assertThatThrownBy(() -> ChangelogArchiver.plan(root, null, "src/main/resources/db/archive", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesAnIncludeThatIsNotAloneOnItsLine() throws Exception {
        write(LOAN + "module-changelog-master.xml", changelog("""
                  <include relativeToChangelogFile="true"
                           file="parts/1001_shipped.xml"/>
                """));

        assertThatThrownBy(() -> ChangelogArchiver.plan(root, null, "src/archive", List.of())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("alone on its line");
    }

    @Test
    void refusesAnIncludedFileThatDoesNotExist() throws Exception {
        Files.delete(file(LOAN + "parts/1001_shipped.xml"));

        assertThatThrownBy(() -> ChangelogArchiver.plan(root, null, "src/archive", List.of())).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("1001_shipped.xml");
    }

    private static String changelog(String body) {
        return "<databaseChangeLog xmlns=\"http://www.liquibase.org/xml/ns/dbchangelog\">\n" + body + "</databaseChangeLog>\n";
    }

    private Path file(String path) {
        return root.resolve(path);
    }

    private String read(String path) throws Exception {
        return Files.readString(file(path), StandardCharsets.UTF_8);
    }

    private void write(String path, String content) throws Exception {
        Files.createDirectories(file(path).getParent());
        Files.writeString(file(path), content, StandardCharsets.UTF_8);
    }
}
