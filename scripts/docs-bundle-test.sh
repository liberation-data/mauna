#!/usr/bin/env bash
# docs-bundle.sh: the files it makes, that they are the same made twice, and each way it refuses.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
d=$(mktemp -d); trap 'rm -rf "${d:?}"' EXIT
fail() { echo "FAILED: $*"; exit 1; }
v=$(sed -n 's/^## \([0-9][0-9.]*\)$/\1/p' "$here/../CHANGELOG.md" | head -n 1)   # the newest entry's

"$here/docs-bundle.sh" "$v" "$d/a"
for f in mauna-docs-$v.zip mauna-docs-$v.zip.sha256 mauna-docs-$v.md mauna-docs-$v.md.sha256 llms.txt llms-full.txt notes.md; do
    [ -s "$d/a/$f" ] || fail "$f wasn't made"
done
[ "$(ls "$d/a" | wc -l)" = 7 ] || fail "it made more than the seven files: $(ls "$d/a")"
(cd "$d/a" && sha256sum -c --quiet mauna-docs-$v.zip.sha256 mauna-docs-$v.md.sha256) || fail "a .sha256 doesn't check"

# the zip holds each page at its path in the repository, and nothing else: the repository's lines, with its relative
# links made absolute, and the one file is the same pages
pages=$(sed -n '/^pages=(/,/^)/{/^ /p}' "$here/docs-bundle.sh" | tr -d ' ')
[ "$(unzip -Z1 "$d/a/mauna-docs-$v.zip")" = "$pages" ] || fail "the zip's entries aren't the pages: $(unzip -Z1 "$d/a/mauna-docs-$v.zip")"
{ sed -n '1,4p' "$d/a/mauna-docs-$v.md"; for p in $pages; do printf '\n---\n\nPage: %s\n\n' "$p"; unzip -p "$d/a/mauna-docs-$v.zip" "$p"; done; } \
    | cmp -s - "$d/a/mauna-docs-$v.md" || fail "the one file isn't the zip's pages"
for p in $pages; do
    [ "$(unzip -p "$d/a/mauna-docs-$v.zip" "$p" | wc -l)" = "$(wc -l < "$here/../$p")" ] || fail "$p in the zip hasn't the repository's lines"
    if unzip -p "$d/a/mauna-docs-$v.zip" "$p" | grep -nP '\]\((?![a-z][a-z0-9+.-]*:)'; then fail "$p in the zip keeps a relative link"; fi
    grep -qx "Page: $p" "$d/a/mauna-docs-$v.md" || fail "the one file has no line for $p"
    grep -qF "(https://raw.githubusercontent.com/liberation-data/mauna/v$v/$p)" "$d/a/llms.txt" || fail "llms.txt doesn't link $p"
done
cmp -s "$d/a/mauna-docs-$v.md" "$d/a/llms-full.txt" || fail "llms-full.txt isn't the one file"
head -n 1 "$d/a/llms.txt" | grep -qx '# Mauna' || fail "llms.txt doesn't start with # Mauna"
# every page in docs/ is one of them
for p in "$here"/../docs/*.md; do
    grep -qx "docs/$(basename "$p")" <<< "$pages" || fail "docs/$(basename "$p") isn't in docs-bundle.sh's pages"
done

# made again, later, elsewhere and with another umask, the files are the same
sleep 1
(umask 077 && "$here/docs-bundle.sh" "$v" "$d/b")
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

# links: relative ones made absolute at the tag (an image as its raw file), others, code blocks and code spans kept
cat >> "$copy/docs/compatibility.md" <<'EOF2'
[a](b.md "t") [![i](i.jpg)](../README.md#x) [here](#h) [m](mailto:a@b.c) [w](https://example.com/)
<img src="p.png"> <a href='./q/../r.md'>r</a> `[c](c.md)` `` x ` [c2](c2.md) ``
[ref]: ref.md "T"
[^1]: A note.
````md
```
[f](f.md)
```
````
EOF2
"$copy/scripts/docs-bundle.sh" "$v" "$d/copy-out" || fail "the copy should bundle with links"
blob=https://github.com/liberation-data/mauna/blob/v$v raw=https://raw.githubusercontent.com/liberation-data/mauna/v$v
expected="[a]($blob/docs/b.md \"t\") [![i]($raw/docs/i.jpg)]($blob/README.md#x) [here]($blob/docs/compatibility.md#h) [m](mailto:a@b.c) [w](https://example.com/)
<img src=\"$raw/docs/p.png\"> <a href='$blob/docs/r.md'>r</a> \`[c](c.md)\` \`\` x \` [c2](c2.md) \`\`
[ref]: $blob/docs/ref.md \"T\"
[^1]: A note.
\`\`\`\`md
\`\`\`
[f](f.md)
\`\`\`
\`\`\`\`"
[ "$(unzip -p "$d/copy-out/mauna-docs-$v.zip" docs/compatibility.md | tail -n 9)" = "$expected" ] \
    || fail "the links weren't made absolute as expected: $(unzip -p "$d/copy-out/mauna-docs-$v.zip" docs/compatibility.md | tail -n 9)"

sed -i '1s/^# /#/' "$copy/docs/compatibility.md"
if "$copy/scripts/docs-bundle.sh" "$v" "$d/copy-out" 2> "$d/err"; then fail "it took a page without its title"; fi
grep -q 'docs/compatibility.md doesn.t start with its title' "$d/err" || fail "it didn't name the page: $(cat "$d/err")"
rm "$copy/docs/compatibility.md"
if "$copy/scripts/docs-bundle.sh" "$v" "$d/copy-out" 2> "$d/err"; then fail "it took a missing page"; fi
grep -q 'docs/compatibility.md is missing' "$d/err" || fail "it didn't name the missing page: $(cat "$d/err")"

# notes.md is the version's entry: up to the next "## ", its "### " sections kept, to the end for the last entry
printf '# Changelog\n\n## 9.9.10\n\nnewer\n\n## 9.9.9\n\nThe entry.\n\n### Docs\n\n- a\n\n## 9.9.8\n\nolder\n' > "$copy/CHANGELOG.md"
cp "$here/../docs/compatibility.md" "$copy/docs/"
rm -rf "$d/copy-out"; "$copy/scripts/docs-bundle.sh" 9.9.9 "$d/copy-out" || fail "the copy should bundle 9.9.9"
[ "$(cat "$d/copy-out/notes.md")" = "$(printf '\nThe entry.\n\n### Docs\n\n- a')" ] || fail "9.9.9's notes: $(cat "$d/copy-out/notes.md")"
"$copy/scripts/docs-bundle.sh" 9.9.8 "$d/copy-out" || fail "the copy should bundle 9.9.8"
[ "$(cat "$d/copy-out/notes.md")" = "$(printf '\nolder')" ] || fail "the last entry's notes: $(cat "$d/copy-out/notes.md")"
# a version without an entry, or with an empty one, or only a heading that starts with it, is refused, making nothing
for c in '## 9.9.7\n\n## 9.9.6\n\nx\n' '## 9.9.7 \n\nx\n' '## 9.9.70\n\nx\n'; do
    printf "# Changelog\n\n$c" > "$copy/CHANGELOG.md"
    if "$copy/scripts/docs-bundle.sh" 9.9.7 "$d/copy-none" 2> "$d/err"; then fail "it took 9.9.7 without an entry in: $c"; fi
    grep -q 'CHANGELOG.md has no entry for 9.9.7' "$d/err" || fail "it didn't say there's no entry: $(cat "$d/err")"
    [ ! -e "$d/copy-none" ] || fail "a run refused for its notes made its out dir"
done

echo "docs-bundle.sh: all passed"
