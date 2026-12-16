#!/usr/bin/env bash
# Downloads every dependency the build takes from Maven Central (./gradlew resolveDependencies spotlessCheck: every
# configuration, the plugins, and Spotless's formatter), so the steps after it build from Gradle's cache. Central now
# and then refuses a runner (429 Too Many Requests): a download that failed is tried again on the same host, up to four
# tries 30, 60 and 120 s apart, each into a log whose server answers are shown; any other failure fails at once. Never another
# Central hostname or a mirror (#12). CI and the release workflow run it; scripts/gradle-fetch-test.sh tests it.
#
#   scripts/gradle-fetch.sh [extra Gradle arguments]
#
# GRADLE_FETCH_TRIES, GRADLE_FETCH_FIRST_WAIT (seconds) and GRADLE_FETCH_GRADLEW (the Gradle to run) are for the test.
set -uo pipefail

cd "$(dirname "$0")/.."
tries=${GRADLE_FETCH_TRIES:-4}
wait=${GRADLE_FETCH_FIRST_WAIT:-30}
gradlew=${GRADLE_FETCH_GRADLEW:-./gradlew}
# What Gradle logs when a download fails, and nothing else does: only such a failure is tried again. A failure's
# other lines (a refused or timed-out connection) are shown with them. Words alone (forbidden, timed out) would match a
# line of source in Spotless's diff of a file to format, which isn't a download's failure. A plugin that couldn't be
# fetched fails as "not found", its server's answer only in --info's "Failed to get resource" line.
download="could not (get|head) '|received status code [0-9]+ from server|failed to get resource: (get|head)\\."
network="$download|retry-after|too many requests|connection refused|timed out|connection reset|forbidden"
log=$(mktemp "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/gradle-fetch.XXXXXX")
trap 'rm -f "$log"' EXIT

for attempt in $(seq 1 "$tries"); do
    if "$gradlew" --no-daemon --info "$@" resolveDependencies spotlessCheck > "$log" 2>&1; then
        grep -E '^(> Task |BUILD )|: [0-9]+ files$' "$log" || true
        echo "Fetched on try $attempt"
        exit 0
    fi
    if ! grep -Eqi "$download" "$log"; then
        # Not a download that failed (a file Spotless would format, say): another try can't change it.
        tail -40 "$log"
        echo "::error::Gradle failed, and not for a download: see above"
        exit 1
    fi
    echo "::group::Try $attempt: what the servers answered"
    grep -Ei "$network" "$log" | sort | uniq -c | head -50
    tail -40 "$log"
    echo "::endgroup::"
    if [ "$attempt" -lt "$tries" ]; then
        echo "Try $attempt failed; trying again in $wait s"
        sleep "$wait"
        wait=$((wait * 2))
    fi
done
echo "::error::Gradle couldn't fetch the build's dependencies in $tries tries"
exit 1
