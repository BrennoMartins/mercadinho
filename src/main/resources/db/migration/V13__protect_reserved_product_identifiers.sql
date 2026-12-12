LOCK TABLE products IN ACCESS EXCLUSIVE MODE;
LOCK TABLE product_identifiers IN ACCESS EXCLUSIVE MODE;

DO $$
DECLARE
    conflict_details TEXT;
BEGIN
    SELECT string_agg(
        format('%s: barcode product %s (%s), internal product %s (%s)',
            upper(b.identifier), b.product_id, b.identifier, i.product_id, i.identifier),
        '; ' ORDER BY upper(b.identifier), b.product_id, i.product_id)
    INTO conflict_details
    FROM product_identifiers b
    JOIN product_identifiers i
        ON i.identifier_type = 'INTERNAL'
        AND upper(b.identifier) = i.identifier
    WHERE b.identifier_type = 'BARCODE'
        AND b.identifier ~ '^[aA][sS][0-9]{10}$';

    IF conflict_details IS NOT NULL THEN
        RAISE EXCEPTION 'Conflicting reserved product identifiers: %', conflict_details;
    END IF;
END;
$$;

CREATE TABLE product_reserved_identifier_claims (
    identifier_key VARCHAR(12) PRIMARY KEY,
    product_id BIGINT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    identifier_type VARCHAR(16) NOT NULL
        CHECK (identifier_type IN ('BARCODE', 'INTERNAL'))
);

CREATE INDEX product_reserved_identifier_claims_product_id_idx
    ON product_reserved_identifier_claims (product_id, identifier_type);

INSERT INTO product_reserved_identifier_claims (identifier_key, product_id, identifier_type)
SELECT identifier, product_id, identifier_type
FROM product_identifiers
WHERE identifier_type = 'BARCODE' AND identifier ~ '^[aA][sS][0-9]{10}$'
UNION ALL
SELECT prefix || substring(identifier FROM 3), product_id, identifier_type
FROM product_identifiers
CROSS JOIN unnest(ARRAY['AS', 'As', 'aS', 'as']) AS prefix
WHERE identifier_type = 'INTERNAL';

CREATE FUNCTION sync_reserved_identifier_claims()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        DELETE FROM product_reserved_identifier_claims
        WHERE product_id = OLD.product_id AND identifier_type = OLD.identifier_type;
        RETURN OLD;
    END IF;

    IF NEW.identifier ~ '^[aA][sS][0-9]{10}$' THEN
        PERFORM pg_advisory_xact_lock(hashtextextended(upper(NEW.identifier), 741930));
    END IF;

    IF NEW.identifier_type = 'INTERNAL' THEN
        INSERT INTO product_reserved_identifier_claims (identifier_key, product_id, identifier_type)
        SELECT prefix || substring(NEW.identifier FROM 3), NEW.product_id, NEW.identifier_type
        FROM unnest(ARRAY['AS', 'As', 'aS', 'as']) AS prefix
        ORDER BY prefix;
    ELSIF NEW.identifier ~ '^[aA][sS][0-9]{10}$' THEN
        INSERT INTO product_reserved_identifier_claims (identifier_key, product_id, identifier_type)
        VALUES (NEW.identifier, NEW.product_id, NEW.identifier_type);
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER product_identifiers_sync_reserved_claims
AFTER INSERT OR DELETE ON product_identifiers
FOR EACH ROW
EXECUTE FUNCTION sync_reserved_identifier_claims();

CREATE FUNCTION lock_product_reserved_identifiers()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    identifiers TEXT[] := ARRAY[]::TEXT[];
    identifier TEXT;
BEGIN
    IF TG_OP <> 'INSERT' THEN
        identifiers := array_append(array_append(identifiers, OLD.barcode), OLD.internal_code);
    END IF;
    IF TG_OP <> 'DELETE' THEN
        identifiers := array_append(array_append(identifiers, NEW.barcode), NEW.internal_code);
    END IF;

    FOR identifier IN
        SELECT DISTINCT upper(code)
        FROM unnest(identifiers) AS code
        WHERE code ~ '^[aA][sS][0-9]{10}$'
        ORDER BY 1
    LOOP
        PERFORM pg_advisory_xact_lock(hashtextextended(identifier, 741930));
    END LOOP;

    IF TG_OP = 'DELETE' THEN RETURN OLD; END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER products_lock_reserved_identifiers
BEFORE INSERT OR UPDATE OF barcode, internal_code OR DELETE ON products
FOR EACH ROW
EXECUTE FUNCTION lock_product_reserved_identifiers();

CREATE FUNCTION check_product_identifier_integrity(checked_product_id BIGINT)
RETURNS VOID
LANGUAGE plpgsql
AS $$
DECLARE
    inconsistent BOOLEAN;
BEGIN
    WITH expected_identifiers AS (
        SELECT barcode AS identifier, 'BARCODE'::VARCHAR AS identifier_type
        FROM products WHERE id = checked_product_id AND barcode IS NOT NULL
        UNION ALL
        SELECT internal_code, 'INTERNAL'::VARCHAR
        FROM products WHERE id = checked_product_id AND internal_code IS NOT NULL
    ), actual_identifiers AS (
        SELECT identifier, identifier_type
        FROM product_identifiers WHERE product_id = checked_product_id
    ), expected_claims AS (
        SELECT identifier AS identifier_key, identifier_type
        FROM expected_identifiers
        WHERE identifier_type = 'BARCODE' AND identifier ~ '^[aA][sS][0-9]{10}$'
        UNION ALL
        SELECT prefix || substring(identifier FROM 3), identifier_type
        FROM expected_identifiers
        CROSS JOIN unnest(ARRAY['AS', 'As', 'aS', 'as']) AS prefix
        WHERE identifier_type = 'INTERNAL'
    ), actual_claims AS (
        SELECT identifier_key, identifier_type
        FROM product_reserved_identifier_claims WHERE product_id = checked_product_id
    )
    SELECT EXISTS (
        (SELECT * FROM expected_identifiers EXCEPT SELECT * FROM actual_identifiers)
        UNION ALL
        (SELECT * FROM actual_identifiers EXCEPT SELECT * FROM expected_identifiers)
        UNION ALL
        (SELECT * FROM expected_claims EXCEPT SELECT * FROM actual_claims)
        UNION ALL
        (SELECT * FROM actual_claims EXCEPT SELECT * FROM expected_claims)
    ) INTO inconsistent;

    IF inconsistent THEN
        RAISE EXCEPTION 'Inconsistent identifiers for product %', checked_product_id
            USING ERRCODE = '23514', CONSTRAINT = 'product_identifier_integrity';
    END IF;
END;
$$;

CREATE FUNCTION enforce_product_identifier_integrity()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
DECLARE
    old_product_id BIGINT;
    new_product_id BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'products' THEN
        IF TG_OP = 'UPDATE' AND NEW.barcode IS NOT DISTINCT FROM OLD.barcode
                AND NEW.internal_code IS NOT DISTINCT FROM OLD.internal_code THEN
            RETURN NULL;
        END IF;
        IF TG_OP <> 'INSERT' THEN old_product_id := OLD.id; END IF;
        IF TG_OP <> 'DELETE' THEN new_product_id := NEW.id; END IF;
    ELSE
        IF TG_OP <> 'INSERT' THEN old_product_id := OLD.product_id; END IF;
        IF TG_OP <> 'DELETE' THEN new_product_id := NEW.product_id; END IF;
    END IF;

    IF old_product_id IS NOT NULL THEN
        PERFORM check_product_identifier_integrity(old_product_id);
    END IF;
    IF new_product_id IS NOT NULL AND new_product_id IS DISTINCT FROM old_product_id THEN
        PERFORM check_product_identifier_integrity(new_product_id);
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER products_identifier_integrity
AFTER INSERT OR UPDATE OR DELETE ON products
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
EXECUTE FUNCTION enforce_product_identifier_integrity();

CREATE CONSTRAINT TRIGGER product_identifiers_integrity
AFTER INSERT OR UPDATE OR DELETE ON product_identifiers
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
EXECUTE FUNCTION enforce_product_identifier_integrity();

CREATE CONSTRAINT TRIGGER product_reserved_claims_integrity
AFTER INSERT OR UPDATE OR DELETE ON product_reserved_identifier_claims
DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
EXECUTE FUNCTION enforce_product_identifier_integrity();

DO $$
DECLARE
    product RECORD;
BEGIN
    FOR product IN SELECT id FROM products LOOP
        PERFORM check_product_identifier_integrity(product.id);
    END LOOP;
END;
$$;

CREATE FUNCTION reject_new_zero_internal_code()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF NEW.internal_code = 'AS0000000000'
            AND (TG_OP = 'INSERT' OR OLD.internal_code IS DISTINCT FROM NEW.internal_code) THEN
        RAISE EXCEPTION 'Internal product code AS0000000000 is invalid'
            USING ERRCODE = '23514', CONSTRAINT = 'products_internal_code_nonzero';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER products_reject_new_zero_internal_code
BEFORE INSERT OR UPDATE OF internal_code ON products
FOR EACH ROW
EXECUTE FUNCTION reject_new_zero_internal_code();

ALTER SEQUENCE product_internal_code_seq CYCLE;

DO $$
DECLARE
    highest_internal_code BIGINT;
BEGIN
    SELECT MAX(substring(internal_code FROM 3)::BIGINT)
    INTO highest_internal_code
    FROM products
    WHERE internal_code IS NOT NULL;

    IF highest_internal_code IS NULL OR highest_internal_code = 0 THEN
        PERFORM setval('product_internal_code_seq', 1, FALSE);
    ELSE
        PERFORM setval('product_internal_code_seq', highest_internal_code, TRUE);
    END IF;
END;
$$;
