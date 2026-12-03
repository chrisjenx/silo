#!/usr/bin/env bash
# Memory gate: boot a Silo jar with a 256 MiB heap and push 500 MiB entries
# through PUT + GET (bench/k6/large-artifact.js). Any whole-body buffering on
# either path OOMs the server (-XX:+ExitOnOutOfMemoryError), the k6 checks fail,
# and this script exits non-zero. Pass/fail only, not a latency comparison.
#
# Usage: bench/run-large-artifact.sh <jar> [iterations]
#
# Boot mirrors bench/run-k6.sh (throwaway CI user, fresh /dev/shm root,
# reserves disabled for the small tmpfs).
set -euo pipefail

JAR="$1"
ITERATIONS="${2:-5}"

DATA="$(mktemp -d -p /dev/shm)"
USERS="$DATA/ci-users.conf"
# bcrypt hash of "silo-ci-secret"; an ephemeral CI credential.
cat > "$USERS" <<'USERS_CONF'
silo {
  users = [
    {
      username = "ci"
      password-hash = "$2a$10$y3XGw7R720reVhD91l/yYuJbMcIBd4NsFhYPErAUy91jC3P14Si3W"
      roles = ["read", "write"]
    }
  ]
}
USERS_CONF

SILO_PORT=8080 SILO_STORAGE_ROOT="$DATA" \
  java -Xmx256m -XX:+ExitOnOutOfMemoryError \
    -Dsilo.auth.users-file="$USERS" \
    -Dsilo.storage.reserved-free-bytes=0 \
    -Dsilo.storage.reserved-free-inodes=0 \
    -jar "$JAR" &
SILO_PID=$!
trap 'kill "$SILO_PID" 2>/dev/null || true; wait "$SILO_PID" 2>/dev/null || true; rm -rf "$DATA"' EXIT

for _ in $(seq 1 30); do
  if curl -fsS http://127.0.0.1:8080/health >/dev/null 2>&1; then break; fi
  sleep 1
done
curl -fsS http://127.0.0.1:8080/health

k6 run \
  -e BASE_URL=http://127.0.0.1:8080 \
  -e AUTH='ci:silo-ci-secret' \
  -e ITERATIONS="$ITERATIONS" \
  bench/k6/large-artifact.js

# k6 passing is not enough: an OOM late in the run could race the last check.
if ! kill -0 "$SILO_PID" 2>/dev/null; then
  echo "::error::server exited during the large-artifact run (likely OutOfMemoryError: a body was buffered in heap)"
  exit 1
fi
echo "large-artifact memory gate passed (${ITERATIONS} x 500 MiB PUT+GET under -Xmx256m)"
