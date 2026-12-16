#!/usr/bin/env bash
# gradle-fetch.sh: a refused fetch is tried again and says what the server answered; one refused every time fails.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fail() { echo "FAILED: $*"; exit 1; }

# A Gradle refused by Central until its third run, as a runner is now and then.
cat > "$d/gradlew" <<STUB
#!/usr/bin/env bash
n=\$(( \$(cat "$d/runs" 2>/dev/null || echo 0) + 1 )); echo "\$n" > "$d/runs"
echo "\$*" > "$d/args"
if [ "\$n" -lt 3 ]; then
    echo "Could not GET 'https://repo.maven.apache.org/maven2/x.pom'. Received status code 429 from server: Too Many Requests"
    exit 1
fi
echo "> Task :resolveDependencies"; echo ":resolveDependencies: 42 files"; echo "BUILD SUCCESSFUL"
STUB
chmod +x "$d/gradlew"

out=$(GRADLE_FETCH_GRADLEW="$d/gradlew" GRADLE_FETCH_FIRST_WAIT=0 "$here/gradle-fetch.sh" -PextraArg) || fail "it failed: $out"
[ "$(cat "$d/runs")" = 3 ] || fail "it ran Gradle $(cat "$d/runs") times, not 3"
grep -q 'Fetched on try 3' <<<"$out" || fail "it didn't say which try fetched: $out"
grep -q 'status code 429' <<<"$out" || fail "it didn't show what the server answered: $out"
grep -q ':resolveDependencies: 42 files' <<<"$out" || fail "it didn't show the fetch: $out"
grep -q 'Try 1 failed; trying again in 0 s' <<<"$out" || fail "it didn't say it was trying again: $out"
grep -q -- '-PextraArg' "$d/args" || fail "it didn't pass its arguments to Gradle: $(cat "$d/args")"

# Refused every time: it gives up after its tries, saying so.
rm -f "$d/runs"
sed -i 's/-lt 3/-lt 1000/' "$d/gradlew"; rm -f "$d/runs"
if out=$(GRADLE_FETCH_GRADLEW="$d/gradlew" GRADLE_FETCH_FIRST_WAIT=1 GRADLE_FETCH_TRIES=3 "$here/gradle-fetch.sh"); then
    fail "it passed though every try was refused"
fi
[ "$(cat "$d/runs")" = 3 ] || fail "it ran Gradle $(cat "$d/runs") times, not 3"
grep -q 'Try 2 failed; trying again in 2 s' <<<"$out" || fail "it didn't double its wait: $out"
grep -q "couldn't fetch the build's dependencies in 3 tries" <<<"$out" || fail "it didn't say it gave up: $out"
# A connection that timed out is a download's failure too: tried again.
cat > "$d/gradlew" <<STUB
#!/usr/bin/env bash
n=\$(( \$(cat "$d/runs" 2>/dev/null || echo 0) + 1 )); echo "\$n" > "$d/runs"
if [ "\$n" -lt 2 ]; then
    echo "   > Could not GET 'https://repo.maven.apache.org/maven2/x.pom'."; echo "      > Read timed out"; exit 1
fi
echo "BUILD SUCCESSFUL"
STUB
rm -f "$d/runs"
out=$(GRADLE_FETCH_GRADLEW="$d/gradlew" GRADLE_FETCH_FIRST_WAIT=0 "$here/gradle-fetch.sh") || fail "it failed on a timeout: $out"
[ "$(cat "$d/runs")" = 2 ] || fail "it ran Gradle $(cat "$d/runs") times on a timeout, not 2"
grep -q 'Read timed out' <<<"$out" || fail "it didn't show the timeout: $out"

# A plugin refused: Gradle says only that the plugin wasn't found, and the server's answer is in --info's log alone
# (Gradle 9.1's wording). Tried again.
cat > "$d/gradlew" <<STUB
#!/usr/bin/env bash
n=\$(( \$(cat "$d/runs" 2>/dev/null || echo 0) + 1 )); echo "\$n" > "$d/runs"
if [ "\$n" -lt 2 ]; then
    echo "Failed to get resource: GET. [HTTP HTTP/1.1 503 Service Unavailable: https://plugins.gradle.org/m2/x/x.gradle.plugin/1/x.gradle.plugin-1.pom)]"
    echo "Plugin [id: 'x', version: '1'] was not found in any of the following sources:"; exit 1
fi
echo "BUILD SUCCESSFUL"
STUB
rm -f "$d/runs"
out=$(GRADLE_FETCH_GRADLEW="$d/gradlew" GRADLE_FETCH_FIRST_WAIT=0 "$here/gradle-fetch.sh") || fail "it failed on a refused plugin: $out"
[ "$(cat "$d/runs")" = 2 ] || fail "it ran Gradle $(cat "$d/runs") times on a refused plugin, not 2"
grep -q '503 Service Unavailable' <<<"$out" || fail "it didn't show the plugin's refusal: $out"

# A version Central doesn't have (Gradle 9.1's wording, with --info's line for the 404) isn't tried again.
cat > "$d/gradlew" <<STUB
#!/usr/bin/env bash
n=\$(( \$(cat "$d/runs" 2>/dev/null || echo 0) + 1 )); echo "\$n" > "$d/runs"
echo "Resource missing. [HTTP GET: https://repo.maven.apache.org/maven2/x/y/9/y-9.pom]"
echo "   > Could not find x:y:9."; exit 1
STUB
rm -f "$d/runs"
if out=$(GRADLE_FETCH_GRADLEW="$d/gradlew" GRADLE_FETCH_FIRST_WAIT=0 "$here/gradle-fetch.sh"); then fail "it passed a missing version"; fi
[ "$(cat "$d/runs")" = 1 ] || fail "it tried a missing version $(cat "$d/runs") times, not once"

# A failure that isn't a download's (a file to format) isn't tried again, though the diff Spotless shows has a line of
# source with a word a server's answer might have.
cat > "$d/gradlew" <<STUB
#!/usr/bin/env bash
n=\$(( \$(cat "$d/runs" 2>/dev/null || echo 0) + 1 )); echo "\$n" > "$d/runs"
echo "> Task :spotlessJavaCheck FAILED"; echo "> The following files had format violations:"
echo "          -····return·send(response,·callback,·forbidden());···  // a timed out status code"
echo "          +····return·send(response,·callback,·forbidden());  // a timed out status code"
exit 1
STUB
rm -f "$d/runs"
if out=$(GRADLE_FETCH_GRADLEW="$d/gradlew" GRADLE_FETCH_FIRST_WAIT=0 "$here/gradle-fetch.sh"); then fail "it passed a failed build"; fi
[ "$(cat "$d/runs")" = 1 ] || fail "it tried a format failure $(cat "$d/runs") times, not once"
grep -q "not for a download" <<<"$out" || fail "it didn't say the failure wasn't a download's: $out"
echo "gradle-fetch.sh: OK"
