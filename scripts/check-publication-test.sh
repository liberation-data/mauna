#!/usr/bin/env bash
# check-publication.sh against a local repository made up here, signed with a key made here: the one it passes, then
# each way one can be wrong.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
export GNUPGHOME="$d/gnupg"
mkdir -m 700 "$GNUPGHOME"
gpg --batch --quiet --pinentry-mode loopback --passphrase '' --quick-gen-key "check test <t@invalid>" ed25519 sign 1d
group=$(sed -n 's/^group=//p' "$here/../gradle.properties")
v=9.9.9
fail() { echo "FAILED: $*"; exit 1; }

# make: a good repository at $d/repo
make() {
  rm -rf "$d/repo" "$d/src"
  local dir="$d/repo/${group//.//}/mauna/$v"
  mkdir -p "$dir" "$d/src/META-INF/services" "$d/src/org/liberationdata/mauna"
  echo org.liberationdata.mauna.MaunaPlugin > "$d/src/META-INF/services/org.liberationdata.fornax.api.plugin.ServerPlugin"
  echo x > "$d/src/org/liberationdata/mauna/MaunaPlugin.class"
  (cd "$d/src" && zip -qr "$dir/mauna-$v-fornax-plugin.jar" .)
  for f in .jar -sources.jar -javadoc.jar .module; do echo "$f" > "$dir/mauna-$v$f"; done
  cat > "$dir/mauna-$v.pom" <<EOF
<project><groupId>$group</groupId><artifactId>mauna</artifactId><version>$v</version><name>Mauna</name>
<description>d</description><url>u</url><licenses><license>l</license></licenses><developers><developer>j</developer></developers>
<scm><connection>c</connection></scm><dependencies><dependency><groupId>org.fornax4j</groupId>
  <artifactId>fornax-api</artifactId>
  <version>1</version>
  <scope>provided</scope></dependency></dependencies></project>
EOF
  echo '<metadata/>' > "$dir/../maven-metadata-local.xml"
  for f in "$dir"/*; do gpg --batch --quiet --pinentry-mode loopback --passphrase '' --armor --detach-sign "$f"; done
  dir_=$dir
}
# expect TEXT: check-publication.sh fails, saying TEXT
expect() {
  local out
  if out=$("$here/check-publication.sh" "$d/repo" "$v" 2>&1); then fail "passed, expected '$1': $out"; fi
  [[ $out == *"$1"* ]] || fail "expected '$1', got: $out"
}

make
out=$("$here/check-publication.sh" "$d/repo" "$v" 2>&1) || fail "a good repository: $out"
[[ $out == *"as expected"* ]] || fail "a good repository: $out"

make; rm "$dir_/mauna-$v-javadoc.jar.asc"; expect "aren't the expected ones"
make; echo x > "$dir_/mauna-$v-extra.jar"; expect "aren't the expected ones"
make; echo changed >> "$dir_/mauna-$v.jar"; expect "mauna-$v.jar.asc isn't a good signature"
make; sed -i 's|<scope>provided</scope>|<scope>compile</scope>|' "$dir_/mauna-$v.pom"; expect "fornax-api as provided"
make; sed -i 's|<scm>.*</scm>||' "$dir_/mauna-$v.pom"; expect "the POM has no <scm>"
make; zip -qd "$dir_/mauna-$v-fornax-plugin.jar" 'META-INF/services/*'; expect "doesn't name MaunaPlugin"
make; mkdir -p "$d/src/org/liberationdata/fornax/api"; echo x > "$d/src/org/liberationdata/fornax/api/A.class"
(cd "$d/src" && zip -qr "$dir_/mauna-$v-fornax-plugin.jar" org/liberationdata/fornax); expect "carries fornax-api"
# as big as the real plugin jar's list (thousands of entries), with fornax-api's first
make; rm "$dir_/mauna-$v-fornax-plugin.jar"; mkdir -p "$d/src/org/liberationdata/fornax/api" "$d/src/z"
echo x > "$d/src/org/liberationdata/fornax/api/A.class"; (cd "$d/src/z" && touch {1..10000}.class)
(cd "$d/src" && zip -qr "$dir_/mauna-$v-fornax-plugin.jar" org META-INF z); expect "carries fornax-api"
"$here/check-publication.sh" "$d/repo" 0.0.0 > /dev/null 2>&1 && fail "a version not in the repository passed"
echo "check-publication.sh: all passed"
