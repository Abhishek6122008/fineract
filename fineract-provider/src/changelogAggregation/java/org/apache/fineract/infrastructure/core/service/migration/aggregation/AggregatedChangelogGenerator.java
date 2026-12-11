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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import liquibase.Scope;
import liquibase.command.CommandScope;
import liquibase.command.core.GenerateChangelogCommandStep;
import liquibase.command.core.helpers.DbUrlConnectionArgumentsCommandStep;
import liquibase.command.core.helpers.PreCompareCommandStep;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LiquibaseException;
import org.apache.fineract.infrastructure.core.config.FineractProperties;
import org.apache.fineract.infrastructure.core.service.database.DatabasePasswordEncryptor;
import org.apache.fineract.infrastructure.core.service.migration.ExtendedSpringLiquibase;
import org.apache.fineract.infrastructure.core.service.migration.ExtendedSpringLiquibaseBuilder;
import org.apache.fineract.infrastructure.core.service.migration.TenantDatabaseUpgradeService;
import org.apache.fineract.infrastructure.core.service.migration.TenantPasswordEncryptionTask;
import org.apache.fineract.infrastructure.core.service.migration.TenantReadOnlyPasswordEncryptionTask;
import org.springframework.boot.liquibase.autoconfigure.LiquibaseProperties;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * Builds a fresh tenant store and a fresh tenant database through {@code db.changelog-master.xml}, the same way
 * {@link TenantDatabaseUpgradeService} does on a first start, and runs Liquibase {@code generateChangelog} on each:
 * once for the schema (DDL) and once for the data (DML).
 * <p>
 * The raw Liquibase output goes to {@code <output dir>/raw/<db type>/}, together with the sequence positions on
 * PostgreSQL. {@link AggregatedChangelogPostProcessor} then writes the aggregated changelogs to
 * {@code <output dir>/<db type>/}.
 * <p>
 * Arguments: {@code <postgresql|mysql> <tenant store jdbc url> <tenant jdbc url> <username> <output dir> <release>}.
 * The password is read from the {@code AGGREGATION_DB_PASSWORD} environment variable. Both databases must be empty.
 */
public final class AggregatedChangelogGenerator {

    static final String MASTER_CHANGELOG = "classpath:/db/changelog/db.changelog-master.xml";
    static final String PASSWORD_ENV = "AGGREGATION_DB_PASSWORD";
    static final String DDL_DIFF_TYPES = "tables,columns,indexes,foreignkeys,primarykeys,uniqueconstraints,sequences,views";
    static final String DML_DIFF_TYPES = "data";
    static final String AUTHOR = "fineract";

    /**
     * Every sequence of the current schema, with the table column that owns it (serial or identity), if any, and its
     * state. {@code pg_sequences.last_value} is null when {@code is_called} is false, which is the state the
     * changelogs' own {@code setval(..., false)} calls leave behind, so the state is read from the sequence itself.
     */
    static final String SEQUENCE_POSITIONS_SQL = """
            SELECT s.sequencename, t.relname, a.attname, (xpath('/row/last_value/text()', v.state))[1]::text,
                (xpath('/row/is_called/text()', v.state))[1]::text, s.start_value
            FROM pg_sequences s
            CROSS JOIN LATERAL (SELECT query_to_xml(format('SELECT last_value, is_called FROM %I.%I', s.schemaname, s.sequencename),
                false, true, '') AS state) v
            JOIN pg_class c ON c.relname = s.sequencename AND c.relkind = 'S' AND c.relnamespace = to_regnamespace(s.schemaname)
            LEFT JOIN pg_depend d ON d.objid = c.oid AND d.classid = 'pg_class'::regclass
                AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i')
            LEFT JOIN pg_class t ON t.oid = d.refobjid
            LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = d.refobjsubid
            WHERE s.schemaname = current_schema()
            ORDER BY s.sequencename
            """;

    // Same default as fineract.tenant.config.rounding-mode in application.properties
    static final Map<String, String> TENANT_CHANGELOG_PARAMETERS = Map.of("fineract.tenant.rounding-mode", "6");

    /**
     * The tenant store changelogs read the default tenant's connection details from these parameters (see
     * {@code spring.liquibase.parameters.*} in application.properties). The values are the application.properties
     * defaults. The rows that hold them are not meant to end up in the aggregated files as they are: they depend on
     * runtime properties and the encryption key, so they are kept in a hand-written parameterized changelog instead.
     */
    static final Map<String, String> TENANT_STORE_CHANGELOG_PARAMETERS = Map.ofEntries(Map.entry("fineract.tenant.identifier", "default"),
            Map.entry("fineract.tenant.description", "Default Demo Tenant"), Map.entry("fineract.tenant.timezone", "Asia/Kolkata"),
            Map.entry("fineract.tenant.schema-name", "fineract_default"), Map.entry("fineract.tenant.host", "localhost"),
            Map.entry("fineract.tenant.port", "5432"), Map.entry("fineract.tenant.username", "root"),
            Map.entry("fineract.tenant.password", "postgres"), Map.entry("fineract.tenant.parameters", ""),
            Map.entry("fineract.tenant.read-only-host", ""), Map.entry("fineract.tenant.read-only-port", ""),
            Map.entry("fineract.tenant.read-only-username", ""), Map.entry("fineract.tenant.read-only-password", ""),
            Map.entry("fineract.tenant.read-only-parameters", ""), Map.entry("fineract.tenant.read-only-name", ""));

    // Same default as fineract.tenant.master-password in application.properties
    static final String MASTER_PASSWORD = "fineract";

    private AggregatedChangelogGenerator() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 6) {
            throw new IllegalArgumentException(
                    "Usage: AggregatedChangelogGenerator <postgresql|mysql> <tenant store jdbc url> <tenant jdbc url> <username> <output dir> <release>");
        }
        String dbType = args[0].toLowerCase(Locale.ROOT);
        if (!List.of("postgresql", "mysql").contains(dbType)) {
            throw new IllegalArgumentException("Database type must be postgresql or mysql, not " + args[0]);
        }
        String tenantStoreUrl = args[1];
        String tenantUrl = args[2];
        String username = args[3];
        String password = System.getenv().getOrDefault(PASSWORD_ENV, "");
        Path rawDir = Path.of(args[4]).resolve("raw").resolve(dbType);
        Path outputDir = Path.of(args[4]).resolve(dbType);
        String release = args[5];

        System.setProperty("liquibase.analytics.enabled", "false");
        try (Connection tenantStore = DriverManager.getConnection(tenantStoreUrl, username, password);
                Connection tenant = DriverManager.getConnection(tenantUrl, username, password)) {
            checkEmpty(tenantStore);
            checkEmpty(tenant);
            buildTenantStore(tenantStore, dbType);
            generateDdlAndDml(tenantStore, dbType, rawDir.resolve("tenant-store"));
            buildTenantDatabase(tenant, dbType);
            generateDdlAndDml(tenant, dbType, rawDir.resolve("tenant"));
        }
        AggregatedChangelogPostProcessor.process(dbType, rawDir, outputDir, release);
    }

    private static void generateDdlAndDml(Connection connection, String dbType, Path outputDir) throws Exception {
        Files.createDirectories(outputDir);
        generateChangelog(connection, outputDir.resolve("ddl.xml"), DDL_DIFF_TYPES);
        generateChangelog(connection, outputDir.resolve("dml.xml"), DML_DIFF_TYPES);
        if ("postgresql".equals(dbType)) {
            writeSequencePositions(connection, outputDir.resolve(AggregatedChangelogPostProcessor.SEQUENCES_FILE));
        }
    }

    /**
     * Writes the state of every PostgreSQL sequence that has been used or set, one per line:
     * {@code sequence<TAB>table<TAB>column<TAB>last value<TAB>is called}, with table and column empty when no column
     * owns the sequence. Sequences still at their start are left out, because a freshly created one is in the same
     * state.
     */
    static void writeSequencePositions(Connection connection, Path file) throws SQLException, IOException {
        List<String> lines = new ArrayList<>();
        try (Statement statement = connection.createStatement(); ResultSet sequences = statement.executeQuery(SEQUENCE_POSITIONS_SQL)) {
            while (sequences.next()) {
                boolean called = Boolean.parseBoolean(sequences.getString(5));
                if (!called && sequences.getLong(4) == sequences.getLong(6)) {
                    continue;
                }
                lines.add(String.join("\t", sequences.getString(1), Objects.toString(sequences.getString(2), ""),
                        Objects.toString(sequences.getString(3), ""), sequences.getString(4), Boolean.toString(called)));
            }
        }
        Files.write(file, lines, StandardCharsets.UTF_8);
    }

    /**
     * Runs the master changelog twice, like the first start of the tenant store: the {@code initial_switch} run, then
     * the normal run. The tenant store changelogs run the real password encryption {@code customChange} tasks, so they
     * get a {@link DatabasePasswordEncryptor} first.
     */
    static void buildTenantStore(Connection connection, String dbType) throws LiquibaseException {
        initPasswordEncryptionTasks();
        String[] initialSwitchRun = { TenantDatabaseUpgradeService.TENANT_STORE_DB_CONTEXT,
                TenantDatabaseUpgradeService.INITIAL_SWITCH_CONTEXT, dbType };
        String[] normalRun = { TenantDatabaseUpgradeService.TENANT_STORE_DB_CONTEXT, dbType };
        update(connection, TENANT_STORE_CHANGELOG_PARAMETERS, initialSwitchRun);
        update(connection, TENANT_STORE_CHANGELOG_PARAMETERS, normalRun);
    }

    /**
     * The encryption tasks get their {@link DatabasePasswordEncryptor} from the Spring context (they keep it in a
     * static field). This gives them one that uses the default master password, without starting the application.
     */
    static void initPasswordEncryptionTasks() {
        FineractProperties properties = new FineractProperties();
        FineractProperties.FineractTenantProperties tenant = new FineractProperties.FineractTenantProperties();
        tenant.setMasterPassword(MASTER_PASSWORD);
        tenant.setEncryption(DatabasePasswordEncryptor.DEFAULT_ENCRYPTION);
        properties.setTenant(tenant);
        // DatabasePasswordEncryptor reads this fallback even when the tenant master password is set
        FineractProperties.FineractDatabaseProperties database = new FineractProperties.FineractDatabaseProperties();
        database.setDefaultMasterPassword(MASTER_PASSWORD);
        properties.setDatabase(database);
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(DatabasePasswordEncryptor.class, () -> new DatabasePasswordEncryptor(properties));
            context.refresh();
            new TenantPasswordEncryptionTask().setApplicationContext(context);
            new TenantReadOnlyPasswordEncryptionTask().setApplicationContext(context);
        }
    }

    /**
     * Runs the master changelog twice, like the first start of a tenant: the {@code initial_switch} run, then the
     * normal run.
     */
    static void buildTenantDatabase(Connection connection, String dbType) throws LiquibaseException {
        String[] initialSwitchRun = { TenantDatabaseUpgradeService.TENANT_DB_CONTEXT, TenantDatabaseUpgradeService.CUSTOM_CHANGELOG_CONTEXT,
                TenantDatabaseUpgradeService.INITIAL_SWITCH_CONTEXT, dbType };
        String[] normalRun = { TenantDatabaseUpgradeService.TENANT_DB_CONTEXT, TenantDatabaseUpgradeService.CUSTOM_CHANGELOG_CONTEXT,
                dbType };
        update(connection, TENANT_CHANGELOG_PARAMETERS, initialSwitchRun);
        update(connection, TENANT_CHANGELOG_PARAMETERS, normalRun);
    }

    private static void update(Connection connection, Map<String, String> parameters, String... contexts) throws LiquibaseException {
        LiquibaseProperties properties = new LiquibaseProperties();
        properties.setChangeLog(MASTER_CHANGELOG);
        properties.setParameters(new LinkedHashMap<>(parameters));
        ExtendedSpringLiquibase liquibase = new ExtendedSpringLiquibaseBuilder(properties)
                .withDataSource(new SingleConnectionDataSource(connection, true)).withResourceLoader(new DefaultResourceLoader())
                .withContexts(contexts).build();
        liquibase.afterPropertiesSet();
    }

    /**
     * Runs {@code generateChangelog}. No {@code excludeObjects} is set: Liquibase leaves out its own tables anyway, and
     * with {@code excludeObjects} set Liquibase 4.33 selects the data columns in double quotes, which MySQL reads as
     * string literals.
     */
    static void generateChangelog(Connection connection, Path changelogFile, String diffTypes) throws Exception {
        Database database = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(connection));
        Scope.child(Map.of(),
                () -> new CommandScope(GenerateChangelogCommandStep.COMMAND_NAME)
                        .addArgumentValue(DbUrlConnectionArgumentsCommandStep.DATABASE_ARG, database)
                        .addArgumentValue(GenerateChangelogCommandStep.CHANGELOG_FILE_ARG, changelogFile.toString())
                        .addArgumentValue(GenerateChangelogCommandStep.AUTHOR_ARG, AUTHOR)
                        .addArgumentValue(GenerateChangelogCommandStep.OVERWRITE_OUTPUT_FILE_ARG, Boolean.TRUE)
                        .addArgumentValue(PreCompareCommandStep.DIFF_TYPES_ARG, diffTypes).execute());
    }

    /**
     * The source database must be built from nothing, so the generated files hold exactly what the changelogs create.
     */
    static void checkEmpty(Connection connection) throws SQLException {
        try (ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), "%",
                new String[] { "TABLE" })) {
            if (tables.next()) {
                throw new IllegalStateException("The source database must be empty, but it has table " + tables.getString("TABLE_NAME"));
            }
        }
    }
}
