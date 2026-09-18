-- Least privilege from the first migration: the application role owns nothing and can
-- only read and write rows; the migrator (the database owner) changes the schema.
CREATE ROLE cirava_app LOGIN PASSWORD 'cirava-local-only';
GRANT CONNECT ON DATABASE cirava TO cirava_app;
GRANT USAGE ON SCHEMA public TO cirava_app;
ALTER DEFAULT PRIVILEGES FOR ROLE cirava_migrator IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO cirava_app;
ALTER DEFAULT PRIVILEGES FOR ROLE cirava_migrator IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO cirava_app;
