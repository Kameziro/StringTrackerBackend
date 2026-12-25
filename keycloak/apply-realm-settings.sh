#!/bin/bash
# Aplica no realm já existente a proteção contra força bruta. O --import-realm só vale na primeira subida: depois
# dela, mudar o JSON do realm não muda nada em produção. Roda a cada deploy (serviço keycloak-config) e é idempotente.
# Mantenha os valores iguais aos de realm-stringtracker.prod.json.
set -u
kcadm=/opt/keycloak/bin/kcadm.sh

for _ in $(seq 60); do
  # A senha vai pela variável KC_CLI_PASSWORD, que o kcadm lê sozinho.
  if "$kcadm" config credentials --server "$KEYCLOAK_URL" --realm master --user "$KEYCLOAK_ADMIN" >/dev/null 2>&1; then
    "$kcadm" update realms/stringtracker \
      -s bruteForceProtected=true \
      -s permanentLockout=false \
      -s failureFactor=10 \
      -s waitIncrementSeconds=60 \
      -s maxFailureWaitSeconds=900 \
      -s maxDeltaTimeSeconds=43200 || exit 1
    echo "Proteção contra força bruta aplicada no realm stringtracker."
    exit 0
  fi
  sleep 5
done
echo "Keycloak não respondeu ou recusou o admin: proteção contra força bruta NÃO aplicada." >&2
exit 1
