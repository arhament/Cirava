# PostgreSQL 17 with PostGIS 3, for both amd64 and arm64 (2026-11-20).
#
# postgis/postgis publishes amd64 images only, and Oracle Cloud's Always Free machines are Ampere (arm64).
# The official postgres image already carries the PostgreSQL apt repository (apt.postgresql.org), which
# builds PostGIS for both, so this adds the extension packages and nothing else. The schema creates the
# extension itself (V001__baseline.sql: CREATE EXTENSION IF NOT EXISTS postgis).
FROM postgres:17-bookworm
RUN apt-get update \
 && apt-get install -y --no-install-recommends postgresql-17-postgis-3 \
 && rm -rf /var/lib/apt/lists/*
