#!/bin/sh
set -eu

: "${PAYROUTE_APP_DB_PASSWORD:?PAYROUTE_APP_DB_PASSWORD must be set}"

psql --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
    --set=app_password="$PAYROUTE_APP_DB_PASSWORD" <<'SQL'
SELECT format('CREATE ROLE payroute_app LOGIN PASSWORD %L', :'app_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'payroute_app')
\gexec

ALTER ROLE payroute_app PASSWORD :'app_password';
GRANT CONNECT ON DATABASE payroute TO payroute_app;
GRANT USAGE ON SCHEMA public TO payroute_app;
SQL
