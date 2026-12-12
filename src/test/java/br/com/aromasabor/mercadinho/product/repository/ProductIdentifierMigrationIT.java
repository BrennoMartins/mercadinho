package br.com.aromasabor.mercadinho.product.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;

class ProductIdentifierMigrationIT {

    private static final EmbeddedPostgres POSTGRES = startPostgres();
    private static final DataSource DATA_SOURCE = createDataSource();

    @AfterAll
    static void stopPostgres() throws IOException {
        POSTGRES.close();
    }

    @Test
    void shouldMigrateExistingSchemaWithoutChangingFactoryCodesAndStartSequenceSafely() {
        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("11"))
                .load()
                .migrate();

        JdbcTemplate jdbcTemplate = new JdbcTemplate(DATA_SOURCE);
        jdbcTemplate.update(
                "INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, ?)",
                "00001234",
                "Legacy active product",
                true);
        jdbcTemplate.update(
                "INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, ?)",
                "AS0000000001",
                "Legacy inactive product",
                false);
        jdbcTemplate.update(
                "INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS9999999999", "Legacy maximum");
        jdbcTemplate.update(
                "INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000000", "Legacy zero factory");

        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT barcode FROM products WHERE name = 'Legacy active product'",
                String.class)).isEqualTo("00001234");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT barcode FROM products WHERE name = 'Legacy inactive product'",
                String.class)).isEqualTo("AS0000000001");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT internal_code FROM products WHERE name = 'Legacy inactive product'",
                String.class)).isNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT active FROM products WHERE name = 'Legacy inactive product'",
                Boolean.class)).isFalse();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM product_identifiers",
                Integer.class)).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT barcode FROM products WHERE name = 'Legacy zero factory'", String.class))
                .isEqualTo("AS0000000000");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT nextval('product_internal_code_seq')",
                Long.class)).isEqualTo(1L);
    }

    @Test
    void shouldMigrateAndSynchronizeIdentifiersWithOneApplicationRole() {
        JdbcTemplate admin = new JdbcTemplate(DATA_SOURCE);
        admin.execute("CREATE ROLE single_application_role LOGIN PASSWORD 'test'");
        admin.execute(
                "CREATE SCHEMA single_application_schema AUTHORIZATION single_application_role");

        PGSimpleDataSource applicationDataSource = new PGSimpleDataSource();
        applicationDataSource.setURL(POSTGRES.getJdbcUrl("single_application_role", "postgres"));
        applicationDataSource.setUser("single_application_role");
        applicationDataSource.setPassword("test");
        applicationDataSource.setCurrentSchema("single_application_schema");

        Flyway.configure()
                .dataSource(applicationDataSource)
                .schemas("single_application_schema")
                .defaultSchema("single_application_schema")
                .locations("classpath:db/migration")
                .load()
                .migrate();

        JdbcTemplate application = new JdbcTemplate(applicationDataSource);
        assertThat(application.queryForObject("SELECT current_user", String.class))
                .isEqualTo("single_application_role");
        assertThat(application.queryForObject("""
                SELECT count(*)
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'single_application_schema'
                  AND p.proname IN ('sync_product_identifiers', 'sync_reserved_identifier_claims')
                  AND p.prosecdef
                  AND p.proowner = current_user::pg_catalog.regrole
                """, Integer.class)).isEqualTo(2);

        application.update("""
                INSERT INTO products (barcode, name, category_id, price, stock, active)
                VALUES (?, 'Factory product', 1, 4.50, 0, true)
                """, "00001234");
        long sequenceValue = application.queryForObject(
                "SELECT nextval('single_application_schema.product_internal_code_seq')", Long.class);
        String internalCode = String.format(Locale.ROOT, "AS%010d", sequenceValue);
        application.update("""
                INSERT INTO products (internal_code, name, category_id, price, stock, active)
                VALUES (?, 'Internal product', 1, 4.50, 0, true)
                """, internalCode);

        assertThat(application.queryForObject(
                "SELECT count(*) FROM product_identifiers", Integer.class)).isEqualTo(2);
        assertThat(application.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims", Integer.class)).isEqualTo(4);

        application.update("UPDATE products SET barcode = ? WHERE barcode = ?", "00005678", "00001234");
        assertThat(application.queryForObject(
                "SELECT count(*) FROM product_identifiers WHERE identifier = '00001234'", Integer.class)).isZero();
        assertThat(application.queryForObject(
                "SELECT count(*) FROM product_identifiers WHERE identifier = '00005678'", Integer.class)).isEqualTo(1);
    }

    @Test
    void shouldRejectLegacyCaseInsensitiveCollisionWithoutChangingProducts() {
        PGSimpleDataSource dataSource = createDataSource();
        dataSource.setCurrentSchema("legacy_collision");
        Flyway flyway12 = Flyway.configure().dataSource(dataSource).schemas("legacy_collision")
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion("12")).load();
        flyway12.migrate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "as0000000042", "Factory");
        jdbc.update("INSERT INTO products (internal_code, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000042", "Internal");

        Flyway flyway13 = Flyway.configure().dataSource(dataSource).schemas("legacy_collision")
                .locations("classpath:db/migration").load();
        assertThatThrownBy(flyway13::migrate)
                .hasStackTraceContaining("Conflicting reserved product identifiers")
                .hasStackTraceContaining("as0000000042")
                .hasStackTraceContaining("AS0000000042");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM products", Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT barcode FROM products WHERE name = 'Factory'", String.class))
                .isEqualTo("as0000000042");
        assertThat(jdbc.queryForObject("SELECT internal_code FROM products WHERE name = 'Internal'", String.class))
                .isEqualTo("AS0000000042");
    }

    @Test
    void shouldMigrateExistingInternalCodesAndPreserveFactoryCaseVariants() {
        PGSimpleDataSource dataSource = createDataSource();
        dataSource.setCurrentSchema("legacy_valid");
        Flyway.configure().dataSource(dataSource).schemas("legacy_valid")
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion("12")).load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "as0000000042", "Factory lower");
        jdbc.update("INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000042", "Factory upper");
        jdbc.update("INSERT INTO products (internal_code, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000050", "Internal");
        Flyway.configure().dataSource(dataSource).schemas("legacy_valid")
                .locations("classpath:db/migration").load().migrate();

        assertThat(jdbc.queryForObject("SELECT nextval('product_internal_code_seq')", Long.class)).isEqualTo(51L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM products", Integer.class)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_reserved_identifier_claims", Integer.class))
                .isEqualTo(6);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO products (internal_code, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000042", "Conflict")).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void shouldMigrateAnExistingZeroInternalCode() {
        PGSimpleDataSource dataSource = createDataSource();
        dataSource.setCurrentSchema("legacy_zero");
        Flyway.configure().dataSource(dataSource).schemas("legacy_zero")
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion("12")).load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO products (internal_code, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000000", "Internal zero");
        Flyway.configure().dataSource(dataSource).schemas("legacy_zero")
                .locations("classpath:db/migration").load().migrate();

        assertThat(jdbc.queryForObject("SELECT nextval('product_internal_code_seq')", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT internal_code FROM products", String.class))
                .isEqualTo("AS0000000000");
        jdbc.update("UPDATE products SET name = 'Preserved', internal_code = 'AS0000000000'");
        assertThat(jdbc.queryForObject("SELECT internal_code FROM products", String.class))
                .isEqualTo("AS0000000000");
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO products (internal_code, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000000", "New zero"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void shouldRejectInconsistentLegacyRegistryWithoutChangingProduct() {
        PGSimpleDataSource dataSource = createDataSource();
        dataSource.setCurrentSchema("legacy_inconsistent");
        Flyway.configure().dataSource(dataSource).schemas("legacy_inconsistent")
                .locations("classpath:db/migration").target(MigrationVersion.fromVersion("12")).load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO products (barcode, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "00001234", "Legacy");
        jdbc.update("DELETE FROM product_identifiers WHERE identifier = '00001234'");

        assertThatThrownBy(() -> Flyway.configure().dataSource(dataSource).schemas("legacy_inconsistent")
                .locations("classpath:db/migration").load().migrate())
                .hasStackTraceContaining("Inconsistent identifiers for product");
        assertThat(jdbc.queryForObject("SELECT barcode FROM products", String.class)).isEqualTo("00001234");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM product_identifiers", Integer.class)).isZero();
    }

    @Test
    void shouldRequireChecksumReconciliationForOriginalV12(@TempDir Path migrations) throws Exception {
        Path source = Path.of(getClass().getResource("/db/migration").toURI());
        try (var files = Files.list(source)) {
            for (Path file : files.filter(path -> !path.getFileName().toString().startsWith("V13__")).toList()) {
                Files.copy(file, migrations.resolve(file.getFileName()));
            }
        }
        Path v12 = migrations.resolve("V12__add_product_internal_code.sql");
        String correctedV12 = Files.readString(v12);
        Files.writeString(v12, correctedV12 + """

                DO $$
                DECLARE
                    highest_legacy_code BIGINT;
                BEGIN
                    SELECT MAX(SUBSTRING(barcode FROM 3)::BIGINT)
                    INTO highest_legacy_code
                    FROM products
                    WHERE barcode ~ '^AS[0-9]{10}$';

                    IF highest_legacy_code = 9999999999 THEN
                        RAISE EXCEPTION 'No product internal codes remain in the AS########## range';
                    END IF;

                    IF highest_legacy_code IS NOT NULL THEN
                        PERFORM setval(
                            'product_internal_code_seq',
                            highest_legacy_code + 1,
                            FALSE
                        );
                    END IF;
                END;
                $$;
                """);
        PGSimpleDataSource dataSource = createDataSource();
        dataSource.setCurrentSchema("legacy_checksum");
        String location = "filesystem:" + migrations.toAbsolutePath();
        Flyway oldFlyway = Flyway.configure().dataSource(dataSource).schemas("legacy_checksum")
                .locations(location).target(MigrationVersion.fromVersion("12")).load();
        oldFlyway.migrate();
        oldFlyway.validate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO products (internal_code, name, price, stock, active) VALUES (?, ?, 4.50, 0, true)",
                "AS0000000007", "Existing internal");

        Files.writeString(v12, correctedV12);
        Files.copy(source.resolve("V13__protect_reserved_product_identifiers.sql"),
                migrations.resolve("V13__protect_reserved_product_identifiers.sql"),
                StandardCopyOption.REPLACE_EXISTING);
        Flyway upgradedFlyway = Flyway.configure().dataSource(dataSource).schemas("legacy_checksum")
                .locations(location).load();
        assertThatThrownBy(upgradedFlyway::validate).hasStackTraceContaining("checksum mismatch");
        upgradedFlyway.repair();
        upgradedFlyway.migrate();

        assertThat(jdbc.queryForObject("SELECT internal_code FROM products", String.class))
                .isEqualTo("AS0000000007");
        assertThat(jdbc.queryForObject("SELECT nextval('product_internal_code_seq')", Long.class)).isEqualTo(8L);
    }

    private static PGSimpleDataSource createDataSource() {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setURL(POSTGRES.getJdbcUrl("postgres", "postgres"));
        dataSource.setUser("postgres");
        dataSource.setPassword("postgres");
        return dataSource;
    }

    private static EmbeddedPostgres startPostgres() {
        try {
            return EmbeddedPostgres.builder().start();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not start embedded PostgreSQL for product identifier migration test", ex);
        }
    }
}
