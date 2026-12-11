package br.com.aromasabor.mercadinho.product.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import br.com.aromasabor.mercadinho.product.dto.ProductCatalogResponseDTO;
import br.com.aromasabor.mercadinho.product.entity.CategoryEntity;
import br.com.aromasabor.mercadinho.product.entity.ProductEntity;
import br.com.aromasabor.mercadinho.product.service.ProductService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.dao.DataIntegrityViolationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class ProductCatalogRepositoryTest {

    private static final EmbeddedPostgres POSTGRES = startPostgres();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ProductService productService;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private CategoryRepository categoryRepository;

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void stopPostgres() throws IOException {
        POSTGRES.close();
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE products, categories RESTART IDENTITY CASCADE");
    }

    @Test
    void shouldFindPartialProductNameWithoutMatchingCase() {
        createProduct("CAFÉ TORRADO", "10001", true, null);

        ProductCatalogResponseDTO response = productService.searchCatalog("café", null, true, 0, 20);

        assertThat(response.getContent()).extracting("name").containsExactly("CAFÉ TORRADO");
        assertThat(response.getTotalElements()).isEqualTo(1);
    }

    @Test
    void shouldMatchBarcodeExactlyAndPreserveLeadingZeros() {
        createProduct("Produto codificado", "00001234", true, null);
        createProduct("Outro código", "1234", true, null);

        ProductCatalogResponseDTO response = productService.searchCatalog("00001234", null, true, 0, 20);

        assertThat(response.getContent()).extracting("barcode").containsExactly("00001234");
        assertThat(productService.searchCatalog("1234", null, true, 0, 20).getContent())
                .extracting("barcode")
                .containsExactly("1234");
    }

    @Test
    void shouldMatchInternalCodeIgnoringCaseInProductCatalog() {
        createProduct("Produto interno", null, "AS0000000001", true, null);

        for (String search : List.of("AS0000000001", "as0000000001", "As0000000001")) {
            ProductCatalogResponseDTO response = productService.searchCatalog(search, null, true, 0, 20);
            assertThat(response.getContent()).hasSize(1);
            assertThat(response.getContent().getFirst().getBarcode()).isNull();
            assertThat(response.getContent().getFirst().getInternalCode()).isEqualTo("AS0000000001");
        }
    }

    @Test
    void shouldPreserveCaseSensitiveFactoryCodesIncludingReservedFormat() {
        createProduct("Primeiro", "as0000000042", true, null);
        createProduct("Segundo", "AS0000000042", true, null);
        createProduct("Terceiro", "FactoryAb12", true, null);

        assertThat(productService.searchCatalog("as0000000042", null, true, 0, 20).getContent())
                .extracting("barcode").containsExactly("as0000000042");
        assertThat(productService.searchCatalog("AS0000000042", null, true, 0, 20).getContent())
                .extracting("barcode").containsExactly("AS0000000042");
        assertThat(productService.searchCatalog("factoryab12", null, true, 0, 20).getContent()).isEmpty();
    }

    @Test
    void shouldPreserveIdentifiersForInactiveProductsAndAllowNullIdentifiers() {
        ProductEntity inactive = createProduct(
                "Produto inativo", "00001234", "AS0000000001", false, null);
        ProductEntity withoutIdentifiers = createProduct(
                "Produto sem identificadores", null, null, true, null);
        ProductEntity anotherWithoutIdentifiers = createProduct(
                "Outro produto sem identificadores", null, null, true, null);

        ProductEntity reloadedInactive = productRepository.findById(inactive.getId()).orElseThrow();
        ProductEntity reloadedWithoutIdentifiers =
                productRepository.findById(withoutIdentifiers.getId()).orElseThrow();
        ProductEntity reloadedAnotherWithoutIdentifiers =
                productRepository.findById(anotherWithoutIdentifiers.getId()).orElseThrow();

        assertThat(reloadedInactive.getBarcode()).isEqualTo("00001234");
        assertThat(reloadedInactive.getInternalCode()).isEqualTo("AS0000000001");
        assertThat(reloadedInactive.getActive()).isFalse();
        assertThat(reloadedWithoutIdentifiers.getBarcode()).isNull();
        assertThat(reloadedWithoutIdentifiers.getInternalCode()).isNull();
        assertThat(reloadedAnotherWithoutIdentifiers.getBarcode()).isNull();
        assertThat(reloadedAnotherWithoutIdentifiers.getInternalCode()).isNull();
    }

    @Test
    void shouldRejectDuplicateIdentifiersInEitherColumn() {
        createProduct("Código de fábrica", "FACTORY-1", null, true, null);
        createProduct("Código interno", "FACTORY-2", "AS0000000001", true, null);

        assertThatThrownBy(() -> createProduct("Código repetido", "FACTORY-1", null, true, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> createProduct(
                "Código interno repetido", "FACTORY-3", "AS0000000001", true, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> createProduct(
                "Código interno fora do formato", "FACTORY-4", "AS42", true, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void shouldRejectCollisionsBetweenFactoryAndInternalCodesInBothDirections() {
        createProduct("Código de fábrica", "as0000000001", null, true, null);
        createProduct("Código interno", "FACTORY-1", "AS0000000002", true, null);

        assertThatThrownBy(() -> createProduct(
                "Interno colide com fábrica", "FACTORY-2", "AS0000000001", true, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> createProduct(
                "Fábrica colide com interno", "As0000000002", null, true, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void shouldEnforceGlobalIdentifierUniquenessWhenIdentifiersAreUpdated() {
        ProductEntity product = createProduct("Produto atualizado", "FACTORY-1", true, null);
        createProduct("Produto com interno", "FACTORY-2", "AS0000000001", true, null);

        product.setBarcode("AS0000000001");

        assertThatThrownBy(() -> productRepository.saveAndFlush(product))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT identifier FROM product_identifiers WHERE product_id = ?",
                String.class,
                product.getId())).isEqualTo("FACTORY-1");
    }

    @Test
    void shouldReleaseReservedClaimsWhenIdentifiersChangeOrProductsAreDeleted() {
        ProductEntity product = createProduct("Factory", "as0000000042", true, null);
        product.setBarcode("Factory42");
        productRepository.saveAndFlush(product);

        ProductEntity internal = createProduct("Internal", null, "AS0000000042", true, null);
        productRepository.delete(internal);
        productRepository.flush();
        createProduct("Another factory", "As0000000042", true, null);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims WHERE identifier_key LIKE '%0000000042'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    void shouldSynchronizeInternalCodeChangesAndRejectNewZeroCodes() {
        ProductEntity product = createProduct("Internal", null, "AS0000000042", true, null);
        jdbcTemplate.update("UPDATE products SET internal_code = ? WHERE id = ?", "AS0000000043", product.getId());

        assertThat(jdbcTemplate.queryForList(
                "SELECT identifier_key FROM product_reserved_identifier_claims WHERE product_id = ? ORDER BY identifier_key",
                String.class, product.getId()))
                .containsExactlyInAnyOrder("AS0000000043", "As0000000043", "aS0000000043", "as0000000043");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT identifier FROM product_identifiers WHERE product_id = ?", String.class, product.getId()))
                .isEqualTo("AS0000000043");
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE products SET internal_code = 'AS0000000000' WHERE id = ?", product.getId()))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasStackTraceContaining("Internal product code AS0000000000 is invalid");
        assertThatThrownBy(() -> createProduct("Zero internal", null, "AS0000000000", true, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(createProduct("Zero factory", "AS0000000000", true, null).getBarcode())
                .isEqualTo("AS0000000000");
    }

    @Test
    void shouldRejectDirectAuxiliaryWritesThatWouldBreakProductConsistency() {
        ProductEntity product = createProduct("Internal", null, "AS0000000042", true, null);
        long id = product.getId();

        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM product_identifiers WHERE product_id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE product_identifiers SET identifier = 'AS0000000043' WHERE product_id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO product_identifiers (identifier, product_id, identifier_type) VALUES ('FACTORY', ?, 'BARCODE')",
                id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM product_reserved_identifier_claims WHERE identifier_key = 'as0000000042'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE product_reserved_identifier_claims SET identifier_key = 'as0000000043' WHERE identifier_key = 'as0000000042'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO product_reserved_identifier_claims VALUES ('AS0000000043', ?, 'INTERNAL')", id))
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM product_identifiers WHERE product_id = ?", Integer.class, id)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM product_reserved_identifier_claims WHERE product_id = ?", Integer.class, id))
                .isEqualTo(4);
    }

    @Test
    void shouldRejectConcurrentUpdatesToTheSameIdentifierWithoutPartialChanges() throws Exception {
        ProductEntity first = createProduct("First", "FACTORY-1", true, null);
        ProductEntity second = createProduct("Second", "FACTORY-2", true, null);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> firstUpdate = executor.submit(() -> updateAfterBarrier(ready, start, first.getId()));
            Future<Boolean> secondUpdate = executor.submit(() -> updateAfterBarrier(ready, start, second.getId()));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(firstUpdate.get(10, TimeUnit.SECONDS), secondUpdate.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(jdbcTemplate.queryForList("SELECT barcode FROM products ORDER BY id", String.class))
                    .contains("AS0000000042")
                    .hasSize(2)
                    .doesNotHaveDuplicates();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM product_identifiers", Integer.class)).isEqualTo(2);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM product_reserved_identifier_claims", Integer.class)).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void shouldRejectConcurrentCrossColumnIdentifierCollision() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<Boolean> barcodeInsert = executor.submit(() ->
                    insertAfterBarrier(ready, start, "as0000000042", null));
            Future<Boolean> internalCodeInsert = executor.submit(() ->
                    insertAfterBarrier(ready, start, null, "AS0000000042"));

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Boolean> results = List.of(
                    barcodeInsert.get(10, TimeUnit.SECONDS),
                    internalCodeInsert.get(10, TimeUnit.SECONDS));

            assertThat(results).containsExactlyInAnyOrder(true, false);
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM product_identifiers WHERE upper(identifier) = ?",
                    Integer.class,
                    "AS0000000042")).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void shouldCombineCategoryAndStatusFiltersAndExcludeNonMatchingProducts() {
        CategoryEntity selectedCategory = createCategory("Mercearia");
        CategoryEntity otherCategory = createCategory("Bebidas");
        createProduct("Leite desnatado", "20001", false, selectedCategory);
        createProduct("Leite integral", "20002", true, selectedCategory);
        createProduct("Leite vegetal", "20003", false, otherCategory);
        createProduct("Creme de leite", "20004", false, otherCategory);

        ProductCatalogResponseDTO response =
                productService.searchCatalog("leite", selectedCategory.getId(), false, 0, 20);

        assertThat(response.getContent()).extracting("barcode").containsExactly("20001");
        assertThat(response.getContent()).allMatch(product -> Boolean.FALSE.equals(product.getActive()));
    }

    @Test
    void shouldReturnOneProductWhenNameAndBarcodeBothMatch() {
        createProduct("Produto 00123", "00123", true, null);

        ProductCatalogResponseDTO response = productService.searchCatalog("00123", null, true, 0, 20);

        assertThat(response.getContent()).hasSize(1);
        assertThat(response.getTotalElements()).isEqualTo(1);
    }

    @Test
    void shouldTreatLikeWildcardsAsLiteralSearchCharacters() {
        createProduct("Produto 100% Natural", "30001", true, null);
        createProduct("Produto 1000 Natural", "30002", true, null);

        ProductCatalogResponseDTO response = productService.searchCatalog("100%", null, true, 0, 20);

        assertThat(response.getContent()).extracting("barcode").containsExactly("30001");
    }

    @Test
    void shouldSortByNameAndUseIdAsDeterministicTieBreakerAcrossPages() {
        ProductEntity first = createProduct("Leite", "40001", true, null);
        ProductEntity second = createProduct("Leite", "40002", true, null);
        ProductEntity third = createProduct("Leite", "40003", true, null);

        ProductCatalogResponseDTO firstPage = productService.searchCatalog("leite", null, true, 0, 2);
        ProductCatalogResponseDTO secondPage = productService.searchCatalog("leite", null, true, 1, 2);

        assertThat(firstPage.getContent()).extracting("id").containsExactly(first.getId(), second.getId());
        assertThat(secondPage.getContent()).extracting("id").containsExactly(third.getId());
        assertThat(firstPage.getTotalElements()).isEqualTo(3);
        assertThat(firstPage.getTotalPages()).isEqualTo(2);
        assertThat(firstPage.getPage()).isEqualTo(0);
        assertThat(firstPage.getSize()).isEqualTo(2);
    }

    @Test
    void shouldReturnEmptyContentAndConsistentMetadataForPageOutsideRange() {
        createProduct("Arroz", "50001", true, null);
        createProduct("Arroz integral", "50002", true, null);
        createProduct("Arroz parboilizado", "50003", true, null);

        ProductCatalogResponseDTO response = productService.searchCatalog("arroz", null, true, 2, 2);

        assertThat(response.getContent()).isEmpty();
        assertThat(response.getPage()).isEqualTo(2);
        assertThat(response.getSize()).isEqualTo(2);
        assertThat(response.getTotalElements()).isEqualTo(3);
        assertThat(response.getTotalPages()).isEqualTo(2);
    }

    private CategoryEntity createCategory(String name) {
        return categoryRepository.saveAndFlush(CategoryEntity.builder()
                .name(name)
                .createdAt(LocalDateTime.now())
                .build());
    }

    private ProductEntity createProduct(String name, String barcode, boolean active, CategoryEntity category) {
        return createProduct(name, barcode, null, active, category);
    }

    private ProductEntity createProduct(
            String name, String barcode, String internalCode, boolean active, CategoryEntity category) {
        LocalDateTime now = LocalDateTime.now();
        return productRepository.saveAndFlush(ProductEntity.builder()
                .barcode(barcode)
                .internalCode(internalCode)
                .name(name)
                .category(category)
                .price(new BigDecimal("4.50"))
                .stock(7)
                .active(active)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    private boolean insertAfterBarrier(
            CountDownLatch ready, CountDownLatch start, String barcode, String internalCode) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start concurrent identifier inserts");
        }

        try {
            jdbcTemplate.update(
                    """
                    INSERT INTO products (barcode, internal_code, name, price, stock, active)
                    VALUES (?, ?, 'Concurrent test product', 4.50, 0, TRUE)
                    """,
                    barcode,
                    internalCode);
            return true;
        } catch (DataIntegrityViolationException ex) {
            return false;
        }
    }

    private boolean updateAfterBarrier(CountDownLatch ready, CountDownLatch start, Long productId) throws Exception {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start concurrent identifier updates");
        }
        try {
            jdbcTemplate.update("UPDATE products SET barcode = 'AS0000000042' WHERE id = ?", productId);
            return true;
        } catch (DataIntegrityViolationException ex) {
            return false;
        }
    }

    private static EmbeddedPostgres startPostgres() {
        try {
            return EmbeddedPostgres.builder().start();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not start embedded PostgreSQL for product catalog test", ex);
        }
    }
}
