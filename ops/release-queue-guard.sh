#!/usr/bin/env bash
# Stop only the old Python worker, and only while Redis cannot grant new claims.
# Keep Java available for live worker /api/convert calls throughout the drain.
set -euo pipefail

DRAIN_TIMEOUT_SECONDS=${DRAIN_TIMEOUT_SECONDS:-25}
[[ "$DRAIN_TIMEOUT_SECONDS" =~ ^([0-9]|[1-5][0-9]|60)$ ]] || {
  echo "release-queue-guard: drain timeout must be 0..60 seconds" >&2
  exit 2
}

log() { printf '%s\n' "release-queue-guard: $*" >&2; }

# Read the mounted password within Redis. Older Compose releases used
# REDISCLI_AUTH in the container environment, which redis-cli still honors.
redis() {
  timeout 3s docker exec telegram-export-redis sh -c '
    set -e
    if [ -r /run/secrets/REDIS_PASSWORD ]; then
      REDISCLI_AUTH=$(cat /run/secrets/REDIS_PASSWORD)
      export REDISCLI_AUTH
    fi
    exec redis-cli -e --raw "$@"
  ' sh "$@" 2>/dev/null
}

# Inspect only waiting jobs. Never log payloads, change TTLs or pause intake.
if [[ ${1:-} == --cache-ttl ]]; then
  redis EVAL_RO '
local ttl = 3600
local function limit(key)
    ttl = math.min(ttl, math.max(0, redis.call("TTL", key)))
end
for i,queue in ipairs(KEYS) do
    if redis.call("LLEN", queue) > 1024 then return 0 end
    for _,payload in ipairs(redis.call("LRANGE", queue, 0, -1)) do
        local job = cjson.decode(payload)
        local id = job.task_id
        limit("job_json:" .. id)
        limit("job_queue:" .. id)
        if i < 3 then
            limit("active_export:" .. job.user_id)
        else
            limit("subscription:accepted:" .. id)
        end
    end
end
return ttl
' 3 telegram_export telegram_export_express telegram_export_subscription
  exit
fi

snapshot() {
  local result
  result=$(redis EVAL_RO '
local current = string.match(redis.call("INFO", "server"), "run_id:([0-9a-f]+)")
if not current or current ~= ARGV[1] then return "unknown" end
-- A verified never-started recovery worker cannot drain waiting jobs.
-- Keep them in Redis. Processing lists and ownership markers must still be empty.
local first = ARGV[2] == "created" and 4 or 1
for i=first,6 do
    if redis.call("LLEN", KEYS[i]) > 0 then return "busy" end
end
if redis.call("SCARD", KEYS[7]) > 0 then return "busy" end
local legacy_review_cache = {}
local function legacy_review_contains(id)
    -- Older workers moved ambiguous payloads to a review list without clearing
    -- staging metadata. Accept those stale markers only when the exact payload
    -- is still in the corresponding review queue. Never hide a live send claim.
    if legacy_review_cache[id] ~= nil then return legacy_review_cache[id] end
    local function reject()
        legacy_review_cache[id] = false
        return false
    end
    if redis.call("EXISTS", "job:sending:" .. id) > 0 then return reject() end
    local raw = redis.call("GET", "staging:meta:" .. id)
    if not raw then return reject() end
    local valid, meta = pcall(cjson.decode, raw)
    if not valid or type(meta) ~= "table"
        or type(meta.queue) ~= "string" or type(meta.payload) ~= "string" then
        return reject()
    end
    local payload_ok, payload = pcall(cjson.decode, meta.payload)
    if not payload_ok or type(payload) ~= "table" or payload.task_id ~= id then
        return reject()
    end
    local review_queue
    if meta.queue ~= KEYS[4] and meta.queue ~= KEYS[5]
        and meta.queue ~= KEYS[6] then return reject() end
    -- Recovery stores all ambiguous lanes in the shared review queue. Bound
    -- exact membership checks so an unbounded manual-review backlog fails
    -- closed instead of extending the release fence indefinitely.
    review_queue = KEYS[8]
    if redis.call("LLEN", review_queue) > 1024 then return reject() end
    local found = redis.pcall("LPOS", review_queue, meta.payload)
    if type(found) == "table" and found.err then return reject() end
    legacy_review_cache[id] = found ~= false and found ~= nil
    return legacy_review_cache[id]
end
-- The processing lists and staging set cover a BLMOVE not yet
-- acknowledged by the worker. Check orphaned send/ownership markers too, with
-- a strict ceiling: cursor not completed within this cap means unknown.
if redis.call("DBSIZE") > 8192 then return "unknown" end
local cursor = "0"
for i=1,40 do
    local page = redis.call("SCAN", cursor, "COUNT", 256)
    for _, key in ipairs(page[2]) do
        if key:match("^job:sending:") then
            return "busy"
        end
        local id = key:match("^staging:meta:(.+)$")
            or key:match("^job:processing:(.+)$")
            or key:match("^job:delivery%-started:(.+)$")
        if id and not legacy_review_contains(id) then return "busy" end
    end
    cursor = page[1]
    if cursor == "0" then return "idle" end
end
return "unknown"
' 8 telegram_export telegram_export_express telegram_export_subscription \
    telegram_export_processing telegram_export_express_processing \
    telegram_export_subscription_processing staging:jobs \
    telegram_export_recovery_review "$redis_id" "$worker_state") || {
    log "Redis snapshot failed (connection, authentication, ACL, or invalid queue type)"
    return 1
  }
  case "$result" in
    idle|busy) printf '%s\n' "$result" ;;
    *) log "Redis state could not be verified within the snapshot bounds"; return 1 ;;
  esac
}

# Query succeeded + all three absent is distinct from a Docker daemon error
# or an incomplete stack. Match exact names from docker-compose.prod.yml.
if ! containers=$(timeout 3s docker ps -a --no-trunc --format '{{.Names}} {{.ID}}'); then
  log "cannot inspect the current deployment"
  exit 1
fi
lookup() { awk -v name="$1" '$1 == name {print $2}' <<<"$containers"; }

java=$(lookup telegram-export-java-bot)
worker=$(lookup telegram-export-worker)
redis_container=$(lookup telegram-export-redis)
if [[ -z "$java$worker$redis_container" ]]; then
  log "no prior application containers; first install needs no drain"
  exit 0
fi
if [[ -z "$java" || -z "$worker" || -z "$redis_container" ]]; then
  log "incomplete prior stack; refusing rollout without changing services"
  exit 1
fi

# Inspect the live attachments rather than guessing a Compose network name.
# The same project has had installations with different network names and
# the worker may be dual-stack. Prove a direct shared network before stopping.
if ! worker_state=$(timeout 3s docker inspect --format '{{.State.Status}}' "$worker"); then
  log "cannot inspect the previous worker"
  exit 1
fi
was_running=0
worker_addresses=
if [[ -n ${CACHE_RECOVERY_WORKER:-} ]]; then
  [[ $worker == "$CACHE_RECOVERY_WORKER" && $worker =~ ^[0-9a-f]{64}$ && $worker_state == created ]] ||
    { log "cache recovery worker changed"; exit 1; }
fi
case "$worker_state" in
  running)
    was_running=1
    network_format='{{range .NetworkSettings.Networks}}{{printf "%s|%s|%s\n" .NetworkID .IPAddress .GlobalIPv6Address}}{{end}}'
    if ! worker_networks=$(timeout 3s docker inspect --format "$network_format" "$worker") ||
       ! redis_networks=$(timeout 3s docker inspect --format "$network_format" "$redis_container"); then
      log "could not inspect the live worker and Redis network attachments"
      exit 1
    fi
    if ! worker_addresses=$(python3 - "$worker_networks" "$redis_networks" <<'PYADDR'
import sys
from ipaddress import ip_address

def addresses(raw):
    result = {}
    for entry in raw.splitlines():
        network, ipv4, ipv6 = entry.split("|")
        if not network or network in result:
            raise ValueError
        result[network] = set()
        for version, ip in ((4, ipv4), (6, ipv6)):
            # Docker versions backed by Go netip.Addr print this exact sentinel
            # for a missing IPv4/IPv6 address instead of an empty string.
            if ip in ("", "invalid IP"):
                continue
            parsed = ip_address(ip)
            if parsed.version != version:
                raise ValueError
            result[network].add(parsed)
    return result

try:
    worker, redis = map(addresses, sys.argv[1:])
    if not any({ip.version for ip in worker[net]} & {ip.version for ip in redis[net]}
               for net in worker.keys() & redis.keys()):
        raise ValueError
    print(" ".join(sorted(str(ip) for ips in worker.values() for ip in ips)))
except ValueError:
    sys.exit(1)
PYADDR
    ); then
      log "no verified shared worker/Redis network with usable addresses; refusing rollout"
      exit 1
    fi
    ;;
  created)
    [[ -n ${CACHE_RECOVERY_WORKER:-} ]] || { log "unknown unstarted worker"; exit 1; }
    ;;
  exited) ;;
  *) log "previous worker is not running or cleanly stopped; refusing rollout"; exit 1 ;;
esac

if ! info=$(redis INFO server); then
  log "cannot verify the live Redis server"
  exit 1
fi
redis_id=$(sed -n 's/^run_id:\([0-9a-f]*\)\r\{0,1\}$/\1/p' <<<"$info")
if [[ ! "$redis_id" =~ ^[0-9a-f]{40}$ ]]; then
  log "cannot verify the live Redis server identity"
  exit 1
fi

deadline=$((SECONDS + DRAIN_TIMEOUT_SECONDS))
while :; do
  state=$(snapshot) || exit 1
  if [[ "$state" == idle ]]; then break; fi
  if (( SECONDS >= deadline )); then
    log "queue is busy or requires delivery review; existing services left running"
    exit 1
  fi
  sleep 1
done

fence=0
stop_attempted=0
safe_to_restart=0
restore_on_error() {
  local status=$?
  trap - EXIT
  if (( fence )); then
    if [[ $(redis CLIENT UNPAUSE) != OK ]]; then
      log "could not unpause Redis; the write fence has a 20-second expiry"
    fi
  fi
  if (( status != 0 && stop_attempted && was_running )); then
    if (( safe_to_restart )); then
      if ! timeout 5s docker start "$worker" >/dev/null; then
        log "could not restart the exact previous worker"
      fi
    else
      log "worker stop/ownership could not be verified; refusing to auto-restart or replay work"
    fi
  fi
  exit "$status"
}
trap restore_on_error EXIT
trap 'exit 143' TERM
trap 'exit 130' INT
trap 'exit 129' HUP

# Redis WRITE mode defers both producers' writes and BLMOVE while allowing
# EVAL_RO verification. Recheck after the fence in case a producer/claim raced
# the first probe. A lease is preferable to leaving a stopped Java on SSH loss.
fence_start=$SECONDS
if [[ $(redis CLIENT PAUSE 20000 WRITE) != OK ]]; then
  log "could not acquire the temporary Redis write fence; refusing rollout"
  exit 1
fi
fence=1
if [[ $(snapshot) != idle ]]; then
  log "work appeared before the release fence; existing services left running"
  exit 1
fi

# Budget stop and post-stop verification inside the 20-second fence. Do not
# stop if acquisition/verification already consumed most of its safety margin.
if (( SECONDS - fence_start > 6 )); then
  log "not enough Redis fence time to stop the worker safely"
  exit 1
fi
if [[ $worker_state == created ]]; then
  status=$(timeout 3s docker inspect --format '{{.State.Status}} {{.State.StartedAt}}' "$worker")
  [[ $status == 'created 0001-01-01T00:00:00Z' ]] || { log "worker may have started"; exit 1; }
else
  stop_attempted=1
  if ! timeout 10s docker stop --time 6 "$worker" >/dev/null; then
    log "could not confirm worker stopped"
    exit 1
  fi
fi
if [[ -n "$worker_addresses" ]]; then
  if ! clients=$(redis CLIENT LIST TYPE NORMAL); then
    log "could not verify that the previous worker disconnected from Redis"
    exit 1
  fi
  # Treat unknown client metadata as an error, never as proof of disconnect.
  if python3 -c '
import sys
from ipaddress import ip_address

def normalized(host):
    address = ip_address(host)
    return getattr(address, "ipv4_mapped", None) or address

try:
    previous = {normalized(host) for host in sys.argv[1].split()}
    for line in sys.stdin:
        if not line.strip():
            continue
        endpoint = next(field[5:] for field in line.split() if field.startswith("addr="))
        host, port = endpoint.rsplit(":", 1)
        if not port.isdecimal():
            raise ValueError
        # The worker connects via TCP. Redis CLI can also be connected over its
        # own Unix socket (address /path:0 in CLIENT LIST).
        if host.startswith("/") and port == "0":
            continue
        if normalized(host.strip("[]")) in previous:
            sys.exit(3)
except (ValueError, StopIteration):
    sys.exit(2)
' "$worker_addresses" <<<"$clients"; then
    :
  else
    client_check=$?
    if (( client_check == 3 )); then
      log "a previous worker connection is still present; refusing replacement"
    else
      log "could not interpret the Redis client list; refusing replacement"
    fi
    exit 1
  fi
fi

if [[ $(snapshot) != idle ]] || (( SECONDS - fence_start >= 19 )); then
  log "could not verify queue ownership after worker stop; refusing rollout"
  exit 1
fi
safe_to_restart=1
if [[ $(redis CLIENT UNPAUSE) != OK ]]; then
  log "could not release the Redis write fence immediately; refusing rollout"
  exit 1
fi
fence=0
log "old worker stopped while queue ownership was empty; Java intake remains available"
# Stdout is the verified, unchanged container identity for the release's
# pre-Compose interruption handler; first install leaves it empty.
if (( was_running )); then printf '%s\n' "$worker"; fi
