package br.com.aromasabor.mercadinho.product.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import br.com.aromasabor.mercadinho.MercadinhoApplication;
import br.com.aromasabor.mercadinho.product.dto.ProductRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductResponseDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductUpdateRequestDTO;
import br.com.aromasabor.mercadinho.product.entity.CategoryEntity;
import br.com.aromasabor.mercadinho.product.entity.ProductEntity;
import br.com.aromasabor.mercadinho.product.repository.CategoryRepository;
import br.com.aromasabor.mercadinho.product.repository.ProductRepository;
import br.com.aromasabor.mercadinho.product.service.ProductService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.assertj.core.api.Assertions;
import org.springframework.dao.DataIntegrityViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDriverBasedDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(
        classes = MercadinhoApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Import(ProductCatalogControllerIntegrationTest.IsolatedDatabaseConfiguration.class)
class ProductCatalogControllerIntegrationTest {

    private static final String DATABASE_USER = "postgres";
    private static final String DATABASE_PASSWORD = "postgres";
    private static final EmbeddedPostgres POSTGRES = startPostgres();

    @Autowired
    private WebApplicationContext webApplicationContext;

    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private CategoryRepository categoryRepository;

    @Autowired
    private ProductService productService;

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        String jdbcUrl = jdbcUrl();
        registry.add("spring.datasource.url", () -> jdbcUrl);
        registry.add("spring.datasource.username", () -> DATABASE_USER);
        registry.add("spring.datasource.password", () -> DATABASE_PASSWORD);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");

        registry.add("spring.flyway.url", () -> jdbcUrl);
        registry.add("spring.flyway.user", () -> DATABASE_USER);
        registry.add("spring.flyway.password", () -> DATABASE_PASSWORD);
        registry.add("spring.flyway.driver-class-name", () -> "org.postgresql.Driver");
    }

    @BeforeEach
    void clearDatabase() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).build();
        jdbcTemplate.execute("TRUNCATE TABLE products, categories RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldAllowLocalCorsAndKeepNullOriginLimitedToBarcode() throws Exception {
        mockMvc.perform(options("/api/sales")
                        .header(HttpHeaders.ORIGIN, "http://localhost:5173")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:5173"));
        mockMvc.perform(options("/api/products/barcode/123")
                        .header(HttpHeaders.ORIGIN, "null")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "null"));
        mockMvc.perform(options("/api/products")
                        .header(HttpHeaders.ORIGIN, "null")
                        .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldExposeOpenApiOutsideProduction() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists())
                .andExpect(jsonPath("$.paths['/api/products']").exists());
        mockMvc.perform(get("/swagger-ui.html"))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    void shouldPreserveFactoryBarcodeAndExposeInternalCodeSeparately() {
        CategoryEntity category = createCategory("Bebidas");
        ProductResponseDTO response = productService.create(productRequest("00001234", "Produto com fábrica", category));

        Assertions.assertThat(response.getBarcode()).isEqualTo("00001234");
        Assertions.assertThat(response.getInternalCode()).isNull();
    }

    @Test
    void shouldGenerateInternalCodesForNullEmptyAndWhitespaceBarcodes() {
        CategoryEntity category = createCategory("Mercearia");
        List<String> barcodes = new ArrayList<>();
        List<String> internalCodes = new ArrayList<>();

        for (String barcode : new String[] {null, "", "   "}) {
            ProductResponseDTO response = productService.create(
                    productRequest(barcode, "Produto sem fábrica", category));
            barcodes.add(response.getBarcode());
            internalCodes.add(response.getInternalCode());
        }

        Assertions.assertThat(barcodes).containsOnlyNulls();
        Assertions.assertThat(internalCodes).allMatch(code -> code.matches("AS\\d{10}"))
                .doesNotHaveDuplicates();
    }

    @Test
    void shouldSkipReservedFactoryCodesAndWrapAtTheMaximum() {
        CategoryEntity category = createCategory("Mercearia");
        productService.create(productRequest("as0000000001", "Fábrica", category));
        jdbcTemplate.execute("SELECT setval('product_internal_code_seq', 9999999999, true)");

        ProductResponseDTO product = productService.create(productRequest(null, "Interno", category));

        Assertions.assertThat(product.getInternalCode()).isEqualTo("AS0000000002");
    }

    @Test
    void shouldSkipFactoryCodeInsertedByConcurrentTransaction() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        jdbcTemplate.execute("SELECT setval('product_internal_code_seq', 1, false)");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (java.sql.Connection connection = jdbcTemplate.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (java.sql.PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO products (barcode, name, price, stock, active)
                    VALUES ('as0000000001', 'Factory pending', 4.50, 0, true)
                    """)) {
                statement.executeUpdate();
            }
            Future<ProductResponseDTO> created = executor.submit(
                    () -> productService.create(productRequest(null, "Interno", category)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int waiting;
            do {
                waiting = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted", Integer.class);
                if (waiting == 0) {
                    Thread.sleep(20);
                }
            } while (waiting == 0 && System.nanoTime() < deadline);
            Assertions.assertThat(waiting).isPositive();
            connection.commit();
            Assertions.assertThat(created.get(20, TimeUnit.SECONDS).getInternalCode()).isEqualTo("AS0000000002");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldReturnControlledResponseAndRollbackProductUpdateOnDeadlock() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        ProductResponseDTO product = productService.create(
                productRequest("AS0000000001", "Original", category));
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (java.sql.Connection blocker = jdbcTemplate.getDataSource().getConnection()) {
            blocker.setAutoCommit(false);
            try (java.sql.Statement statement = blocker.createStatement()) {
                statement.execute("SET LOCAL deadlock_timeout = '10s'");
                statement.execute("SELECT pg_advisory_xact_lock(hashtextextended('AS0000000001', 741930))");
            }

            Future<Integer> request = executor.submit(() -> mockMvc.perform(put("/api/products/{id}", product.getId())
                            .contentType("application/json")
                            .content("""
                                    {"barcode":"AS0000000002","name":"Alterado","categoryId":%d,"price":4.50}
                                    """.formatted(category.getId())))
                    .andReturn().getResponse().getStatus());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            int waiting;
            do {
                waiting = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM pg_locks WHERE locktype = 'advisory' AND NOT granted", Integer.class);
                if (waiting == 0) {
                    Thread.sleep(20);
                }
            } while (waiting == 0 && System.nanoTime() < deadline);
            Assertions.assertThat(waiting).isPositive();

            Future<Integer> competingUpdate = executor.submit(() -> {
                try (java.sql.PreparedStatement statement =
                             blocker.prepareStatement("UPDATE products SET name = 'Outro' WHERE id = ?")) {
                    statement.setLong(1, product.getId());
                    return statement.executeUpdate();
                }
            });
            Assertions.assertThat(request.get(20, TimeUnit.SECONDS)).isEqualTo(503);
            Assertions.assertThat(competingUpdate.get(20, TimeUnit.SECONDS)).isEqualTo(1);
            blocker.rollback();
            Assertions.assertThat(jdbcTemplate.queryForObject(
                    "SELECT barcode FROM products WHERE id = ?", String.class, product.getId()))
                    .isEqualTo("AS0000000001");
            Assertions.assertThat(jdbcTemplate.queryForObject(
                    "SELECT name FROM products WHERE id = ?", String.class, product.getId())).isEqualTo("ORIGINAL");
            Assertions.assertThat(jdbcTemplate.queryForObject(
                    "SELECT identifier FROM product_identifiers WHERE product_id = ?", String.class, product.getId()))
                    .isEqualTo("AS0000000001");
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void shouldReturnConflictWithoutPartialProductWhenInternalCodesAreExhausted() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        productService.create(productRequest("as0000000001", "Fábrica 1", category));
        productService.create(productRequest("AS0000000002", "Fábrica 2", category));
        jdbcTemplate.execute("ALTER SEQUENCE product_internal_code_seq MAXVALUE 2 RESTART WITH 1");
        try {
            mockMvc.perform(post("/api/products")
                            .contentType("application/json")
                            .content("""
                                    {"name":"Sem código","categoryId":%d,"price":4.50,"stock":1}
                                    """.formatted(category.getId())))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.message").value("Não há códigos internos disponíveis."));
            Assertions.assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM products", Integer.class))
                    .isEqualTo(2);
        } finally {
            jdbcTemplate.execute("ALTER SEQUENCE product_internal_code_seq MAXVALUE 9999999999 RESTART WITH 1");
        }
    }

    @Test
    void shouldAcceptWhitespaceBarcodeThroughTheCreateApi() throws Exception {
        CategoryEntity category = createCategory("Mercearia");

        mockMvc.perform(post("/api/products")
                        .contentType("application/json")
                        .content("""
                                {
                                  "barcode": "   ",
                                  "name": "Produto sem código de fábrica",
                                  "categoryId": %d,
                                  "price": 4.50,
                                  "stock": 1
                                }
                                """.formatted(category.getId())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.barcode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.internalCode").value(org.hamcrest.Matchers.matchesPattern("AS\\d{10}")));
    }

    @Test
    void shouldRejectDuplicateFactoryBarcodeWithConflictResponse() throws Exception {
        CategoryEntity category = createCategory("Bebidas");
        productService.create(productRequest("78900001", "Primeiro produto", category));

        mockMvc.perform(post("/api/products")
                        .contentType("application/json")
                        .content("""
                                {
                                  "barcode": "78900001",
                                  "name": "Produto repetido",
                                  "categoryId": %d,
                                  "price": 4.50,
                                  "stock": 1
                                }
                                """.formatted(category.getId())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Produto já cadastrado."));
    }

    @Test
    void shouldReturnConflictForFactoryCodeCollidingWithInternalCodeIgnoringCase() throws Exception {
        CategoryEntity category = createCategory("Bebidas");
        ProductResponseDTO internal = productService.create(productRequest(null, "Interno", category));
        String lowerCode = internal.getInternalCode().toLowerCase(Locale.ROOT);

        mockMvc.perform(post("/api/products")
                        .contentType("application/json")
                        .content("""
                                {"barcode":"%s","name":"Fábrica","categoryId":%d,"price":4.50,"stock":1}
                                """.formatted(lowerCode, category.getId())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Produto já cadastrado."));
        Assertions.assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM products", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void shouldIgnoreClientSuppliedInternalCodeAndFindGeneratedCodeByScannerRoute() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        String response = mockMvc.perform(post("/api/products")
                        .contentType("application/json")
                        .content("""
                                {
                                  "barcode": null,
                                  "internalCode": "AS9999999999",
                                  "name": "Produto sem fábrica",
                                  "categoryId": %d,
                                  "price": 4.50,
                                  "stock": 1
                                }
                                """.formatted(category.getId())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.barcode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.internalCode").value(org.hamcrest.Matchers.matchesPattern("AS\\d{10}")))
                .andReturn()
                .getResponse()
                .getContentAsString();
        String internalCode = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(response)
                .get("internalCode")
                .asText();

        Assertions.assertThat(internalCode).isNotEqualTo("AS9999999999");
        mockMvc.perform(get("/api/products/barcode/{identifier}", internalCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.barcode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.internalCode").value(internalCode))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void shouldFindActiveFactoryBarcodePreservingLeadingZerosAndSeparateIdentifiers() throws Exception {
        CategoryEntity category = createCategory("Bebidas");
        productService.create(productRequest("00001234", "Produto de fábrica", category));

        mockMvc.perform(get("/api/products/barcode/{identifier}", "00001234"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.barcode").value("00001234"))
                .andExpect(jsonPath("$.internalCode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void shouldFindInternalCodeWithoutCaseSensitivity() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        ProductResponseDTO product = productService.create(
                productRequest(null, "Produto interno", category));
        String internalCode = product.getInternalCode();

        mockMvc.perform(get("/api/products/barcode/{identifier}", internalCode.toLowerCase(Locale.ROOT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.internalCode").value(internalCode))
                .andExpect(jsonPath("$.barcode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.active").value(true));

        String mixedCaseCode = internalCode.substring(0, 1).toLowerCase(Locale.ROOT)
                + internalCode.substring(1);
        mockMvc.perform(get("/api/products/barcode/{identifier}", mixedCaseCode))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.internalCode").value(internalCode))
                .andExpect(jsonPath("$.active").value(true));
    }

    @Test
    void shouldFindInactiveFactoryBarcodeAndExposeInactiveState() throws Exception {
        CategoryEntity category = createCategory("Bebidas");
        ProductResponseDTO product = productService.create(
                productRequest("00004567", "Produto inativo", category));
        productService.delete(product.getId());

        mockMvc.perform(get("/api/products/barcode/{identifier}", "00004567"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.barcode").value("00004567"))
                .andExpect(jsonPath("$.internalCode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.active").value(false));
    }

    @Test
    void shouldFindInactiveInternalCodeAndExposeInactiveState() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        ProductResponseDTO product = productService.create(
                productRequest(null, "Produto interno inativo", category));
        productService.delete(product.getId());

        mockMvc.perform(get(
                        "/api/products/barcode/{identifier}",
                        product.getInternalCode().toLowerCase(Locale.ROOT)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.barcode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.internalCode").value(product.getInternalCode()))
                .andExpect(jsonPath("$.active").value(false));
    }

    @Test
    void shouldReturnNotFoundForUnknownIdentifier() throws Exception {
        mockMvc.perform(get("/api/products/barcode/{identifier}", "AS9999999999"))
                .andExpect(status().isNotFound());
    }

    @Test
    void shouldKeepFactoryBarcodeLookupCaseSensitive() throws Exception {
        CategoryEntity category = createCategory("Bebidas");
        productService.create(productRequest("FactoryAb12", "Produto de fábrica", category));

        mockMvc.perform(get("/api/products/barcode/{identifier}", "FactoryAb12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.barcode").value("FactoryAb12"));

        mockMvc.perform(get("/api/products/barcode/{identifier}", "factoryab12"))
                .andExpect(status().isNotFound());
    }

    @Test
    void shouldGenerateDistinctInternalCodesForConcurrentCreations() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        int productCount = 8;
        CountDownLatch ready = new CountDownLatch(productCount);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(productCount);

        try {
            List<Future<String>> creations = new ArrayList<>();
            for (int index = 0; index < productCount; index++) {
                int productIndex = index;
                creations.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start concurrent product creation");
                    }
                    return productService.create(
                            productRequest(null, "Produto " + productIndex, category)).getInternalCode();
                }));
            }

            Assertions.assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<String> internalCodes = new ArrayList<>();
            for (Future<String> creation : creations) {
                internalCodes.add(creation.get(20, TimeUnit.SECONDS));
            }

            Assertions.assertThat(internalCodes).hasSize(productCount)
                    .allMatch(code -> code.matches("AS\\d{10}"))
                    .doesNotHaveDuplicates();
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void shouldPreserveIdentifiersAcrossEditsAndReactivation() throws Exception {
        CategoryEntity category = createCategory("Mercearia");
        ProductResponseDTO internalProduct = productService.create(
                productRequest(null, "Produto interno", category));
        ProductUpdateRequestDTO updateWithoutBarcode = new ProductUpdateRequestDTO(
                null, "Produto interno atualizado", category.getId(), new BigDecimal("5.50"), null);

        ProductResponseDTO updatedInternalProduct = productService.update(
                internalProduct.getId(), updateWithoutBarcode);
        Assertions.assertThat(updatedInternalProduct.getInternalCode())
                .isEqualTo(internalProduct.getInternalCode());
        productService.delete(internalProduct.getId());
        ProductResponseDTO reactivatedInternalProduct = productService.reactivate(internalProduct.getId());
        Assertions.assertThat(reactivatedInternalProduct.getInternalCode())
                .isEqualTo(internalProduct.getInternalCode());

        ProductResponseDTO factoryProduct = productService.create(
                productRequest("00004567", "Produto de fábrica", category));
        ProductResponseDTO updatedFactoryProduct = productService.update(
                factoryProduct.getId(),
                new ProductUpdateRequestDTO(
                        null, "Produto de fábrica atualizado", category.getId(), new BigDecimal("6.50"), null));
        Assertions.assertThat(updatedFactoryProduct.getBarcode()).isEqualTo("00004567");
        Assertions.assertThat(updatedFactoryProduct.getInternalCode()).isNull();

        mockMvc.perform(put("/api/products/{id}", factoryProduct.getId())
                        .contentType("application/json")
                        .content("""
                                {
                                  "barcode": "",
                                  "name": "Tentativa de remoção",
                                  "categoryId": %d,
                                  "price": 6.50
                                }
                                """.formatted(category.getId())))
                .andExpect(status().isBadRequest());
        Assertions.assertThat(productRepository.findById(factoryProduct.getId()).orElseThrow().getBarcode())
                .isEqualTo("00004567");
    }

    @Test
    void shouldRollbackProductAndIdentifierWhenPersistenceFails() {
        CategoryEntity category = createCategory("Mercearia");
        ProductRequestDTO request = productRequest(null, "P".repeat(300), category);

        Assertions.assertThatThrownBy(() -> productService.create(request))
                .isInstanceOf(DataIntegrityViolationException.class);
        Assertions.assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM products", Integer.class)).isZero();
        Assertions.assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM product_identifiers", Integer.class)).isZero();
    }

    private ProductRequestDTO productRequest(String barcode, String name, CategoryEntity category) {
        ProductRequestDTO request = new ProductRequestDTO();
        request.setBarcode(barcode);
        request.setName(name);
        request.setCategoryId(category.getId());
        request.setPrice(new BigDecimal("4.50"));
        request.setStock(1);
        return request;
    }

    @Test
    void shouldSearchPartialNameWithoutCaseSensitivity() throws Exception {
        createProduct("CAFÉ TORRADO", "10001", true, null);
        createProduct("Chá preto", "10002", true, null);

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "café")
                        .param("active", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].name").value("CAFÉ TORRADO"))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void shouldMatchBarcodeExactlyAndPreserveLeadingZeros() throws Exception {
        createProduct("Produto codificado", "00001234", true, null);
        createProduct("Outro código", "1234", true, null);

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "00001234")
                        .param("active", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].barcode").value("00001234"))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void shouldCombineActiveAndCategoryFilters() throws Exception {
        CategoryEntity selectedCategory = createCategory("Mercearia");
        CategoryEntity otherCategory = createCategory("Bebidas");
        createProduct("Leite desnatado", "20001", false, selectedCategory);
        createProduct("Leite integral", "20002", true, selectedCategory);
        createProduct("Leite vegetal", "20003", false, otherCategory);

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "leite")
                        .param("active", "false")
                        .param("categoryId", selectedCategory.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].barcode").value("20001"))
                .andExpect(jsonPath("$.content[0].active").value(false))
                .andExpect(jsonPath("$.content[0].category.id").value(selectedCategory.getId()))
                .andExpect(jsonPath("$.totalElements").value(1));
    }

    @Test
    void shouldSortByNameAndIdAndReturnPaginationMetadata() throws Exception {
        ProductEntity first = createProduct("Leite A", "30001", true, null);
        ProductEntity second = createProduct("Leite A", "30002", true, null);
        ProductEntity third = createProduct("Leite Z", "30003", true, null);

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "leite")
                        .param("active", "true")
                        .param("page", "0")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].id").value(first.getId()))
                .andExpect(jsonPath("$.content[1].id").value(second.getId()))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "leite")
                        .param("active", "true")
                        .param("page", "1")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(third.getId()))
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));
    }

    @Test
    void shouldUseDefaultPageAndSizeWhenOmitted() throws Exception {
        createProduct("Produto padrão", "40001", true, null);

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "produto")
                        .param("active", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1));
    }

    @Test
    void shouldReturnEmptyContentAndConsistentMetadataForPageOutsideRange() throws Exception {
        createProduct("Arroz", "50001", true, null);
        createProduct("Arroz integral", "50002", true, null);
        createProduct("Arroz parboilizado", "50003", true, null);

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "arroz")
                        .param("active", "true")
                        .param("page", "2")
                        .param("size", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0))
                .andExpect(jsonPath("$.page").value(2))
                .andExpect(jsonPath("$.size").value(2))
                .andExpect(jsonPath("$.totalElements").value(3))
                .andExpect(jsonPath("$.totalPages").value(2));
    }

    @Test
    void shouldRejectBlankSearchWithDomainErrorContract() throws Exception {
        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "   ")
                        .param("active", "true"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("O parâmetro search não pode estar vazio."));
    }

    @Test
    void shouldRejectMissingRequiredParameters() throws Exception {
        mockMvc.perform(get("/api/products/catalog")
                        .param("active", "true"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "produto"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shouldRejectInvalidCatalogParameters() throws Exception {
        assertInvalidQuery("categoryId", "0",
                "O parâmetro categoryId deve ser maior que zero.");
        assertInvalidQuery("page", "-1",
                "O parâmetro page deve ser maior ou igual a zero.");
        assertInvalidQuery("size", "0",
                "O parâmetro size deve estar entre 1 e 100.");
        assertInvalidQuery("size", "101",
                "O parâmetro size deve estar entre 1 e 100.");

        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "produto")
                        .param("active", "true")
                        .param("page", "nao-numero"))
                .andExpect(status().isBadRequest());
    }

    private void assertInvalidQuery(String parameter, String value, String message) throws Exception {
        mockMvc.perform(get("/api/products/catalog")
                        .param("search", "produto")
                        .param("active", "true")
                        .param(parameter, value))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(message));
    }

    private CategoryEntity createCategory(String name) {
        return categoryRepository.saveAndFlush(CategoryEntity.builder()
                .name(name)
                .createdAt(LocalDateTime.now())
                .build());
    }

    private ProductEntity createProduct(String name, String barcode, boolean active, CategoryEntity category) {
        LocalDateTime now = LocalDateTime.now();
        return productRepository.saveAndFlush(ProductEntity.builder()
                .barcode(barcode)
                .name(name)
                .category(category)
                .price(new BigDecimal("4.50"))
                .stock(7)
                .active(active)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private static EmbeddedPostgres startPostgres() {
        try {
            return EmbeddedPostgres.builder().start();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not start embedded PostgreSQL for catalog controller test", ex);
        }
    }

    private static String jdbcUrl() {
        return POSTGRES.getJdbcUrl(DATABASE_USER, DATABASE_USER);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class IsolatedDatabaseConfiguration {

        @Bean(destroyMethod = "close")
        EmbeddedPostgres embeddedPostgres() {
            return POSTGRES;
        }

        @Bean
        @Primary
        DataSource isolatedDataSource(EmbeddedPostgres postgres, Environment environment) {
            String expectedUrl = postgres.getJdbcUrl(DATABASE_USER, DATABASE_USER);
            requireEqual("spring.datasource.url", expectedUrl,
                    environment.getRequiredProperty("spring.datasource.url"));
            requireEqual("spring.datasource.username", DATABASE_USER,
                    environment.getRequiredProperty("spring.datasource.username"));
            requireEqual("spring.datasource.password", DATABASE_PASSWORD,
                    environment.getRequiredProperty("spring.datasource.password"));
            requireEqual("spring.datasource.driver-class-name", "org.postgresql.Driver",
                    environment.getRequiredProperty("spring.datasource.driver-class-name"));

            PGSimpleDataSource dataSource = new PGSimpleDataSource();
            dataSource.setURL(expectedUrl);
            dataSource.setUser(DATABASE_USER);
            dataSource.setPassword(DATABASE_PASSWORD);
            return dataSource;
        }

        @Bean
        FlywayMigrationStrategy isolatedFlywayMigrationStrategy(
                EmbeddedPostgres postgres, Environment environment) {
            return flyway -> {
                String expectedUrl = postgres.getJdbcUrl(DATABASE_USER, DATABASE_USER);
                requireEqual("spring.flyway.url", expectedUrl,
                        environment.getRequiredProperty("spring.flyway.url"));
                requireEqual("spring.flyway.user", DATABASE_USER,
                        environment.getRequiredProperty("spring.flyway.user"));
                requireEqual("spring.flyway.password", DATABASE_PASSWORD,
                        environment.getRequiredProperty("spring.flyway.password"));
                requireEqual("spring.flyway.driver-class-name", "org.postgresql.Driver",
                        environment.getRequiredProperty("spring.flyway.driver-class-name"));
                if (!(flyway.getConfiguration().getDataSource() instanceof AbstractDriverBasedDataSource dataSource)) {
                    throw new IllegalStateException("Flyway datasource cannot be verified without connecting");
                }
                requireEqual("Flyway datasource URL", expectedUrl, dataSource.getUrl());
                requireEqual("Flyway datasource user", DATABASE_USER, dataSource.getUsername());
                requireEqual("Flyway datasource password", DATABASE_PASSWORD, dataSource.getPassword());
                flyway.migrate();
            };
        }

        private static void requireEqual(String property, String expected, String actual) {
            if (!expected.equals(actual)) {
                throw new IllegalStateException(property + " does not point to the embedded test database");
            }
        }
    }
}
