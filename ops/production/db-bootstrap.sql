\set ON_ERROR_STOP on
\connect foil_prod
-- Run once over TLS as the RDS owner, using interactive password entry.
CREATE ROLE foil_migrator LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE;
CREATE ROLE foil_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE;
\password foil_migrator
\password foil_app
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT CONNECT ON DATABASE foil_prod TO foil_migrator, foil_app;
GRANT USAGE, CREATE ON SCHEMA public TO foil_migrator;
GRANT USAGE ON SCHEMA public TO foil_app;
GRANT foil_migrator TO CURRENT_USER;
ALTER DEFAULT PRIVILEGES FOR ROLE foil_migrator IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO foil_app;
ALTER DEFAULT PRIVILEGES FOR ROLE foil_migrator IN SCHEMA public
    GRANT USAGE,SELECT ON SEQUENCES TO foil_app;
REVOKE foil_migrator FROM CURRENT_USER;
