#!/usr/bin/env bash
# Retry Central throttling after Maven's own retries, only before tests start.
set -euo pipefail
maven_is_transient_central_error() {
    grep -Eq '^\[ERROR\].*Could not transfer artifact .* from/to central .*(status code: |HTTP Status: )(429|502|503|504)\b' "$1"
}

maven_package() {
log=$(mktemp)
trap 'rm -f -- "$log"' EXIT
for delay in 0 15 45; do
    sleep "$delay"
    if mvn -B package "$@" 2>&1 | tee "$log"; then
        for option in "$@"; do
            case "$option" in
                -DskipTests|-DskipTests=true|-Dmaven.test.skip|-Dmaven.test.skip=true) exit 0 ;;
            esac
        done
        python3 "$(dirname "${BASH_SOURCE[0]}")/check-java-tests.py" translations
        exit 0
    fi
    [[ ! -e target/surefire-reports ]] || exit 1
    maven_is_transient_central_error "$log" || exit 1
done
exit 1
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
    maven_package "$@"
fi
