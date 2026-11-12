#!/usr/bin/env bash
# Runs once, on first start of an empty PostgreSQL data volume (docker-entrypoint-initdb.d).
# Creates ONE database + ONE login role per business service. Each role owns only its own database and
# has no privileges on any other, which enforces "no cross-service database access" at the DB level.
# Schema (tables, Flyway migrations) is created by each service itself - NOT here.
set -euo pipefail
: "${GP_DB_PASSWORD:?GP_DB_PASSWORD must be set (see .env.example)}"

for svc in vehicle station grid allocation session metering incident; do
  psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<-EOSQL
    CREATE ROLE gp_${svc} LOGIN PASSWORD '${GP_DB_PASSWORD}';
    CREATE DATABASE ${svc}_db OWNER gp_${svc};
    REVOKE ALL ON DATABASE ${svc}_db FROM PUBLIC;
EOSQL
  echo "created ${svc}_db owned by gp_${svc}"
done
