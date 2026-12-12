DO $provision$
DECLARE
    app_schema TEXT := current_schema();
    runtime_name TEXT := current_setting('aromasabor.runtime_role', true);
    runtime_oid OID;
    migration_oid OID;
    object_oid OID;
    object_schema TEXT;
    object_name TEXT;
    privilege_name TEXT;
    sequence_name TEXT;
BEGIN
    SELECT oid INTO runtime_oid
    FROM pg_catalog.pg_roles
    WHERE rolname = runtime_name
      AND rolcanlogin AND NOT rolsuper AND NOT rolcreatedb AND NOT rolcreaterole
      AND NOT rolreplication AND NOT rolbypassrls;

    IF runtime_oid IS NULL OR app_schema IS NULL THEN
        RAISE EXCEPTION 'A non-administrative login role and an application schema are required';
    END IF;
    SELECT nspowner INTO migration_oid FROM pg_catalog.pg_namespace WHERE nspname = app_schema;
    IF migration_oid <> current_user::pg_catalog.regrole::oid
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_roles
                  WHERE oid = migration_oid AND (rolsuper OR rolcreatedb OR rolcreaterole
                                                 OR rolreplication OR rolbypassrls))
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members WHERE member = migration_oid)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c
                  JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname = app_schema AND c.relowner <> migration_oid)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc p
                  JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                  WHERE n.nspname = app_schema AND p.proowner <> migration_oid) THEN
        RAISE EXCEPTION 'Migration role must be the non-administrative owner of the application schema and objects';
    END IF;
    IF NOT pg_catalog.has_database_privilege(runtime_oid, current_database(), 'CONNECT') THEN
        RAISE EXCEPTION 'Runtime role needs CONNECT on the application database';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members WHERE member = runtime_oid)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspowner = runtime_oid)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_class WHERE relowner = runtime_oid)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_proc WHERE proowner = runtime_oid)
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_database WHERE datname = current_database()
                  AND datdba = runtime_oid)
       OR pg_catalog.has_database_privilege(runtime_oid, current_database(), 'CREATE')
       OR pg_catalog.has_database_privilege(runtime_oid, current_database(), 'TEMPORARY')
       OR EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n
                  WHERE pg_catalog.has_schema_privilege(runtime_oid, n.oid, 'CREATE')) THEN
        RAISE EXCEPTION 'Runtime role has ownership, membership, administrative or DDL privileges';
    END IF;

    EXECUTE format('GRANT USAGE ON SCHEMA %I TO %I', app_schema, runtime_name);
    FOREACH object_name IN ARRAY ARRAY[
        'categories', 'products', 'sales', 'sale_items', 'stock_movements', 'turns',
        'product_identifiers', 'product_reserved_identifier_claims', 'flyway_schema_history'
    ] LOOP
        EXECUTE format('REVOKE ALL ON TABLE %I.%I FROM %I', app_schema, object_name, runtime_name);
    END LOOP;

    EXECUTE format('GRANT SELECT, INSERT, UPDATE, DELETE ON %I.categories TO %I', app_schema, runtime_name);
    EXECUTE format('GRANT SELECT, INSERT, UPDATE ON %I.products, %I.turns TO %I',
                   app_schema, app_schema, runtime_name);
    EXECUTE format('GRANT SELECT, INSERT ON %I.sales, %I.sale_items, %I.stock_movements TO %I',
                   app_schema, app_schema, app_schema, runtime_name);
    EXECUTE format('GRANT SELECT ON %I.product_identifiers, %I.product_reserved_identifier_claims TO %I',
                   app_schema, app_schema, runtime_name);

    FOREACH sequence_name IN ARRAY ARRAY[
        'categories_id_seq', 'products_id_seq', 'sales_id_seq', 'sale_items_id_seq',
        'stock_movements_id_seq', 'product_internal_code_seq'
    ] LOOP
        EXECUTE format('REVOKE ALL ON SEQUENCE %I.%I FROM %I', app_schema, sequence_name, runtime_name);
        EXECUTE format('GRANT USAGE ON SEQUENCE %I.%I TO %I', app_schema, sequence_name, runtime_name);
        IF NOT pg_catalog.has_sequence_privilege(runtime_oid, format('%I.%I', app_schema, sequence_name), 'USAGE') THEN
            RAISE EXCEPTION 'Runtime role needs USAGE on sequence %', sequence_name;
        END IF;
        IF pg_catalog.has_sequence_privilege(runtime_oid, format('%I.%I', app_schema, sequence_name), 'UPDATE') THEN
            RAISE EXCEPTION 'Runtime role has UPDATE on sequence %', sequence_name;
        END IF;
    END LOOP;

    EXECUTE format('GRANT EXECUTE ON FUNCTION %I.check_product_identifier_integrity(bigint) TO %I',
                   app_schema, runtime_name);
    EXECUTE format('REVOKE ALL ON FUNCTION %I.sync_product_identifiers() FROM %I', app_schema, runtime_name);
    EXECUTE format('REVOKE ALL ON FUNCTION %I.sync_reserved_identifier_claims() FROM %I', app_schema, runtime_name);

    IF NOT pg_catalog.has_schema_privilege(runtime_oid, app_schema, 'USAGE')
       OR NOT pg_catalog.has_function_privilege(
           runtime_oid, format('%I.check_product_identifier_integrity(bigint)', app_schema), 'EXECUTE') THEN
        RAISE EXCEPTION 'Runtime role lacks schema or integrity function privileges';
    END IF;
    FOR object_name, privilege_name IN
        SELECT * FROM (VALUES
            ('categories', 'SELECT'), ('categories', 'INSERT'), ('categories', 'UPDATE'), ('categories', 'DELETE'),
            ('products', 'SELECT'), ('products', 'INSERT'), ('products', 'UPDATE'),
            ('turns', 'SELECT'), ('turns', 'INSERT'), ('turns', 'UPDATE'),
            ('sales', 'SELECT'), ('sales', 'INSERT'),
            ('sale_items', 'SELECT'), ('sale_items', 'INSERT'),
            ('stock_movements', 'SELECT'), ('stock_movements', 'INSERT'),
            ('product_identifiers', 'SELECT'), ('product_reserved_identifier_claims', 'SELECT')
        ) AS required(table_name, privilege)
    LOOP
        IF NOT pg_catalog.has_table_privilege(
                runtime_oid, format('%I.%I', app_schema, object_name), privilege_name) THEN
            RAISE EXCEPTION 'Runtime role needs % on %', privilege_name, object_name;
        END IF;
    END LOOP;

    FOR object_schema, object_name, object_oid IN
        SELECT n.nspname, c.relname, c.oid FROM pg_catalog.pg_class c
        JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f')
    LOOP
        IF pg_catalog.has_table_privilege(runtime_oid, object_oid, 'TRUNCATE')
           OR pg_catalog.has_table_privilege(runtime_oid, object_oid, 'TRIGGER')
           OR pg_catalog.has_table_privilege(runtime_oid, object_oid, 'REFERENCES') THEN
            RAISE EXCEPTION 'Runtime role has excessive privileges on %.%', object_schema, object_name;
        END IF;
    END LOOP;
    FOREACH privilege_name IN ARRAY ARRAY['SELECT', 'INSERT', 'UPDATE', 'DELETE'] LOOP
        IF pg_catalog.has_table_privilege(
                runtime_oid, format('%I.flyway_schema_history', app_schema), privilege_name) THEN
            RAISE EXCEPTION 'Runtime role has % on Flyway history', privilege_name;
        END IF;
    END LOOP;
    FOREACH object_name IN ARRAY ARRAY['product_identifiers', 'product_reserved_identifier_claims'] LOOP
        IF pg_catalog.has_table_privilege(runtime_oid, format('%I.%I', app_schema, object_name), 'INSERT')
           OR pg_catalog.has_table_privilege(runtime_oid, format('%I.%I', app_schema, object_name), 'UPDATE')
           OR pg_catalog.has_table_privilege(runtime_oid, format('%I.%I', app_schema, object_name), 'DELETE') THEN
            RAISE EXCEPTION 'Runtime role has write access to auxiliary table %', object_name;
        END IF;
    END LOOP;
    FOR object_name, privilege_name IN
        SELECT * FROM (VALUES
            ('products', 'DELETE'), ('turns', 'DELETE'),
            ('sales', 'UPDATE'), ('sales', 'DELETE'),
            ('sale_items', 'UPDATE'), ('sale_items', 'DELETE'),
            ('stock_movements', 'UPDATE'), ('stock_movements', 'DELETE')
        ) AS forbidden(table_name, privilege)
    LOOP
        IF pg_catalog.has_table_privilege(
                runtime_oid, format('%I.%I', app_schema, object_name), privilege_name) THEN
            RAISE EXCEPTION 'Runtime role has % on %', privilege_name, object_name;
        END IF;
    END LOOP;
    IF pg_catalog.has_function_privilege(runtime_oid, format('%I.sync_product_identifiers()', app_schema), 'EXECUTE')
       OR pg_catalog.has_function_privilege(runtime_oid, format('%I.sync_reserved_identifier_claims()', app_schema), 'EXECUTE') THEN
        RAISE EXCEPTION 'Runtime role can execute a privileged trigger function';
    END IF;
END;
$provision$;
