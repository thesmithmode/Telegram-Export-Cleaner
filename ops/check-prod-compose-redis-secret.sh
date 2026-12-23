#!/usr/bin/env bash
# Renders docker-compose.prod.yml with a dummy REDIS_PASSWORD and checks
# that the secret is absent from the redis command and healthcheck, and that
# application containers receive credential files instead of environment vars.
# The real .env is neither read nor printed.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
COMPOSE_FILE="$ROOT/docker-compose.prod.yml"
DUMMY_PASSWORD="DUMMY_REDIS_PW"

if docker compose version >/dev/null 2>&1; then
  compose() { docker compose "$@"; }
elif command -v docker-compose >/dev/null 2>&1; then
  compose() { docker-compose "$@"; }
else
  echo "docker compose is required to render ${COMPOSE_FILE}" >&2
  exit 1
fi

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

# Only vars marked :? are required. --env-file replaces the project .env so a
# local secret file cannot leak into this render.
cat >"$tmp/env" <<EOF
IMAGE_TAG=ci
REDIS_PASSWORD=${DUMMY_PASSWORD}
JAVA_API_KEY=DUMMY_JAVA_KEY
TELEGRAM_BOT_TOKEN=DUMMY_BOT_TOKEN
TELEGRAM_API_ID=12345
TELEGRAM_API_HASH=DUMMY_TELEGRAM_HASH
TELEGRAM_SESSION_STRING=DUMMY_SESSION_STRING
TELEGRAM_FALLBACK_API_ID=
TELEGRAM_FALLBACK_API_HASH=
TELEGRAM_FALLBACK_SESSION_STRING=
RECAP_STARS_CONFIG=
RECAP_OPENAI_API_KEY=
AI_MASTER_KEY=
AI_PREVIOUS_MASTER_KEY=
EOF

compose -f "$COMPOSE_FILE" --env-file "$tmp/env" --project-directory "$ROOT" config --format json >"$tmp/rendered.json"

python3 - "$tmp/rendered.json" "$DUMMY_PASSWORD" <<'PYCHECK'
import json
import sys

path, dummy = sys.argv[1], sys.argv[2]
with open(path, encoding="utf-8") as fh:
    doc = json.load(fh)

redis = doc["services"]["redis"]
command = redis.get("command")
health = redis.get("healthcheck") or {}
test = health.get("test")
blob = json.dumps({"command": command, "healthcheck_test": test}, ensure_ascii=False)

if dummy in blob:
    sys.stderr.write("redis command/healthcheck still contains the dummy password\n")
    sys.stderr.write(blob + "\n")
    sys.exit(1)

command_text = command if isinstance(command, str) else " ".join(command or [])
test_text = test if isinstance(test, str) else " ".join(test or [])

if not all(token in command_text for token in ("sha256sum", "--aclfile", "/run/secrets/REDIS_PASSWORD")):
    sys.stderr.write("redis command no longer builds a hashed ACL from the mounted secret\n")
    sys.stderr.write(command_text + "\n")
    sys.exit(1)

if "docker-entrypoint.sh" not in command_text:
    sys.stderr.write("redis command does not re-exec the image entrypoint\n")
    sys.stderr.write(command_text + "\n")
    sys.exit(1)

if "--maxmemory 256mb" not in command_text or "--maxmemory-policy noeviction" not in command_text:
    sys.stderr.write("Redis queue memory limit/noeviction policy is missing\n")
    sys.stderr.write(command_text + "\n")
    sys.exit(1)

if "-a" in test_text.split() or dummy in test_text:
    sys.stderr.write("redis healthcheck exposes password in argv\n")
    sys.stderr.write(test_text + "\n")
    sys.exit(1)

if "redis-cli" not in test_text or "ping" not in test_text or "/run/secrets/REDIS_PASSWORD" not in test_text:
    sys.stderr.write("redis healthcheck does not authenticate from the mounted secret\n")
    sys.stderr.write(test_text + "\n")
    sys.exit(1)

env = redis.get("environment") or {}
if isinstance(env, list):
    env_map = {}
    for item in env:
        key, _, value = item.partition("=")
        env_map[key] = value
else:
    env_map = env

if "REDIS_PASSWORD" in env_map or "REDISCLI_AUTH" in env_map:
    sys.stderr.write("Redis server still exposes password through container environment\n")
    sys.exit(1)

redis_secrets = {item.get("target"): item for item in redis.get("secrets", [])}
redis_password = redis_secrets.get("REDIS_PASSWORD")
if not redis_password:
    sys.stderr.write("Redis server lacks its mounted password secret\n")
    sys.exit(1)
if (redis_password.get("mode") != "0400" or redis_password.get("uid") != "0"
        or redis_password.get("gid") != "0"):
    sys.stderr.write("Redis password secret must be root-readable during entrypoint startup\n")
    sys.exit(1)
tmpfs = redis.get("tmpfs") or []
if not any(str(entry).startswith("/run/redis:") for entry in tmpfs):
    sys.stderr.write("Redis secret-backed config must be written under tmpfs\n")
    sys.exit(1)

for service_name, expected_secrets in {
    "java-bot": {"JAVA_API_KEY", "TELEGRAM_BOT_TOKEN", "REDIS_PASSWORD", "RECAP_STARS_CONFIG", "RECAP_OPENAI_API_KEY", "AI_MASTER_KEY", "AI_PREVIOUS_MASTER_KEY"},
    "python-worker": {
        "JAVA_API_KEY", "TELEGRAM_BOT_TOKEN", "REDIS_PASSWORD",
        "TELEGRAM_API_ID", "TELEGRAM_API_HASH", "TELEGRAM_SESSION_STRING",
        "TELEGRAM_FALLBACK_API_ID", "TELEGRAM_FALLBACK_API_HASH", "TELEGRAM_FALLBACK_SESSION_STRING",
    },
}.items():
    service = doc["services"][service_name]
    environment = service.get("environment") or {}
    if isinstance(environment, list):
        service_env = dict(item.split("=", 1) if "=" in item else (item, "")
                           for item in environment)
    else:
        service_env = environment
    exposed = expected_secrets.intersection(service_env)
    if exposed:
        sys.stderr.write(f"{service_name} exposes secret env keys: {sorted(exposed)}\n")
        sys.exit(1)
    mounted = {item.get("target"): item for item in service.get("secrets", [])}
    missing = expected_secrets.difference(mounted)
    if missing:
        sys.stderr.write(f"{service_name} lacks mounted secrets: {sorted(missing)}\n")
        sys.exit(1)
    if dummy in json.dumps(service, ensure_ascii=False):
        sys.stderr.write(f"{service_name} rendered a secret value into its configuration\n")
        sys.exit(1)
    for target in expected_secrets:
        mount = mounted[target]
        if mount.get("mode") != "0400":
            sys.stderr.write(f"{service_name}:{target} must use mode 0400\n")
            sys.exit(1)
        expected_uid, expected_gid = ("100", "101") if service_name == "java-bot" else ("999", "999")
        if mount.get("uid") != expected_uid or mount.get("gid") != expected_gid:
            sys.stderr.write(f"{service_name}:{target} is not readable by its service user\n")
            sys.exit(1)
    if service.get("read_only"):
        sys.stderr.write(f"{service_name} read_only conflicts with environment-backed secrets\n")
        sys.exit(1)
    if "no-new-privileges:true" not in service.get("security_opt", []):
        sys.stderr.write(f"{service_name} lost no-new-privileges\n")
        sys.exit(1)
    if service.get("cap_drop") != ["ALL"]:
        sys.stderr.write(f"{service_name} lost capability dropping\n")
        sys.exit(1)

print("ok: Redis and app secret wiring rendered without credential env exposure")
PYCHECK
