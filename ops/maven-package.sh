#!/usr/bin/env bash
# Retry Central throttling after Maven's own retries, only before tests start.
set -euo pipefail
log=$(mktemp)
trap 'rm -f -- "$log"' EXIT
for delay in 0 15 45; do
    sleep "$delay"
    if mvn -B package "$@" 2>&1 | tee "$log"; then
        exit 0
    fi
    [[ ! -e target/surefire-reports ]] || exit 1
    grep -Eq '^\[ERROR\].*Could not transfer artifact .* from/to central .*status code: (429|502|503|504)\b' "$log" || exit 1
done
exit 1
