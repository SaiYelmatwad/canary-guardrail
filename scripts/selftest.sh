#!/usr/bin/env bash
# Needs JDK 21, Docker and curl. Starts a throwaway Postgres and runs tests/SelfTest.java.
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p build/test
JAR=build/postgresql.jar
[ -f "$JAR" ] || curl -fsSL -o "$JAR" https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.7/postgresql-42.7.7.jar
if [ -z "${DB_URL:-}" ]; then
  docker run -d --rm --name guard-selftest -e POSTGRES_PASSWORD=guard -p 127.0.0.1:55432:5432 postgres:16 >/dev/null
  trap 'docker stop guard-selftest >/dev/null' EXIT
  until docker exec guard-selftest pg_isready -h 127.0.0.1 -U postgres >/dev/null 2>&1; do sleep 1; done
  DB_URL=jdbc:postgresql://127.0.0.1:55432/postgres
fi
javac -cp "$JAR" -d build/test core/src/main/java/guard/core/*.java app/src/main/java/guard/app/OrderService.java tests/SelfTest.java
cp app/src/main/resources/schema.sql build/test/
java -cp "build/test:$JAR" SelfTest "$DB_URL" "${DB_USER:-postgres}" "${DB_PASSWORD:-guard}"
