package br.com.aromasabor.mercadinho.product.repository;

import br.com.aromasabor.mercadinho.product.entity.ProductEntity;
import br.com.aromasabor.mercadinho.product.repository.projection.LowStockProductProjection;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProductRepository extends JpaRepository<ProductEntity, Long> {

    Optional<ProductEntity> findByBarcode(String barcode);

    Optional<ProductEntity> findByInternalCode(String internalCode);

    @Query("""
            select p
            from ProductEntity p
            where p.barcode = :identifier or p.internalCode = :identifier
            """)
    Optional<ProductEntity> findByIdentifier(@Param("identifier") String identifier);

    @Query(value = "SELECT nextval('product_internal_code_seq')", nativeQuery = true)
    Long nextInternalCodeSequenceValue();

    @Query(value = """
            SELECT pg_advisory_xact_lock(hashtextextended(:identifier, 741930)) IS NULL
            """, nativeQuery = true)
    Boolean lockReservedIdentifier(@Param("identifier") String identifier);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM product_reserved_identifier_claims
                WHERE identifier_key IN (
                    concat('AS', substring(:identifier, 3)),
                    concat('As', substring(:identifier, 3)),
                    concat('aS', substring(:identifier, 3)),
                    concat('as', substring(:identifier, 3))
                )
            )
            """, nativeQuery = true)
    boolean existsReservedIdentifier(@Param("identifier") String identifier);

    @Query(value = """
            SELECT count(DISTINCT substring(identifier_key FROM 3)::bigint) >=
                (SELECT seqmax FROM pg_sequence WHERE seqrelid = 'product_internal_code_seq'::regclass)
            FROM product_reserved_identifier_claims
            WHERE substring(identifier_key FROM 3)::bigint BETWEEN 1 AND
                (SELECT seqmax FROM pg_sequence WHERE seqrelid = 'product_internal_code_seq'::regclass)
            """, nativeQuery = true)
    boolean internalCodeSpaceExhausted();

    @Query(value = """
            SELECT EXISTS (
                SELECT 1
                FROM product_identifiers
                WHERE identifier = :identifier
            )
            """, nativeQuery = true)
    boolean existsByIdentifier(@Param("identifier") String identifier);

    @Query(value = """
            SELECT EXISTS (
                SELECT 1
                FROM product_identifiers
                WHERE identifier = :identifier
                  AND product_id <> :excludedProductId
            )
            """, nativeQuery = true)
    boolean existsByIdentifierAndProductIdNot(
            @Param("identifier") String identifier,
            @Param("excludedProductId") Long excludedProductId);

    boolean existsByCategory_Id(Long categoryId);

    List<ProductEntity> findByActiveTrue();

    List<ProductEntity> findByActiveFalseOrderByIdAsc();

    List<ProductEntity> findTop10ByActiveTrueAndNameContainingIgnoreCaseOrderByNameAscIdAsc(String name);

    @Query(
            value = """
                    select p
                    from ProductEntity p
                    where p.active = :active
                      and (:categoryId is null or p.category.id = :categoryId)
                      and (
                          lower(p.name) like lower(concat('%', :nameSearch, '%')) escape '!'
                          or p.barcode = :barcodeSearch
                          or p.internalCode = :internalCodeSearch
                      )
                    """,
            countQuery = """
                    select count(p)
                    from ProductEntity p
                    where p.active = :active
                      and (:categoryId is null or p.category.id = :categoryId)
                      and (
                          lower(p.name) like lower(concat('%', :nameSearch, '%')) escape '!'
                          or p.barcode = :barcodeSearch
                          or p.internalCode = :internalCodeSearch
                      )
                    """)
    Page<ProductEntity> searchCatalog(
            @Param("nameSearch") String nameSearch,
            @Param("barcodeSearch") String barcodeSearch,
            @Param("internalCodeSearch") String internalCodeSearch,
            @Param("categoryId") Long categoryId,
            @Param("active") boolean active,
            Pageable pageable);

    @Query("""
            select p.id as id,
                   p.name as name,
                   p.barcode as barcode,
                   p.internalCode as internalCode,
                   p.stock as stock
            from ProductEntity p
            where p.active = true
              and p.stock <= :stockThreshold
            order by p.stock asc, p.name asc, p.id asc
            """)
    List<LowStockProductProjection> findLowStockProducts(@Param("stockThreshold") Integer stockThreshold);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select p
            from ProductEntity p
            where p.id in :ids
            """)
    List<ProductEntity> findAllByIdInForUpdate(@Param("ids") Collection<Long> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select p
            from ProductEntity p
            where p.id = :id
            """)
    Optional<ProductEntity> findByIdForUpdate(@Param("id") Long id);

    long countByActiveTrueAndStockLessThanEqual(Integer stock);
}
