DO $migration$
DECLARE
    app_schema TEXT := current_schema();
    function_name TEXT;
    grantee_name TEXT;
BEGIN
    EXECUTE format($definition$
        CREATE OR REPLACE FUNCTION %1$I.sync_product_identifiers()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, pg_temp
        AS $function$
        BEGIN
            IF TG_RELID <> %2$L::pg_catalog.regclass OR TG_WHEN <> 'AFTER'
                    OR TG_LEVEL <> 'ROW' OR TG_OP NOT IN ('INSERT', 'UPDATE') THEN
                RAISE EXCEPTION 'Unexpected trigger context for product identifier synchronization'
                    USING ERRCODE = '42501';
            END IF;
            IF TG_OP = 'UPDATE' THEN
                DELETE FROM %1$I.product_identifiers WHERE product_id = OLD.id;
            END IF;

            IF NEW.barcode IS NOT NULL THEN
                INSERT INTO %1$I.product_identifiers (identifier, product_id, identifier_type)
                VALUES (NEW.barcode, NEW.id, 'BARCODE');
            END IF;

            IF NEW.internal_code IS NOT NULL THEN
                INSERT INTO %1$I.product_identifiers (identifier, product_id, identifier_type)
                VALUES (NEW.internal_code, NEW.id, 'INTERNAL');
            END IF;
            RETURN NEW;
        END;
        $function$
    $definition$, app_schema, format('%I.products', app_schema));

    EXECUTE format($definition$
        CREATE OR REPLACE FUNCTION %1$I.sync_reserved_identifier_claims()
        RETURNS TRIGGER
        LANGUAGE plpgsql
        SECURITY DEFINER
        SET search_path = pg_catalog, pg_temp
        AS $function$
        BEGIN
            IF TG_RELID <> %2$L::pg_catalog.regclass OR TG_WHEN <> 'AFTER'
                    OR TG_LEVEL <> 'ROW' OR TG_OP NOT IN ('INSERT', 'DELETE') THEN
                RAISE EXCEPTION 'Unexpected trigger context for reserved identifier synchronization'
                    USING ERRCODE = '42501';
            END IF;
            IF TG_OP = 'DELETE' THEN
                DELETE FROM %1$I.product_reserved_identifier_claims
                WHERE product_id = OLD.product_id AND identifier_type = OLD.identifier_type;
                RETURN OLD;
            END IF;

            IF NEW.identifier ~ '^[aA][sS][0-9]{10}$' THEN
                PERFORM pg_catalog.pg_advisory_xact_lock(
                    pg_catalog.hashtextextended(pg_catalog.upper(NEW.identifier), 741930));
            END IF;

            IF NEW.identifier_type = 'INTERNAL' THEN
                INSERT INTO %1$I.product_reserved_identifier_claims (identifier_key, product_id, identifier_type)
                SELECT prefix || pg_catalog.substr(NEW.identifier, 3), NEW.product_id, NEW.identifier_type
                FROM pg_catalog.unnest(ARRAY['AS', 'As', 'aS', 'as']) AS prefix
                ORDER BY prefix;
            ELSIF NEW.identifier ~ '^[aA][sS][0-9]{10}$' THEN
                INSERT INTO %1$I.product_reserved_identifier_claims (identifier_key, product_id, identifier_type)
                VALUES (NEW.identifier, NEW.product_id, NEW.identifier_type);
            END IF;
            RETURN NEW;
        END;
        $function$
    $definition$, app_schema, format('%I.product_identifiers', app_schema));

    FOREACH function_name IN ARRAY ARRAY['sync_product_identifiers', 'sync_reserved_identifier_claims'] LOOP
        EXECUTE format('REVOKE ALL ON FUNCTION %I.%I() FROM PUBLIC CASCADE', app_schema, function_name);
        FOR grantee_name IN
            SELECT DISTINCT pg_catalog.pg_get_userbyid(acl.grantee)
            FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            CROSS JOIN LATERAL pg_catalog.aclexplode(p.proacl) acl
            WHERE n.nspname = app_schema AND p.proname = function_name
              AND p.pronargs = 0 AND acl.grantee <> 0 AND acl.grantee <> p.proowner
        LOOP
            EXECUTE format('REVOKE ALL ON FUNCTION %I.%I() FROM %I CASCADE',
                           app_schema, function_name, grantee_name);
        END LOOP;
    END LOOP;
END;
$migration$;
