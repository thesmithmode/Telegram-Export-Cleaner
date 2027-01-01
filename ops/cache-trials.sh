cache_trial_result() {
  local sandbox=$1 target=$2 output
  output=$(docker run "${CACHE_FLAGS[@]}" -i --mount "type=bind,src=$sandbox,dst=/data/cache" \
      "$CACHE_IMAGE" -B - "$CACHE_SHA" "$target" < "$DEPLOY_CANDIDATE/ops/cache-trial.py") || return 1
  python3 -c '
import json, math, sys
record = json.loads(sys.stdin.readlines()[-1])
print(json.dumps(record), file=sys.stderr)
print(math.ceil(record["migration"]), math.ceil(record["restore_seconds"]),
      record["before"] // 1048576, sep=":")' <<< "$output"
}

# The rehearsal mounts only a disposable sibling of the cache on the same filesystem.
cache_run_trials() (
  set -euo pipefail
  local target=$1 sandbox trial result measurements=
  sandbox=$(mktemp -d "$HOST_DATA_PATH/.cache-trial.XXXXXXXX")
  trap 'rmdir -- "$sandbox"' EXIT
  [[ $(stat -c %d "$sandbox") == "$(stat -c %d "$CACHE_VOLUME")" ]]
  if (( EUID == 0 )); then
    chown 999:999 "$sandbox"
  else
    sudo -n chown 999:999 "$sandbox"
  fi
  cache_container_flags
  for trial in 1 2 3; do
    echo "Cache rehearsal $trial/3 ($target MiB)" >&2
    result=$(cache_trial_result "$sandbox" "$target") || return 1
    measurements+=${measurements:+,}$result
  done
  printf '%s\n' "$measurements"
)

cache_measure_release() {
  local target measurements
  deployment_preflight
  deployment_cache_idle
  HOST_DATA_PATH=$(candidate_compose config --environment | sed -n 's/^HOST_DATA_PATH=//p')
  [[ $HOST_DATA_PATH == /* ]]
  deployment_check_data_mounts "$HOST_DATA_PATH"
  [[ -f $HOST_DATA_PATH/cache/messages.db ]] || return 0
  echo "$GH_TOKEN" | docker login ghcr.io -u "$GH_ACTOR" --password-stdin
  candidate_compose pull python-worker
  # The deploy step independently verifies the installed worker before cutover.
  PREV_WORKER_ID=
  cache_prepare
  case $CACHE_MODE in
    fresh|incremental) return 0 ;;
    legacy|pending) ;;
    *) return 1 ;;
  esac
  cache_measure_bytes
  target=$(( (CACHE_LIVE_BYTES * 11 + 10485759) / 10485760 ))
  if (( target < 16 )); then target=16; fi
  measurements=$(cache_run_trials "$target")
  printf '%s %s %s\n' "$CACHE_SHA" "$CACHE_IMAGE" "$measurements" > "$DEPLOY_CANDIDATE/.cache-trials"
}
