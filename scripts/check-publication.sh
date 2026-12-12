#!/usr/bin/env bash
# Checks what a release would upload (RELEASING.md), as published into a local repository: Mauna's jar, its sources,
# javadoc and plugin jar, the POM and Gradle's module file, each with its signature and no others; each signature good,
# by a key in gpg's keyring (GNUPGHOME's); a POM with what Maven Central asks for, and fornax-api as provided. The
# release workflow runs it on its dry-run signed repository; scripts/check-publication-test.sh tests it.
#
#   scripts/check-publication.sh <local repository> <version>
set -euo pipefail

repo=$1
version=$2
group=$(sed -n 's/^group=//p' "$(dirname "$0")/../gradle.properties")
dir="$repo/${group//.//}/mauna/$version"
[ -d "$dir" ] || { echo "no $dir" >&2; exit 1; }

fail=0
expected=$(for f in .jar -sources.jar -javadoc.jar -fornax-plugin.jar .pom .module; do
    echo "mauna-$version$f"; echo "mauna-$version$f.asc"
done | sort)
actual=$(cd "$dir" && find . -type f ! -name 'maven-metadata*' | sed 's|^\./||' | sort)
if [ "$actual" != "$expected" ]; then
    echo "the files to upload aren't the expected ones:" >&2
    diff <(echo "$expected") <(echo "$actual") >&2 || true
    fail=1
fi
for sig in "$dir/mauna-$version"*.asc; do
    gpg --batch --quiet --verify "$sig" "${sig%.asc}" 2>/dev/null \
        || { echo "${sig##*/} isn't a good signature of its file" >&2; fail=1; }
done

pom="$dir/mauna-$version.pom"
for element in "<groupId>$group</groupId>" '<name>' '<description>' '<url>' '<license>' '<developer>' '<scm>' \
        '<connection>' "<version>$version</version>"; do
    grep -qF "$element" "$pom" || { echo "the POM has no $element" >&2; fail=1; }
done
# fornax-api is the server's, so provided: never one a consumer's build would bring
tr -d ' \n' < "$pom" | grep -qE '<artifactId>fornax-api</artifactId><version>[^<]+</version><scope>provided</scope>' \
    || { echo "the POM doesn't have fornax-api as provided" >&2; fail=1; }

# the plugin jar names Mauna's plugin, and carries no fornax-api (a server refuses a plugin jar that does)
plugin="$dir/mauna-$version-fornax-plugin.jar"
unzip -p "$plugin" META-INF/services/org.liberationdata.fornax.api.plugin.ServerPlugin 2>/dev/null \
    | grep -qx 'org.liberationdata.mauna.MaunaPlugin' || { echo "the plugin jar doesn't name MaunaPlugin" >&2; fail=1; }
# (the list read whole first: grep -q stopping at a match would end unzip by SIGPIPE, which pipefail counts as no match)
entries=$(unzip -Z1 "$plugin" 2>/dev/null) || { echo "the plugin jar can't be read" >&2; fail=1; }
if grep -q '^org/liberationdata/fornax/api/' <<< "$entries"; then
    echo "the plugin jar carries fornax-api" >&2; fail=1
fi

[ "$fail" = 0 ] && echo "mauna $version: the publication is as expected"
exit "$fail"
