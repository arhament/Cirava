-- Run once on the hosted database as the owner role (cirava_migrator), after Terraform
-- created the cirava_app role and before the first migration:
--   psql "$NEON_OWNER_URL" -f infra/cloud/scripts/grant-app-role.sql
-- Same privileges as infra/local/postgres-init/01-roles.sql: the application role owns
-- nothing and can only read and write rows; the owner changes the schema.
GRANT CONNECT ON DATABASE cirava TO cirava_app;
GRANT USAGE ON SCHEMA public TO cirava_app;
ALTER DEFAULT PRIVILEGES FOR ROLE cirava_migrator IN SCHEMA public GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO cirava_app;
ALTER DEFAULT PRIVILEGES FOR ROLE cirava_migrator IN SCHEMA public GRANT USAGE, SELECT ON SEQUENCES TO cirava_app;
