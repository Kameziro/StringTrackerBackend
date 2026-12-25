#!/bin/sh
# Rodado pelo GitHub Actions como usuário `deploy`, via SSH: a chave só pode executar
# este script (forced command em ~deploy/.ssh/authorized_keys). Mudanças no site do
# Nginx (deploy/nginx/) não são aplicadas aqui: recarregue o Nginx como root.
set -eu
cd /opt/padelmatch
git fetch -q origin main
git checkout -q -B main origin/main
compose="docker compose -f docker-compose.prod.yml"
$compose build
# O banco vem antes, com a API antiga no ar: se a migração falhar, o script para aqui e nada é trocado.
# (O `up` sozinho não serve: ele remove o container antigo da API antes de esperar a migração.)
$compose run --rm api-migrate
$compose run --rm --no-deps db-api-role
$compose up -d
docker image prune -f >/dev/null
