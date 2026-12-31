#!/usr/bin/env bash
# Retry the failed Gradle invocation only when Maven Central rate-limits a download.
set -uo pipefail
(( $# > 0 )) || exit 2
log="$(mktemp)" || exit 1
trap 'rm -f "$log"' EXIT
for attempt in 1 2 3; do
    "$@" 2>&1 | tee "$log"
    result=("${PIPESTATUS[@]}")
    if (( result[1] != 0 )); then exit "${result[1]}"; fi
    if (( result[0] == 0 || attempt == 3 )) ||
        ! grep -Eq 'https://repo\.maven\.apache\.org/maven2/.*Received status code 429([[:space:]]|$)' "$log"; then
        exit "${result[0]}"
    fi
    delay=$((attempt * 15 + RANDOM % 10))
    echo "::warning::Maven Central HTTP 429. Retrying Gradle in $delay seconds (attempt $((attempt + 1))/3)."
    sleep "$delay" || exit 1
done
