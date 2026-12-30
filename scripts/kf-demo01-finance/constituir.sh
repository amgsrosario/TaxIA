#!/usr/bin/env bash
# KF-DEMO-01 — constituição da autoridade financeira L6 (contentor dedicado, uma única vez).
# As palavras-passe são geradas para ficheiros do titular (modo 600) e nunca são mostradas.
# Não arranca nem altera nenhum outro contentor.
set -euo pipefail
NAME=kf-demo01-finance
PORT=15434
DIR="$HOME/.config/kf-demo01"
SQL="$(cd "$(dirname "$0")/../../src/main/resources/finance" && pwd)"
umask 077
mkdir -p "$DIR"
[ -f "$DIR/finance-super.env" ] || printf 'POSTGRES_PASSWORD=%s\n' "$(openssl rand -hex 24)" > "$DIR/finance-super.env"
[ -f "$DIR/finance-app.password" ] || openssl rand -hex 24 > "$DIR/finance-app.password"
if docker container inspect "$NAME" >/dev/null 2>&1; then
  echo "contentor $NAME já existe: constituição não repetida" >&2; exit 1
fi
docker run -d --name "$NAME" --restart no -p 127.0.0.1:$PORT:5432 \
  -v kf-demo01-finance:/var/lib/postgresql/data --env-file "$DIR/finance-super.env" \
  -e POSTGRES_DB=kf_demo01_finance postgres:16 >/dev/null
for i in $(seq 1 60); do
  docker exec "$NAME" pg_isready -U postgres -d kf_demo01_finance >/dev/null 2>&1 && break; sleep 1
done
sleep 2
{
  echo "CREATE ROLE kf_fin_owner NOLOGIN;"
  echo "CREATE ROLE kf_fin_app LOGIN PASSWORD :'app_pw' NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT;"
  echo "REVOKE ALL ON DATABASE kf_demo01_finance FROM PUBLIC;"
  echo "GRANT CONNECT ON DATABASE kf_demo01_finance TO kf_fin_app;"
  echo "GRANT CREATE ON DATABASE kf_demo01_finance TO kf_fin_owner;"
  echo "REVOKE CREATE ON SCHEMA public FROM PUBLIC;"
  echo "SET ROLE kf_fin_owner;"
  cat "$SQL/kf-demo-01-finance.sql"
  cat "$SQL/kf-demo-01-envelope.sql"
  echo "RESET ROLE;"
} | docker exec -i -e APP_PW="$(cat "$DIR/finance-app.password")" "$NAME" \
    sh -c 'psql -q -U postgres -d kf_demo01_finance -v ON_ERROR_STOP=1 -v app_pw="$APP_PW"'
echo "autoridade constituída: $NAME em 127.0.0.1:$PORT, base kf_demo01_finance, envelope KF-DEMO-01"
