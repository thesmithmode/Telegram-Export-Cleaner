#!/usr/bin/env bash
# Sourced by the production workflow after it holds the deploy lock.
candidate_compose() {
  docker compose --project-directory "$DEPLOY_ROOT" \
    -f "$DEPLOY_CANDIDATE/docker-compose.prod.yml" --env-file "$DEPLOY_CANDIDATE/.env" "$@"
}

previous_compose() {
  docker compose --project-directory "$DEPLOY_ROOT" \
    -f "$DEPLOY_PREVIOUS/docker-compose.prod.yml" --env-file "$DEPLOY_PREVIOUS/.env" "$@"
}

deployment_preflight() {
  local version
  local minimum=2.39.4
  chmod 700 "$DEPLOY_CANDIDATE" || return 1
  chmod 600 "$DEPLOY_CANDIDATE/.env" || return 1
  if ! version=$(docker compose version --short 2>/dev/null); then
    echo "FAIL: Docker Compose $minimum or newer is required" >&2
    return 1
  fi
  version=${version#v}
  # Ubuntu appends package metadata, e.g. +ds1-0ubuntu1~24.04.1.
  if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+([+][A-Za-z0-9.~-]+)?$ ]] ||
     [[ "$(printf '%s\n' "$minimum" "${version%%+*}" | sort -V | head -n 1)" != "$minimum" ]]; then
    echo "FAIL: Docker Compose $minimum or newer is required" >&2
    return 1
  fi

  DEPLOY_PREVIOUS=$DEPLOY_ROOT
  if [[ -L "$DEPLOY_ROOT/.production-current" ]]; then
    if ! DEPLOY_PREVIOUS=$(cd "$DEPLOY_ROOT/.production-current" && pwd -P); then
      echo "FAIL: previous release pointer is invalid" >&2
      return 1
    fi
  fi
  if ! candidate_compose config --quiet >/dev/null 2>&1; then
    echo "FAIL: candidate Compose configuration did not validate" >&2
    return 1
  fi
}

previous_image_matches() {
  local service=$1 running_id=$2 image expected_id
  image=$(previous_compose config --format json 2>/dev/null |
    python3 -c 'import json, sys; print(json.load(sys.stdin)["services"][sys.argv[1]]["image"])' \
      "$service" 2>/dev/null) || return 1
  [[ -n "$image" && "$image" != *$'\n'* ]] || return 1
  expected_id=$(docker image inspect --format='{{.Id}}' "$image" 2>/dev/null) || return 1
  [[ -n "$running_id" && "$expected_id" == "$running_id" ]]
}

# Compose supplies environment-backed secrets at start, not at create.
deployment_start_candidate_worker() {
  local expected=$1
  shift
  [[ "$expected" =~ ^[0-9a-f]{64}$ ]] || return 1
  [[ "$(docker inspect --format '{{.Id}}' telegram-export-worker)" == "$expected" ]] || return 1
  "$@" start python-worker || return 1
  [[ "$(docker inspect --format '{{.Id}}' telegram-export-worker)" == "$expected" ]]
}

deployment_promote() {
  # Rename a symlink atomically. The resolved Compose/env pair is never mixed
  # with files from another release, including if this process is interrupted.
  local pending
  pending=$(mktemp -d "$DEPLOY_ROOT/.production-promote.XXXXXX") || return 1
  if ! ln -s "$DEPLOY_CANDIDATE" "$pending/current" ||
     ! mv -Tf "$pending/current" "$DEPLOY_ROOT/.production-current"; then
    rm -f -- "$pending/current"
    rmdir -- "$pending"
    return 1
  fi
  rmdir -- "$pending" || true
}
