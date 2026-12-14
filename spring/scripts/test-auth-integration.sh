#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# 테스트 소유의 임시 PostgreSQL만 만들고 종료 시 삭제한다.
auth_test_container="$(docker run --detach --rm \
  --publish 127.0.0.1::5432 \
  --env POSTGRES_DB=oauth_test \
  --env POSTGRES_USER=oauth_test \
  --env POSTGRES_PASSWORD=local-test-only \
  "${AUTH_TEST_POSTGRES_IMAGE:-pgvector/pgvector:pg17}")"
trap 'docker rm --force "$auth_test_container" >/dev/null 2>&1 || true' EXIT

auth_test_ready=false
for ((attempt=0; attempt<30; attempt++)); do
  if docker exec "$auth_test_container" pg_isready --username oauth_test --dbname oauth_test >/dev/null 2>&1; then
    auth_test_ready=true
    break
  fi
  sleep 1
done
if [[ "$auth_test_ready" != true ]]; then
  echo '임시 PostgreSQL이 준비되지 않았습니다.' >&2
  exit 1
fi

auth_test_address="$(docker port "$auth_test_container" 5432/tcp)"
auth_test_port="${auth_test_address##*:}"
TEST_DATABASE_URL="jdbc:postgresql://127.0.0.1:${auth_test_port}/oauth_test" \
TEST_DATABASE_USERNAME=oauth_test \
TEST_DATABASE_PASSWORD=local-test-only \
  ./gradlew test integrationTest "$@"
