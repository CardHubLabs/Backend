\set ON_ERROR_STOP on
\connect foil_review
-- Run once as the RDS owner using psql. No password appears in this script or in command history.
CREATE ROLE foil_app LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE;
\password foil_app
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE, CREATE ON SCHEMA public TO foil_app;
GRANT CONNECT ON DATABASE foil_review TO foil_app;
