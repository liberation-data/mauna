#!/usr/bin/env bash
# docs-bundle.sh: the files it makes, that they are the same made twice, and each way it refuses.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fail() { echo "FAILED: $*"; exit 1; }
v=9.9.9

"$here/docs-bundle.sh" "$v" "$d/a"
for f in mauna-docs-$v.zip mauna-docs-$v.zip.sha256 mauna-docs-$v.md mauna-docs-$v.md.sha256 llms.txt llms-full.txt; do
    [ -s "$d/a/$f" ] || fail "$f wasn't made"
done
[ "$(ls "$d/a" | wc -l)" = 6 ] || fail "it made more than the six files: $(ls "$d/a")"
(cd "$d/a" && sha256sum -c --quiet mauna-docs-$v.zip.sha256 mauna-docs-$v.md.sha256) || fail "a .sha256 doesn't check"

# the zip holds each page, byte for byte, at its path in the repository, and nothing else
pages=$(sed -n '/^pages=(/,/^)/{/^ /p}' "$here/docs-bundle.sh" | tr -d ' ')
[ "$(unzip -Z1 "$d/a/mauna-docs-$v.zip")" = "$pages" ] || fail "the zip's entries aren't the pages: $(unzip -Z1 "$d/a/mauna-docs-$v.zip")"
for p in $pages; do
    unzip -p "$d/a/mauna-docs-$v.zip" "$p" | cmp -s - "$here/../$p" || fail "$p in the zip isn't the repository's"
    grep -qx "Page: $p" "$d/a/mauna-docs-$v.md" || fail "the one file has no line for $p"
    grep -qF "(https://raw.githubusercontent.com/liberation-data/mauna/v$v/$p)" "$d/a/llms.txt" || fail "llms.txt doesn't link $p"
done
cmp -s "$d/a/mauna-docs-$v.md" "$d/a/llms-full.txt" || fail "llms-full.txt isn't the one file"
head -n 1 "$d/a/llms.txt" | grep -qx '# Mauna' || fail "llms.txt doesn't start with # Mauna"

# made again, later and elsewhere, the files are the same
sleep 1
"$here/docs-bundle.sh" "$v" "$d/b"
for f in "$d"/a/*; do cmp -s "$f" "$d/b/$(basename "$f")" || fail "$(basename "$f") differs when made again"; done

# refusals
expect_refused() {
    if "$here/docs-bundle.sh" "$@" > "$d/err" 2>&1; then fail "it took: $*"; fi
}
expect_refused "$v"
expect_refused 0.2.0-SNAPSHOT "$d/c"
expect_refused '' "$d/c"
[ ! -e "$d/c" ] || fail "a refused run made its out dir"

# a page that's missing, or doesn't start with its title, is refused: on a copy of the repository's pages
copy=$d/copy
mkdir -p "$copy/scripts" "$copy/docs"
cp "$here/docs-bundle.sh" "$copy/scripts/"
for p in $pages; do cp "$here/../$p" "$copy/$p"; done
"$copy/scripts/docs-bundle.sh" "$v" "$d/copy-out" || fail "the copy should bundle"
sed -i '1s/^# /#/' "$copy/docs/compatibility.md"
if "$copy/scripts/docs-bundle.sh" "$v" "$d/copy-out" 2> "$d/err"; then fail "it took a page without its title"; fi
grep -q 'docs/compatibility.md doesn.t start with its title' "$d/err" || fail "it didn't name the page: $(cat "$d/err")"
rm "$copy/docs/compatibility.md"
if "$copy/scripts/docs-bundle.sh" "$v" "$d/copy-out" 2> "$d/err"; then fail "it took a missing page"; fi
grep -q 'docs/compatibility.md is missing' "$d/err" || fail "it didn't name the missing page: $(cat "$d/err")"

echo "docs-bundle.sh: all passed"
