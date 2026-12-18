#!/usr/bin/env bash
# Mauna's docs as Markdown, for each release and for the Mauna page (RELEASING.md, "The docs download"):
#
#   mauna-docs-<version>.zip      the pages below, as they are in the repository and at the same paths, so their links to
#                                 each other still work
#   mauna-docs-<version>.md       the same pages in one file, each after a line naming its path
#   <each>.sha256                 sha256sum's line for each of the two, which `sha256sum -c` checks
#   llms.txt, llms-full.txt       for the Mauna page: an index of the pages at the release's tag, and the one file
#   notes.md                      the release's notes: the version's CHANGELOG.md entry, under "## <version>"
#
# Usage: scripts/docs-bundle.sh <version> <out dir>. The same tree and version give the same files, byte for byte.
set -euo pipefail
[ $# = 2 ] || { echo "usage: $0 <version> <out dir>" >&2; exit 2; }
version=$1
out=$2
[[ $version =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "the version must be a release's, such as 0.2.0, not '$version'" >&2; exit 2; }
root=$(cd "$(dirname "$0")/.." && pwd)
repo=https://github.com/liberation-data/mauna
raw=https://raw.githubusercontent.com/liberation-data/mauna/v$version

# The pages, in reading order. Each starts with its title, as "# <title>".
pages=(
    README.md
    docs/switching-from-deepgram.md
    docs/compatibility.md
    docs/fornax4j-plugin.md
    docs/fornax4j-streaming-api.md
    CHANGELOG.md
)
for p in "${pages[@]}"; do
    [ -f "$root/$p" ] || { echo "$p is missing" >&2; exit 1; }
    head -n 1 "$root/$p" | grep -q '^# .' || { echo "$p doesn't start with its title (# <title>)" >&2; exit 1; }
done
title() { head -n 1 "$root/$1" | sed 's/^# //'; }
notes=$(awk -v v="$version" '$0 == "## " v {on=1; next} /^## / {on=0} on' "$root/CHANGELOG.md")
grep -q '[^[:space:]]' <<< "$notes" || { echo "CHANGELOG.md has no entry for $version (## $version)" >&2; exit 1; }

mkdir -p "$out"
zip=mauna-docs-$version.zip
md=mauna-docs-$version.md
stage=$(mktemp -d)
trap 'rm -rf "${stage:?}"' EXIT

# A page with its relative links made absolute, at the release's tag, so they still work read anywhere else: an image
# (by its extension) as its raw file, anything else as its page on GitHub, a link within the page included. Code
# blocks are left as they are.
absolute() {
    PAGE=$1 RAW=$raw BLOB=$repo/blob/v$version perl -ne '
        BEGIN { ($dir = $ENV{PAGE}) =~ s{[^/]*$}{} }
        $fence = !$fence if /^\s*(```|~~~)/;
        unless ($fence) {
            s{\]\((?![a-z][a-z0-9+.-]*:)([^)\s]*)\)}{"](" . url($1) . ")"}gie;
            s{\bsrc="(?![a-z][a-z0-9+.-]*:)([^"]+)"}{"src=\"" . url($1) . "\""}gie;
        }
        print;
        sub url {
            my ($target) = @_;
            my ($path, $frag) = $target =~ /^([^#]*)(#.*)?$/;
            $frag //= "";
            $path = $path eq "" ? $ENV{PAGE} : $dir . $path;
            1 while $path =~ s{(^|/)(?!\.\./)[^/]+/\.\./}{$1};
            $path =~ s{(^|/)\./}{$1}g;
            return ($path =~ /\.(jpe?g|png|gif|svg|webp)$/i ? "$ENV{RAW}/" : "$ENV{BLOB}/") . $path . $frag;
        }' "$root/$1"
}

# The zip: each page, with a fixed time and mode and in a fixed order, so it is reproducible.
for p in "${pages[@]}"; do
    mkdir -p "$stage/pages/$(dirname "$p")"
    absolute "$p" > "$stage/pages/$p"
    chmod 644 "$stage/pages/$p"
    TZ=UTC touch -d '2000-01-01 00:00:00' "$stage/pages/$p"
done
rm -f "$out/$zip"
(cd "$stage/pages" && TZ=UTC zip -q -X -D "$stage/$zip" "${pages[@]}")
mv "$stage/$zip" "$out/$zip"

# The one file
{
    echo "# Mauna $version: the docs"
    echo
    echo "Mauna's documentation for version $version, in one file: each page follows a line naming its path in the"
    echo "repository at the release's tag, $repo/tree/v$version."
    for p in "${pages[@]}"; do
        echo
        echo "---"
        echo
        echo "Page: $p"
        echo
        absolute "$p"
    done
} > "$out/$md"

(cd "$out" && sha256sum "$zip" > "$zip.sha256" && sha256sum "$md" > "$md.sha256")

# llms.txt (llmstxt.org): what Mauna is, then a link to each page as Markdown, at the tag
{
    echo "# Mauna"
    echo
    echo "> Realtime voice on your own hardware: live speech to text and text to speech over an API compatible with"
    echo "> Deepgram's, with open models running on your own GPU through Fornax4j."
    echo
    echo "These are the docs of Mauna $version. All of them in one file: llms-full.txt, beside this one, or"
    echo "$repo/releases/download/v$version/$md; as a zip of Markdown files:"
    echo "$repo/releases/download/v$version/$zip."
    echo
    echo "## Docs"
    echo
    for p in "${pages[@]}"; do echo "- [$(title "$p")]($raw/$p)"; done
} > "$out/llms.txt"
cp "$out/$md" "$out/llms-full.txt"
printf '%s\n' "$notes" > "$out/notes.md"
