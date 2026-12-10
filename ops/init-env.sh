#!/usr/bin/env bash
set -euo pipefail

# Generate a strong cryptographically random .env file if not already present.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ENV_FILE="$ROOT_DIR/.env"

if [[ -f "$ENV_FILE" ]]; then
  echo ".env already exists at $ENV_FILE (skipping overwrite)."
  exit 0
fi

gen_hex() { openssl rand -hex "$1"; }
gen_b64_32() { openssl rand -base64 32; }

cat > "$ENV_FILE" <<EOF
MYSQL_DB=scenic_ticketing
MYSQL_USER=ticketing_app
MYSQL_PASSWORD=$(gen_hex 18)
MYSQL_ROOT_PASSWORD=$(gen_hex 20)
REDIS_PASSWORD=$(gen_hex 18)
RABBITMQ_USER=ticketing
RABBITMQ_PASSWORD=$(gen_hex 18)
JWT_SECRET=$(gen_hex 32)
DATA_ENCRYPTION_KEY=$(gen_b64_32)
PAYMENT_WEBHOOK_SECRET=$(gen_hex 24)
ADMIN_BOOTSTRAP_USERNAME=admin
ADMIN_BOOTSTRAP_PASSWORD=Adm!$(gen_hex 10)
EOF

chmod 600 "$ENV_FILE"
echo "Generated strong runtime secrets in $ENV_FILE"
