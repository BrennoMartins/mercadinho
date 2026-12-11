package br.com.aromasabor.mercadinho.product.service;

import br.com.aromasabor.mercadinho.product.dto.CategoryResponseDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductUpdateRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductCatalogResponseDTO;
import br.com.aromasabor.mercadinho.product.dto.ProductResponseDTO;
import br.com.aromasabor.mercadinho.product.dto.StockAdjustmentRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.StockDiscardRequestDTO;
import br.com.aromasabor.mercadinho.product.dto.StockReplenishmentRequestDTO;
import br.com.aromasabor.mercadinho.product.entity.CategoryEntity;
import br.com.aromasabor.mercadinho.product.entity.ProductEntity;
import br.com.aromasabor.mercadinho.product.exception.CategoryNotFoundException;
import br.com.aromasabor.mercadinho.product.exception.ProductAlreadyExistsException;
import br.com.aromasabor.mercadinho.product.exception.ProductAlreadyActiveException;
import br.com.aromasabor.mercadinho.product.exception.ProductCostNotDefinedException;
import br.com.aromasabor.mercadinho.product.exception.InvalidProductIdentifierException;
import br.com.aromasabor.mercadinho.product.exception.InternalCodeExhaustedException;
import br.com.aromasabor.mercadinho.product.exception.InvalidProductCatalogQueryException;
import br.com.aromasabor.mercadinho.product.exception.ProductNotFoundException;
import br.com.aromasabor.mercadinho.product.exception.InsufficientStockForDiscardException;
import br.com.aromasabor.mercadinho.product.exception.StockAdjustmentNotNeededException;
import br.com.aromasabor.mercadinho.product.repository.CategoryRepository;
import br.com.aromasabor.mercadinho.product.repository.ProductRepository;
import br.com.aromasabor.mercadinho.sale.entity.StockMovementEntity;
import br.com.aromasabor.mercadinho.sale.dto.StockMovementResponseDTO;
import br.com.aromasabor.mercadinho.sale.repository.StockMovementRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProductService {

    private static final String MOVEMENT_TYPE_ENTRY = "ENTRY";
    private static final String MOVEMENT_TYPE_ADJUSTMENT = "ADJUSTMENT";
    private static final String MOVEMENT_TYPE_DISCARD = "DISCARD";
    private static final int PRODUCT_CATALOG_MAX_SIZE = 100;
    private static final long MAX_INTERNAL_CODE = 9_999_999_999L;
    private static final Pattern INTERNAL_CODE_PATTERN = Pattern.compile("AS\\d{10}", Pattern.CASE_INSENSITIVE);
    private static final Set<String> PRODUCT_IDENTIFIER_CONSTRAINTS = Set.of(
            "products_barcode_key",
            "products_internal_code_key",
            "product_identifiers_pkey",
            "product_reserved_identifier_claims_pkey");

    private final ProductRepository productRepository;
    private final CategoryRepository categoryRepository;
    private final StockMovementRepository stockMovementRepository;

    public ProductService(ProductRepository productRepository,
                          CategoryRepository categoryRepository,
                          StockMovementRepository stockMovementRepository) {
        this.productRepository = productRepository;
        this.categoryRepository = categoryRepository;
        this.stockMovementRepository = stockMovementRepository;
    }

    @Transactional
    public ProductResponseDTO create(ProductRequestDTO request) {
        String barcode = normalizeBarcode(request.getBarcode());
        if (barcode != null) {
            validateIdentifierAvailability(barcode, null);
        }

        CategoryEntity category = categoryRepository.findById(request.getCategoryId())
                .orElseThrow(() -> new CategoryNotFoundException("Category not found with id: " + request.getCategoryId()));

        String internalCode = barcode == null ? generateInternalCode() : null;

        LocalDateTime now = LocalDateTime.now();

        ProductEntity product = ProductEntity.builder()
                .barcode(barcode)
                .internalCode(internalCode)
                .name(request.getName().toUpperCase(Locale.ROOT))
                .category(category)
                .price(request.getPrice())
                .costPrice(request.getCostPrice())
                .stock(request.getStock())
                .active(true)
                .createdAt(now)
                .updatedAt(now)
                .build();

        return toResponse(saveProduct(product));
    }

    @Transactional(readOnly = true)
    public List<ProductResponseDTO> findAll() {
        return productRepository.findByActiveTrue().stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ProductResponseDTO> findInactive() {
        return productRepository.findByActiveFalseOrderByIdAsc().stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ProductResponseDTO findById(Long id) {
        ProductEntity product = productRepository.findById(id)
                .filter(ProductEntity::getActive)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));
        return toResponse(product);
    }

    @Transactional(readOnly = true)
    public ProductResponseDTO findByBarcode(String identifier) {
        Optional<ProductEntity> product = productRepository.findByIdentifier(identifier);
        if (product.isEmpty() && isInternalCodeFormat(identifier)) {
            product = productRepository.findByInternalCode(identifier.toUpperCase(Locale.ROOT));
        }

        return toResponse(product.orElseThrow(
                () -> new ProductNotFoundException("Product not found with identifier: " + identifier)));
    }

    @Transactional(readOnly = true)
    public List<ProductResponseDTO> searchByName(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }

        return productRepository.findTop10ByActiveTrueAndNameContainingIgnoreCaseOrderByNameAscIdAsc(name.trim())
                .stream()
                .map(this::toResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public ProductCatalogResponseDTO searchCatalog(
            String search, Long categoryId, boolean active, int page, int size) {
        if (search == null || search.isBlank()) {
            throw new InvalidProductCatalogQueryException("O parâmetro search não pode estar vazio.");
        }
        if (categoryId != null && categoryId < 1) {
            throw new InvalidProductCatalogQueryException("O parâmetro categoryId deve ser maior que zero.");
        }
        if (page < 0) {
            throw new InvalidProductCatalogQueryException("O parâmetro page deve ser maior ou igual a zero.");
        }
        if (size < 1 || size > PRODUCT_CATALOG_MAX_SIZE) {
            throw new InvalidProductCatalogQueryException(
                    "O parâmetro size deve estar entre 1 e " + PRODUCT_CATALOG_MAX_SIZE + ".");
        }

        String normalizedSearch = search.trim();
        String escapedNameSearch = normalizedSearch
                .replace("!", "!!")
                .replace("%", "!%")
                .replace("_", "!_");
        Page<ProductEntity> resultPage = productRepository.searchCatalog(
                escapedNameSearch,
                normalizedSearch,
                isInternalCodeFormat(normalizedSearch) ? normalizedSearch.toUpperCase(Locale.ROOT) : normalizedSearch,
                categoryId,
                active,
                PageRequest.of(page, size, Sort.by(Sort.Order.asc("name"), Sort.Order.asc("id"))));

        return new ProductCatalogResponseDTO(
                resultPage.getContent().stream().map(this::toResponse).toList(),
                resultPage.getNumber(),
                resultPage.getSize(),
                resultPage.getTotalElements(),
                resultPage.getTotalPages());
    }

    @Transactional
    public ProductResponseDTO update(Long id, ProductUpdateRequestDTO request) {
        ProductEntity product = productRepository.findById(id)
                .filter(ProductEntity::getActive)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));

        String requestedBarcode = normalizeBarcode(request.getBarcode());

        if (request.getBarcode() != null && requestedBarcode == null
                && product.getBarcode() != null && product.getInternalCode() == null) {
            throw new InvalidProductIdentifierException("O código de fábrica não pode ser removido do produto.");
        }
        if (requestedBarcode != null && product.getInternalCode() != null && product.getBarcode() == null) {
            throw new InvalidProductIdentifierException(
                    "O código interno não pode ser substituído por um código de fábrica.");
        }
        if (requestedBarcode != null) {
            validateIdentifierAvailability(requestedBarcode, id);
            product.setBarcode(requestedBarcode);
        }
        if (product.getBarcode() == null && product.getInternalCode() == null
                && requestedBarcode == null) {
            throw new InvalidProductIdentifierException("O produto deve possuir ao menos um identificador.");
        }

        if (request.getName() != null && !request.getName().isBlank()) {
            product.setName(request.getName().toUpperCase(Locale.ROOT));
        }

        if (request.getCategoryId() != null) {
            CategoryEntity category = categoryRepository.findById(request.getCategoryId())
                    .orElseThrow(() -> new CategoryNotFoundException("Category not found with id: " + request.getCategoryId()));
            product.setCategory(category);
        }

        if (request.getPrice() != null) {
            product.setPrice(request.getPrice());
        }

        if (request.getCostPrice() != null) {
            product.setCostPrice(request.getCostPrice());
        }

        product.setUpdatedAt(LocalDateTime.now());
        return toResponse(saveProduct(product));
    }

    @Transactional
    public void delete(Long id) {
        ProductEntity product = productRepository.findById(id)
                .filter(ProductEntity::getActive)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));

        product.setActive(false);
        product.setUpdatedAt(LocalDateTime.now());
        productRepository.save(product);
    }

    @Transactional
    public ProductResponseDTO reactivate(Long id) {
        ProductEntity product = productRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));

        if (Boolean.TRUE.equals(product.getActive())) {
            throw new ProductAlreadyActiveException("Produto já está ativo.");
        }

        if (product.getBarcode() == null && product.getInternalCode() == null) {
            throw new InvalidProductIdentifierException("O produto deve possuir ao menos um identificador.");
        }
        validateIdentifierAvailability(product.getBarcode(), id);
        validateIdentifierAvailability(product.getInternalCode(), id);

        product.setActive(true);
        product.setUpdatedAt(LocalDateTime.now());
        return toResponse(productRepository.save(product));
    }

    @Transactional
    public ProductResponseDTO replenishStock(Long id, StockReplenishmentRequestDTO request) {
        ProductEntity product = productRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));

        if (!Boolean.TRUE.equals(product.getActive())) {
            throw new ProductNotFoundException("Product not found with id: " + id);
        }

        BigDecimal unitCostPrice = request.getUnitCostPrice();
        BigDecimal currentCostPrice = product.getCostPrice();
        if (product.getStock() > 0 && currentCostPrice == null) {
            throw new ProductCostNotDefinedException(
                    "O custo médio do estoque existente não está cadastrado. "
                            + "Atualize o custo do produto antes de registrar a reposição.");
        }

        BigDecimal newCostPrice;
        if (product.getStock() == 0) {
            newCostPrice = unitCostPrice;
        } else {
            BigDecimal existingStockValue = currentCostPrice.multiply(BigDecimal.valueOf(product.getStock()));
            BigDecimal incomingStockValue = unitCostPrice.multiply(BigDecimal.valueOf(request.getQuantity()));
            BigDecimal resultingStock = BigDecimal.valueOf((long) product.getStock() + request.getQuantity());
            newCostPrice = existingStockValue.add(incomingStockValue)
                    .divide(resultingStock, 2, RoundingMode.HALF_UP);
        }

        LocalDateTime now = LocalDateTime.now();
        product.setStock(product.getStock() + request.getQuantity());
        product.setCostPrice(newCostPrice);
        product.setUpdatedAt(now);

        StockMovementEntity movement = StockMovementEntity.builder()
                .product(product)
                .movementType(MOVEMENT_TYPE_ENTRY)
                .quantity(request.getQuantity())
                .stockAfter(product.getStock())
                .referenceSale(null)
                .reason(request.getReason())
                .createdAt(now)
                .build();

        stockMovementRepository.save(movement);
        return toResponse(productRepository.save(product));
    }

    @Transactional
    public ProductResponseDTO adjustStock(Long id, StockAdjustmentRequestDTO request) {
        ProductEntity product = productRepository.findByIdForUpdate(id)
                .filter(ProductEntity::getActive)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));

        int quantityDifference = request.getQuantityOnHand() - product.getStock();
        if (quantityDifference == 0) {
            throw new StockAdjustmentNotNeededException(
                    "A quantidade informada é igual ao estoque atual; nenhum ajuste foi registrado.");
        }

        LocalDateTime now = LocalDateTime.now();
        product.setStock(request.getQuantityOnHand());
        product.setUpdatedAt(now);

        StockMovementEntity movement = StockMovementEntity.builder()
                .product(product)
                .movementType(MOVEMENT_TYPE_ADJUSTMENT)
                .quantity(quantityDifference)
                .stockAfter(product.getStock())
                .referenceSale(null)
                .reason(request.getReason().trim())
                .createdAt(now)
                .build();

        stockMovementRepository.save(movement);
        return toResponse(productRepository.save(product));
    }

    @Transactional
    public StockMovementResponseDTO discardStock(Long id, StockDiscardRequestDTO request) {
        ProductEntity product = productRepository.findByIdForUpdate(id)
                .filter(ProductEntity::getActive)
                .orElseThrow(() -> new ProductNotFoundException("Product not found with id: " + id));

        if (request.getQuantity() > product.getStock()) {
            throw new InsufficientStockForDiscardException(
                    "A quantidade a descartar não pode ser maior que o estoque disponível.");
        }

        LocalDateTime now = LocalDateTime.now();
        product.setStock(product.getStock() - request.getQuantity());
        product.setUpdatedAt(now);

        StockMovementEntity movement = StockMovementEntity.builder()
                .product(product)
                .movementType(MOVEMENT_TYPE_DISCARD)
                .quantity(-request.getQuantity())
                .stockAfter(product.getStock())
                .referenceSale(null)
                .reason(request.getObservation() == null || request.getObservation().isBlank()
                        ? null
                        : request.getObservation().trim())
                .discardReason(request.getReason().name())
                .createdAt(now)
                .build();

        StockMovementEntity savedMovement = stockMovementRepository.save(movement);
        productRepository.save(product);

        return new StockMovementResponseDTO(
                savedMovement.getId(),
                product.getId(),
                product.getName(),
                savedMovement.getMovementType(),
                savedMovement.getQuantity(),
                savedMovement.getStockAfter(),
                savedMovement.getCreatedAt(),
                savedMovement.getReason(),
                savedMovement.getDiscardReason(),
                null);
    }

    private String normalizeBarcode(String barcode) {
        return barcode == null || barcode.isBlank() ? null : barcode;
    }

    private boolean isInternalCodeFormat(String identifier) {
        return identifier != null && INTERNAL_CODE_PATTERN.matcher(identifier).matches();
    }

    private String generateInternalCode() {
        while (true) {
            Long sequenceValue = productRepository.nextInternalCodeSequenceValue();
            if (sequenceValue == null || sequenceValue < 1 || sequenceValue > MAX_INTERNAL_CODE) {
                throw new IllegalStateException("A sequência retornou um código interno inválido.");
            }
            String internalCode = String.format(Locale.ROOT, "AS%010d", sequenceValue);
            productRepository.lockReservedIdentifier(internalCode);
            if (!productRepository.existsReservedIdentifier(internalCode)) {
                return internalCode;
            }
            if (productRepository.internalCodeSpaceExhausted()) {
                throw new InternalCodeExhaustedException("Não há códigos internos disponíveis.");
            }
        }
    }

    private void validateIdentifierAvailability(String identifier, Long excludedProductId) {
        if (identifier == null) {
            return;
        }

        boolean identifierExists = excludedProductId == null
                ? productRepository.existsByIdentifier(identifier)
                : productRepository.existsByIdentifierAndProductIdNot(identifier, excludedProductId);
        if (identifierExists) {
            throw new ProductAlreadyExistsException("Produto já cadastrado.");
        }
    }

    private ProductEntity saveProduct(ProductEntity product) {
        try {
            return productRepository.saveAndFlush(product);
        } catch (DataIntegrityViolationException exception) {
            if (isProductIdentifierConstraintViolation(exception)) {
                throw new ProductAlreadyExistsException("Produto já cadastrado.");
            }
            throw exception;
        }
    }

    private boolean isProductIdentifierConstraintViolation(DataIntegrityViolationException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof ConstraintViolationException constraintViolation) {
                String constraintName = constraintViolation.getConstraintName();
                if (constraintName != null && PRODUCT_IDENTIFIER_CONSTRAINTS.contains(constraintName)) {
                    return true;
                }
            }
            cause = cause.getCause();
        }
        return false;
    }

    private ProductResponseDTO toResponse(ProductEntity product) {
        ProductResponseDTO response = new ProductResponseDTO();
        response.setId(product.getId());
        response.setBarcode(product.getBarcode());
        response.setInternalCode(product.getInternalCode());
        response.setName(product.getName());
        response.setPrice(product.getPrice());
        response.setCostPrice(product.getCostPrice());
        response.setStock(product.getStock());
        response.setActive(product.getActive());
        response.setCreatedAt(product.getCreatedAt());
        response.setUpdatedAt(product.getUpdatedAt());

        if (product.getCategory() != null) {
            CategoryResponseDTO categoryResponse = new CategoryResponseDTO();
            categoryResponse.setId(product.getCategory().getId());
            categoryResponse.setName(product.getCategory().getName());
            categoryResponse.setCreatedAt(product.getCategory().getCreatedAt());
            response.setCategory(categoryResponse);
        }

        return response;
    }
}
