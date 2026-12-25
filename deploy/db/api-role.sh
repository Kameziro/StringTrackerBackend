#!/bin/sh
# Usuário restrito da API no Postgres. Roda a cada deploy (serviço db-api-role), depois das migrações, e é idempotente:
# cria o usuário se faltar, atualiza a senha com a do .env e libera as tabelas criadas pelas migrações.
set -eu

psql -v ON_ERROR_STOP=1 -q --single-transaction \
  -v api_user="$API_DB_USER" -v api_password="$API_DB_PASSWORD" -v db="$PGDATABASE" <<'SQL'
SELECT format('CREATE ROLE %I', :'api_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'api_user') \gexec

ALTER ROLE :"api_user" LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'api_password';

-- Por padrão qualquer usuário conecta em qualquer banco: fecha todos (inclusive o do Keycloak) e abre só o da API.
SELECT format('REVOKE ALL ON DATABASE %I FROM PUBLIC', datname) FROM pg_database WHERE datallowconn \gexec
GRANT CONNECT ON DATABASE :"db" TO :"api_user";

-- Só linhas: nada de criar, alterar, truncar ou apagar tabelas.
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO :"api_user";
REVOKE ALL ON ALL TABLES IN SCHEMA public FROM :"api_user";
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO :"api_user";
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO :"api_user";
REVOKE ALL ON flyway_schema_history FROM :"api_user";
SQL

echo "Usuário $API_DB_USER pronto."
