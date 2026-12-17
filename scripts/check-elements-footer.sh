#!/usr/bin/env bash
# elements-footer check: a site's copy of the elements strip says what the source says. Vendored from
# liberation-data/liberation-data.github.io, shared/elements-footer/ at c482be6b3836db2b35f8003736fe473b77f91dc0; change it there, not here (README.md).
#
#   check-elements-footer.sh <file> [<source>]
#
# Compares the strip in <file>, from its <!-- elements-footer --> comment to <!-- /elements-footer -->, with the
# source's elements-footer.html (a URL or a path; by default the one on liberation-data.github.io's master): the
# sentence, its links with the words each is on, and each element's name, link and mark, in order. Colours and the
# lit element may differ, so they aren't compared. check.mjs does the same in JavaScript; the two must agree.
set -euo pipefail

SOURCE=https://raw.githubusercontent.com/liberation-data/liberation-data.github.io/master/shared/elements-footer/elements-footer.html
if (($# < 1)); then
    echo 'usage: check-elements-footer.sh <file> [<source>]' >&2
    exit 2
fi
file=$1
source=${2:-$SOURCE}

# The parts of a strip that must match the source's, one per line.
fingerprint() {
    local html rest strip
    html=$(<"$1") || return 2
    # From the first start comment to the first end comment after it, even on one line, as check.mjs takes it.
    rest=${html#*'<!-- elements-footer'}
    strip=${rest%%'<!-- /elements-footer -->'*}
    if [[ $rest == "$html" || $strip == "$rest" ]]; then
        echo "$2: no strip: <!-- elements-footer --> ... <!-- /elements-footer --> not found" >&2
        return 2
    fi
    local p
    p=$(grep -o '<p>.*</p>' <<<"$strip" | head -n 1 || true)
    printf 'line: %s\n' "$(sed 's/<[^>]*>//g' <<<"$p")"
    # Each of the line's links with the words it is on, so a link can't move to other words unnoticed.
    grep -oE '<a href="[^"]*">[^<]*</a>' <<<"$p" | sed 's/^/link: /' || true
    grep -oE 'href="[^"]*"|viewBox="[^"]*"| d="[^"]*"|<b>[^<]*</b>|<small>[^<]*</small>' <<<"$strip" | sed 's/^ //' || true
}

tmp=$(mktemp -d)
trap 'rm -r "$tmp"' EXIT
from=$source
if [[ $source =~ ^https?: ]]; then
    from=$tmp/source.html
    curl -fsSL --retry 3 --retry-delay 5 -o "$from" "$source" || exit 2
fi
fingerprint "$file" "$file" >"$tmp/found" || exit 2
fingerprint "$from" "$source" >"$tmp/expected" || exit 2
if diff -u --label expected --label found "$tmp/expected" "$tmp/found"; then
    echo "$file: the elements strip matches $source"
else
    echo "$file: the elements strip differs from $source" >&2
    echo "Copy shared/elements-footer/ from the source again (its README.md says how)." >&2
    exit 1
fi
