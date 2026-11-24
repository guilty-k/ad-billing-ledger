#!/usr/bin/env bash
# .env.example을 바탕으로 임의의 값이 든 .env를 만든다. 이미 있으면 건드리지 않는다.
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ -f .env ]]; then
  exit 0
fi

db_password="$(openssl rand -hex 16)"
token_secret="$(openssl rand -hex 32)"
sed -e "s/^DB_PASSWORD=.*/DB_PASSWORD=${db_password}/" \
    -e "s/^ADLEDGER_CLICK_TOKEN_SECRET=.*/ADLEDGER_CLICK_TOKEN_SECRET=${token_secret}/" \
    .env.example > .env
echo ".env를 만들었다(임의 값, 커밋하지 않는다)."
