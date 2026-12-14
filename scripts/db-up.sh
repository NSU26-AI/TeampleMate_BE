#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

if [[ ! -f spring/.env ]]; then
  echo '먼저 cp spring/.env.example spring/.env 실행 후 DB_PASSWORD를 설정해 주세요.' >&2
  exit 1
fi
# 직접 작성한 로컬 환경변수 파일. 공백·특수문자가 있는 값은 셸 규칙에 맞춰 감싼다.
set -a
source spring/.env
set +a
: "${DB_PASSWORD:?spring/.env에 DB_PASSWORD를 설정해 주세요}"
export DB_PORT="${DB_PORT:-5432}"
export DB_USERNAME="${DB_USERNAME:-teamplemate}"
export DB_URL="${DB_URL:-jdbc:postgresql://localhost:${DB_PORT}/teamplemate}"
if [[ "$DB_URL" != "jdbc:postgresql://localhost:${DB_PORT}/teamplemate" &&
      "$DB_URL" != "jdbc:postgresql://127.0.0.1:${DB_PORT}/teamplemate" ]]; then
  echo 'DB_URL이 로컬 Compose DB와 다릅니다. 외부 DB는 이 스크립트 대신 migrateDb 명령을 사용하세요.' >&2
  exit 1
fi

docker compose up -d --wait postgres
(cd spring && ./gradlew migrateDb "$@")
