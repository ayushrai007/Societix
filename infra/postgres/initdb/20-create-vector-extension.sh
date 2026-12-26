#!/usr/bin/env bash
# Creates the pgvector extension used by the copilot knowledge index (V50, SOC-180).
#
# The PostgreSQL image runs this once, when it initialises an empty data directory, as
# POSTGRES_USER. vector is not a trusted extension, so only a superuser can create it; Flyway may
# run as a non-superuser deploy role, for which V50's CREATE EXTENSION IF NOT EXISTS then does
# nothing. Other environments create the extension the same way, before V50 runs.
set -euo pipefail

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE EXTENSION IF NOT EXISTS vector;
SQL
