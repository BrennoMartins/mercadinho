ALTER TABLE products
    ALTER COLUMN barcode DROP NOT NULL,
    ADD COLUMN internal_code VARCHAR(12),
    ADD CONSTRAINT products_internal_code_format
        CHECK (internal_code IS NULL OR internal_code ~ '^AS[0-9]{10}$'),
    ADD CONSTRAINT products_internal_code_key UNIQUE (internal_code);

CREATE TABLE product_identifiers (
    identifier VARCHAR(50) PRIMARY KEY,
    product_id BIGINT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
    identifier_type VARCHAR(16) NOT NULL
        CHECK (identifier_type IN ('BARCODE', 'INTERNAL')),
    CONSTRAINT product_identifiers_product_type_key UNIQUE (product_id, identifier_type)
);

INSERT INTO product_identifiers (identifier, product_id, identifier_type)
SELECT barcode, id, 'BARCODE'
FROM products
WHERE barcode IS NOT NULL;

CREATE FUNCTION sync_product_identifiers()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        DELETE FROM product_identifiers
        WHERE product_id = OLD.id;
    END IF;

    IF NEW.barcode IS NOT NULL THEN
        INSERT INTO product_identifiers (identifier, product_id, identifier_type)
        VALUES (NEW.barcode, NEW.id, 'BARCODE');
    END IF;

    IF NEW.internal_code IS NOT NULL THEN
        INSERT INTO product_identifiers (identifier, product_id, identifier_type)
        VALUES (NEW.internal_code, NEW.id, 'INTERNAL');
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER products_sync_identifiers
AFTER INSERT OR UPDATE OF barcode, internal_code
ON products
FOR EACH ROW
EXECUTE FUNCTION sync_product_identifiers();

CREATE SEQUENCE product_internal_code_seq
    AS BIGINT
    INCREMENT BY 1
    MINVALUE 1
    MAXVALUE 9999999999
    START WITH 1
    NO CYCLE;
