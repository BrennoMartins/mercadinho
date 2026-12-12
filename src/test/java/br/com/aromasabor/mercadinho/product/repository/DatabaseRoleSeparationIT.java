package br.com.aromasabor.mercadinho.product.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.com.aromasabor.mercadinho.category.dto.CategoryRequestDTO;
import br.com.aromasabor.mercadinho.category.service.CategoryService;
import br.com.aromasabor.mercadinho.dashboard.service.DashboardInsightsService;
import br.com.aromasabor.mercadinho.dashboard.service.DashboardService;
import br.com.aromasabor.mercadinho.product.dto.ProductRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductUpdateRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.StockAdjustmentRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.StockDiscardReason;
import br.com.aromasabor.mercadinho.product.dto.StockDiscardRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.StockReplenishmentRequestDTO;
import br.com.aromasabor.mercadinho.product.service.ProductService;
import br.com.aromasabor.mercadinho.report.service.SalesReportService;
import br.com.aromasabor.mercadinho.sale.dto.SaleItemRequestDTO;
import br.com.aromasabor.mercadinho.sale.dto.SaleRequestDTO;
import br.com.aromasabor.mercadinho.sale.service.SaleService;
import br.com.aromasabor.mercadinho.sale.service.StockMovementService;
import br.com.aromasabor.mercadinho.turn.dto.CloseTurnRequest;
import br.com.aromasabor.mercadinho.turn.dto.OpenTurnRequest;
import br.com.aromasabor.mercadinho.turn.service.TurnService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DatabaseRoleSeparationIT {

    private static final String SCHEMA = "role_test";
    private static final String MIGRATION_ROLE = "migration_test";
    private static final String RUNTIME_ROLE = "runtime_test";
    private static final EmbeddedPostgres POSTGRES = startDatabase();

    @Autowired private JdbcTemplate jdbc;
    @Autowired private Flyway flyway;
    @Autowired private CategoryService categories;
    @Autowired private ProductService products;
    @Autowired private TurnService turns;
    @Autowired private SaleService sales;
    @Autowired private StockMovementService movements;
    @Autowired private DashboardService dashboard;
    @Autowired private DashboardInsightsService insights;
    @Autowired private SalesReportService reports;

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl(RUNTIME_ROLE, "postgres"));
        registry.add("spring.datasource.username", () -> RUNTIME_ROLE);
        registry.add("spring.datasource.password", () -> "test");
        registry.add("spring.datasource.hikari.schema", () -> SCHEMA);
        registry.add("spring.flyway.url", () -> POSTGRES.getJdbcUrl(MIGRATION_ROLE, "postgres"));
        registry.add("spring.flyway.user", () -> MIGRATION_ROLE);
        registry.add("spring.flyway.password", () -> "test");
        registry.add("spring.flyway.schemas", () -> SCHEMA);
        registry.add("spring.flyway.default-schema", () -> SCHEMA);
    }

    @AfterAll
    static void closeDatabase() throws IOException {
        POSTGRES.close();
    }

    @Test
    void migrationAndApplicationUseDistinctRoles() throws Exception {
        assertThat(jdbc.queryForObject("SELECT current_user", String.class)).isEqualTo(RUNTIME_ROLE);
        try (var connection = flyway.getConfiguration().getDataSource().getConnection();
             var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT current_user")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualTo(MIGRATION_ROLE);
        }
        assertThat(jdbc.queryForObject("""
                SELECT pg_get_userbyid(relowner) FROM pg_class
                WHERE oid = 'role_test.products'::regclass
                """, String.class)).isEqualTo(MIGRATION_ROLE);
        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("14");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'role_test'
                  AND p.proname IN ('sync_product_identifiers', 'sync_reserved_identifier_claims')
                  AND p.prosecdef AND p.proconfig @> ARRAY['search_path=pg_catalog, pg_temp']
                """, Integer.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims WHERE identifier_key = 'as0000000999'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void productIdentifiersAreMaintainedWithoutAuxiliaryWrites() {
        var category = categories.create(new CategoryRequestDTO("Role identifier category"));
        var factory = products.create(new ProductRequestDTO(
                "as0000000042", "Factory product", category.getId(), money("5.00"), money("2.00"), 10));
        var internal = products.create(new ProductRequestDTO(
                null, "Internal product", category.getId(), money("5.00"), money("2.00"), 10));

        assertThat(products.findByBarcode(internal.getInternalCode().toLowerCase()).getId())
                .isEqualTo(internal.getId());
        var updated = products.update(factory.getId(), new ProductUpdateRequestDTO(
                "as0000000043", "Updated factory", category.getId(), money("6.00"), money("2.00")));
        assertThat(updated.getBarcode()).isEqualTo("as0000000043");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM product_identifiers WHERE identifier = 'as0000000042'", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM product_identifiers WHERE identifier = 'as0000000043'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims WHERE identifier_key = 'as0000000042'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims WHERE identifier_key = 'as0000000043'",
                Integer.class)).isEqualTo(1);
        assertThatThrownBy(() -> jdbc.update("UPDATE products SET internal_code = 'AS0000000043' WHERE id = ?",
                internal.getId())).isInstanceOf(DataAccessException.class);
        assertThat(products.findByBarcode(internal.getInternalCode()).getId()).isEqualTo(internal.getId());
        products.delete(internal.getId());
        assertThat(products.findByBarcode(internal.getInternalCode()).getActive()).isFalse();
        assertThat(products.reactivate(internal.getId()).getInternalCode()).isEqualTo(internal.getInternalCode());
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims WHERE product_id = ?",
                Integer.class, internal.getId())).isEqualTo(4);
    }

    @Test
    void normalOperationalFlowsWorkAsRuntimeRole() {
        var unused = categories.create(new CategoryRequestDTO("Role removable category"));
        categories.update(unused.getId(), new CategoryRequestDTO("Role renamed category"));
        categories.delete(unused.getId());

        var category = categories.create(new CategoryRequestDTO("Role operations category"));
        var product = products.create(new ProductRequestDTO(
                null, "Operational product", category.getId(), money("5.00"), money("2.00"), 10));
        products.replenishStock(product.getId(), new StockReplenishmentRequestDTO(3, money("2.00"), "Entry"));
        products.adjustStock(product.getId(), new StockAdjustmentRequestDTO(12, "Count"));
        products.discardStock(product.getId(), new StockDiscardRequestDTO(1, StockDiscardReason.DAMAGED, "Damaged"));
        var turn = turns.open(new OpenTurnRequest("Operator", null));
        var sale = sales.create(new SaleRequestDTO(List.of(new SaleItemRequestDTO(product.getId(), 1))));

        assertThat(sales.findById(sale.getId())).isNotNull();
        assertThat(sales.findAll()).isNotEmpty();
        assertThat(movements.findHistory(product.getId(), null, null, null, 0, 20).getContent()).hasSize(4);
        assertThat(dashboard.getSummary()).isNotNull();
        assertThat(insights.getTopProducts()).isNotEmpty();
        assertThat(insights.getLowStockProducts()).isNotNull();
        assertThat(reports.getReport(LocalDate.now().toString(), LocalDate.now().toString())).isNotNull();
        assertThat(turns.getSummary(turn.getId())).isNotNull();
        assertThat(turns.close(turn.getId(), new CloseTurnRequest(null))).isNotNull();
    }

    @Test
    void runtimeCannotWriteAuxiliaryTablesOrPerformAdministrativeOperations() {
        List<String> forbidden = List.of(
                "INSERT INTO product_identifiers VALUES ('x', 1, 'BARCODE')",
                "UPDATE product_identifiers SET identifier = 'x'",
                "DELETE FROM product_identifiers",
                "INSERT INTO product_reserved_identifier_claims VALUES ('AS0000000001', 1, 'INTERNAL')",
                "UPDATE product_reserved_identifier_claims SET identifier_key = 'x'",
                "DELETE FROM product_reserved_identifier_claims",
                "TRUNCATE product_identifiers",
                "TRUNCATE product_reserved_identifier_claims",
                "TRUNCATE products",
                "DELETE FROM flyway_schema_history",
                "CREATE TABLE runtime_forbidden (id integer)",
                "CREATE TEMP TABLE runtime_forbidden (id integer)",
                "CREATE SCHEMA runtime_forbidden",
                "CREATE ROLE runtime_forbidden",
                """
                CREATE TRIGGER runtime_forbidden AFTER INSERT ON products
                FOR EACH ROW EXECUTE FUNCTION sync_product_identifiers()
                """,
                "ALTER TABLE products DISABLE TRIGGER products_sync_identifiers",
                "SET ROLE migration_test",
                "SELECT setval('product_internal_code_seq', 1)");
        for (String sql : forbidden) {
            assertThatThrownBy(() -> jdbc.execute(sql)).as(sql).isInstanceOf(DataAccessException.class);
        }
        assertThat(jdbc.queryForObject("""
                SELECT has_function_privilege(current_user,
                    'role_test.sync_product_identifiers()', 'EXECUTE')
                """, Boolean.class)).isFalse();
        assertThat(jdbc.queryForObject("""
                SELECT has_function_privilege(current_user,
                    'role_test.sync_reserved_identifier_claims()', 'EXECUTE')
                """, Boolean.class)).isFalse();
    }

    @Test
    void provisioningRejectsPrivilegesInheritedFromPublic() {
        JdbcTemplate admin = new JdbcTemplate(dataSource(POSTGRES, "postgres"));
        admin.execute("GRANT INSERT ON role_test.product_identifiers TO PUBLIC");
        try {
            assertThatThrownBy(() -> applyGrants(POSTGRES, RUNTIME_ROLE))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("write access to auxiliary table");
        } finally {
            admin.execute("REVOKE INSERT ON role_test.product_identifiers FROM PUBLIC");
        }
    }

    @Test
    void provisioningRejectsDatabaseTemporaryPrivilege() {
        JdbcTemplate admin = new JdbcTemplate(dataSource(POSTGRES, "postgres"));
        admin.execute("GRANT TEMPORARY ON DATABASE postgres TO PUBLIC");
        try {
            assertThatThrownBy(() -> applyGrants(POSTGRES, RUNTIME_ROLE))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("administrative or DDL privileges");
        } finally {
            admin.execute("REVOKE TEMPORARY ON DATABASE postgres FROM PUBLIC");
        }
    }

    @Test
    void provisioningRejectsTruncateInAnotherSchema() {
        JdbcTemplate admin = new JdbcTemplate(dataSource(POSTGRES, "postgres"));
        admin.execute("GRANT TRUNCATE ON hostile.fake_products TO runtime_test");
        try {
            assertThatThrownBy(() -> applyGrants(POSTGRES, RUNTIME_ROLE))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("excessive privileges on hostile.fake_products");
        } finally {
            admin.execute("REVOKE TRUNCATE ON hostile.fake_products FROM runtime_test");
        }
    }

    @Test
    void provisioningRejectsPrivilegedFunctionOwner() {
        JdbcTemplate admin = new JdbcTemplate(dataSource(POSTGRES, "postgres"));
        admin.execute("ALTER FUNCTION role_test.sync_product_identifiers() OWNER TO postgres");
        try {
            assertThatThrownBy(() -> applyGrants(POSTGRES, RUNTIME_ROLE))
                    .isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("non-administrative owner");
        } finally {
            admin.execute("ALTER FUNCTION role_test.sync_product_identifiers() OWNER TO migration_test");
        }
    }

    @Test
    void privilegedFunctionsRejectPreviouslyAttachedHostileTriggers() {
        PGSimpleDataSource hostile = dataSource(POSTGRES, "hostile_test");
        hostile.setCurrentSchema("hostile");
        JdbcTemplate hostileJdbc = new JdbcTemplate(hostile);
        assertThatThrownBy(() -> hostileJdbc.execute("""
                INSERT INTO fake_products VALUES (1, 'forged', NULL)
                """)).isInstanceOf(DataAccessException.class)
                .hasStackTraceContaining("Unexpected trigger context");
        assertThatThrownBy(() -> hostileJdbc.execute("""
                INSERT INTO fake_identifiers VALUES ('AS0000000042', 1, 'INTERNAL')
                """)).isInstanceOf(DataAccessException.class)
                .hasStackTraceContaining("Unexpected trigger context");
    }

    private static BigDecimal money(String amount) {
        return new BigDecimal(amount);
    }

    private static EmbeddedPostgres startDatabase() {
        try {
            EmbeddedPostgres postgres = EmbeddedPostgres.builder().start();
            JdbcTemplate admin = new JdbcTemplate(dataSource(postgres, "postgres"));
            admin.execute("CREATE ROLE migration_test LOGIN PASSWORD 'test'");
            admin.execute("CREATE ROLE runtime_test LOGIN PASSWORD 'test'");
            admin.execute("CREATE ROLE hostile_test LOGIN PASSWORD 'test'");
            admin.execute("REVOKE TEMPORARY ON DATABASE postgres FROM PUBLIC");
            admin.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC");
            admin.execute("CREATE SCHEMA role_test AUTHORIZATION migration_test");
            admin.execute("CREATE SCHEMA hostile AUTHORIZATION hostile_test");
            admin.execute("GRANT USAGE ON SCHEMA role_test TO hostile_test");
            PGSimpleDataSource migration = dataSource(postgres, MIGRATION_ROLE);
            migration.setCurrentSchema(SCHEMA);
            Flyway.configure().dataSource(migration).schemas(SCHEMA)
                    .locations("classpath:db/migration").target(MigrationVersion.fromVersion("13")).load().migrate();
            JdbcTemplate migrationJdbc = new JdbcTemplate(migration);
            migrationJdbc.execute("""
                    INSERT INTO products (barcode, name, price, stock)
                    VALUES ('as0000000999', 'Legacy', 1.00, 0)
                    """);
            migrationJdbc.execute("GRANT EXECUTE ON FUNCTION sync_product_identifiers() TO runtime_test");
            migrationJdbc.execute("GRANT EXECUTE ON FUNCTION sync_reserved_identifier_claims() TO runtime_test");
            PGSimpleDataSource hostile = dataSource(postgres, "hostile_test");
            hostile.setCurrentSchema("hostile");
            JdbcTemplate hostileJdbc = new JdbcTemplate(hostile);
            hostileJdbc.execute("CREATE TABLE fake_products (id bigint, barcode text, internal_code text)");
            hostileJdbc.execute("""
                    CREATE TRIGGER forged_product AFTER INSERT ON fake_products
                    FOR EACH ROW EXECUTE FUNCTION role_test.sync_product_identifiers()
                    """);
            hostileJdbc.execute("""
                    CREATE TABLE fake_identifiers (identifier text, product_id bigint, identifier_type text)
                    """);
            hostileJdbc.execute("""
                    CREATE TRIGGER forged_identifier AFTER INSERT ON fake_identifiers
                    FOR EACH ROW EXECUTE FUNCTION role_test.sync_reserved_identifier_claims()
                    """);
            Flyway.configure().dataSource(migration).schemas(SCHEMA)
                    .locations("classpath:db/migration").load().migrate();
            if (Boolean.TRUE.equals(admin.queryForObject("""
                    SELECT has_function_privilege('runtime_test', 'role_test.sync_product_identifiers()', 'EXECUTE')
                    OR has_function_privilege('runtime_test', 'role_test.sync_reserved_identifier_claims()', 'EXECUTE')
                    """, Boolean.class))) {
                throw new IllegalStateException("Migration did not revoke trigger function privileges");
            }
            applyGrants(postgres, RUNTIME_ROLE);
            return postgres;
        } catch (IOException ex) {
            throw new IllegalStateException("Could not start isolated PostgreSQL", ex);
        }
    }

    private static void applyGrants(EmbeddedPostgres postgres, String runtimeRole) throws IOException {
        PGSimpleDataSource migration = dataSource(postgres, MIGRATION_ROLE);
        migration.setCurrentSchema(SCHEMA);
        String grants = new ClassPathResource("db/roles/grant_runtime.sql").getContentAsString(StandardCharsets.UTF_8);
        new JdbcTemplate(migration).execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
            try (var setting = connection.prepareStatement("SELECT set_config('aromasabor.runtime_role', ?, false)");
                 var statement = connection.createStatement()) {
                setting.setString(1, runtimeRole);
                setting.execute();
                statement.execute(grants);
            }
            return null;
        });
    }

    private static PGSimpleDataSource dataSource(EmbeddedPostgres postgres, String user) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setURL(postgres.getJdbcUrl(user, "postgres"));
        dataSource.setUser(user);
        dataSource.setPassword("test");
        return dataSource;
    }
}
