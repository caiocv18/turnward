#!/usr/bin/env bash
# Smoke test of the turnward-app image: runs both roles from it, against a throwaway Postgres.
#
# The containers run as in the README, with the same health check. No model is needed: the worker proves that it runs
# by recording the call that failed. Everything created here is named turnward-smoke-<pid> and is removed at the end.
#
# Usage: scripts/smoke-image.sh <image>
#
# Exit codes: 0 every check passed, 1 one failed (the logs of the containers follow it), 2 wrong usage.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: ${0##*/} <image, for example turnward-app>" >&2
  exit 2
fi
image="$1"
smoke="turnward-smoke-$$"
turns=''

finish() {
  local status=$? role
  if [[ "$status" -ne 0 ]]; then
    for role in postgres api worker; do
      echo "--- $role, last lines"
      docker logs --tail 40 "$smoke-$role" 2>&1 || true
    done >&2
  fi
  docker rm -fv "$smoke-api" "$smoke-worker" "$smoke-postgres" >/dev/null 2>&1 || true
  docker network rm "$smoke" >/dev/null 2>&1 || true
}
trap finish EXIT

# check <name> <command...>: the first failure ends the script
check() {
  local name="$1"
  shift
  if "$@"; then
    echo "ok    $name"
  else
    echo "FAIL  $name" >&2
    exit 1
  fi
}

# within <tries> <command...>: one try a second until the command succeeds
within() {
  local left="$1"
  shift
  until "$@"; do
    left=$((left - 1))
    [[ "$left" -gt 0 ]] || return 1
    sleep 1
  done
}

postgres_answers() { docker exec "$smoke-postgres" pg_isready -q -h 127.0.0.1 -U turnward -d turnward; }
health_is() { [[ "$(docker inspect -f '{{.State.Health.Status}}' "$smoke-api")" == "$1" ]]; }
unprivileged() { docker exec "$smoke-api" sh -c '[ "$(id -u)" -ne 0 ] && [ ! -w /app/app.jar ]'; }
starts_turn() { turn="$(alert | jq -er '.turns[0].turnId')"; }
worker_called_model() { curl -fsS "$turns/$turn/events" | jq -e 'any(.[]; .type == "LlmCallFailed")' >/dev/null; }

# 143 is SIGTERM. A process that did not get the signal is killed after 10 seconds, and that is 137
stops_on_sigterm() {
  docker stop "$smoke-$1" >/dev/null
  [[ "$(docker inspect -f '{{.State.ExitCode}}' "$smoke-$1")" == 143 ]]
}

alert() {
  curl -fsS -X POST "${turns%/turns}/webhooks/alertmanager" -H 'Content-Type: application/json' -d '{
    "version": "4", "status": "firing", "receiver": "turnward", "alerts": [{
      "status": "firing", "fingerprint": "smoke-1", "startsAt": "2026-12-28T12:00:00Z",
      "labels": {"alertname": "HighErrorRate", "severity": "critical", "service": "checkout-demo"},
      "annotations": {"summary": "5xx above 5% for 10 minutes"}}]}'
}

SPRING_DATASOURCE_PASSWORD="$(openssl rand -hex 24)"
POSTGRES_PASSWORD="$SPRING_DATASOURCE_PASSWORD"
export SPRING_DATASOURCE_PASSWORD POSTGRES_PASSWORD

# Also stops here when the image is not on this machine, before docker run looks for the name in Docker Hub
described="$(docker image inspect -f '{{.Os}}/{{.Architecture}}, {{.Size}} bytes' "$image")"
echo "image $image: $described"
docker network create "$smoke" >/dev/null
docker run -d --name "$smoke-postgres" --network "$smoke" --network-alias postgres \
  -e POSTGRES_DB=turnward -e POSTGRES_USER=turnward -e POSTGRES_PASSWORD \
  pgvector/pgvector:0.8.2-pg18 >/dev/null
check 'Postgres is up' within 60 postgres_answers

docker run -d --name "$smoke-api" --network "$smoke" -p 127.0.0.1::8080 \
  -e SPRING_PROFILES_ACTIVE=api -e SPRING_DATASOURCE_PASSWORD \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/turnward \
  --health-interval 2s \
  --health-cmd 'wget -qO- http://127.0.0.1:8080/turns/00000000-0000-0000-0000-000000000000/events 2>&1 | grep -q "HTTP/1.1 404"' \
  "$image" >/dev/null
check 'the api turns healthy' within 90 health_is healthy
check 'the process is not root and cannot rewrite the jar' unprivileged

turns="http://$(docker port "$smoke-api" 8080/tcp)/turns"
check 'an alert starts a turn' starts_turn
docker run -d --name "$smoke-worker" --network "$smoke" \
  -e SPRING_PROFILES_ACTIVE=worker -e SPRING_DATASOURCE_PASSWORD \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/turnward \
  -e SPRING_AI_OLLAMA_BASE_URL=http://ollama:11434 \
  "$image" >/dev/null
check 'the worker takes the turn to the model call' within 90 worker_called_model
check 'the worker stops on SIGTERM' stops_on_sigterm worker

docker stop "$smoke-postgres" >/dev/null
check 'without Postgres the api turns unhealthy' within 180 health_is unhealthy
docker start "$smoke-postgres" >/dev/null
check 'with Postgres back the api turns healthy' within 90 health_is healthy
check 'the api stops on SIGTERM' stops_on_sigterm api
echo 'all passed'
