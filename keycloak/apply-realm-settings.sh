#!/bin/bash
# Aplica no realm já existente a proteção contra força bruta e mantém o login de quem ainda não confirmou o e-mail
# (quem cuida da confirmação é a API). O --import-realm só vale na primeira subida: depois
# dela, mudar o JSON do realm não muda nada em produção. Roda a cada deploy (serviço keycloak-config) e é idempotente.
# Mantenha os valores iguais aos de realm-stringtracker.prod.json.
set -u
kcadm=/opt/keycloak/bin/kcadm.sh

for _ in $(seq 60); do
  # A senha vai pela variável KC_CLI_PASSWORD, que o kcadm lê sozinho.
  if "$kcadm" config credentials --server "$KEYCLOAK_URL" --realm master --user "$KEYCLOAK_ADMIN" >/dev/null 2>&1; then
    "$kcadm" update realms/stringtracker \
      -s verifyEmail=false \
      -s bruteForceProtected=true \
      -s permanentLockout=false \
      -s failureFactor=10 \
      -s waitIncrementSeconds=60 \
      -s maxFailureWaitSeconds=900 \
      -s maxDeltaTimeSeconds=43200 || exit 1
    echo "Configurações de login aplicadas no realm stringtracker."
    exit 0
  fi
  sleep 5
done
echo "Keycloak não respondeu ou recusou o admin: configurações de login NÃO aplicadas." >&2
exit 1
