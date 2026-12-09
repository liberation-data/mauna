#!/usr/bin/env bash
# Times Mauna on a fixed set of clips and adds the results to bench/results.md, newest first.
#
#   bench/run.sh <backend, e.g. vulkan> [mauna url] [clips dir]
#
# Start Mauna first, with the model to time. The clips come from bench/MakeClips.java; this script derives a long one
# (the English paragraph eight times) and a noisy one (pink noise under it) with ffmpeg. Each clip is sent once to warm
# up, then RUNS times. Set MAUNA_API_KEY if Mauna has a key. Time on an otherwise quiet machine: other load on the CPU
# slows a GPU too.
set -euo pipefail
backend=${1:?usage: run.sh <backend> [url] [clips dir]}
url=${2:-http://127.0.0.1:54155}
runs=${RUNS:-5}
here=$(cd "$(dirname "$0")" && pwd)
clips=${3:-$here/clips}
for tool in curl ffmpeg ffprobe jq; do
  command -v "$tool" >/dev/null || { echo "run.sh needs $tool" >&2; exit 1; }
done

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# The key goes to curl in a file, not on its command line where other users' ps would show it; empty without a key.
auth=$work/auth.txt
: >"$auth"
[[ -z ${MAUNA_API_KEY:-} ]] || printf 'Authorization: Token %s\n' "$MAUNA_API_KEY" >"$auth"
for f in en-sentence en-paragraph es-paragraph fr-paragraph it-paragraph; do
  ffmpeg -v error -i "$clips/$f.wav" -ac 1 -ar 16000 -sample_fmt s16 "$work/$f.wav"
done
ffmpeg -v error -stream_loop 7 -i "$work/en-paragraph.wav" -c copy "$work/en-long.wav"
ffmpeg -v error -i "$work/en-paragraph.wav" -f lavfi -i "anoisesrc=color=pink:amplitude=0.08:seed=1" \
  -filter_complex "[0][1]amix=inputs=2:duration=first:normalize=0" -ac 1 -ar 16000 -sample_fmt s16 "$work/en-noisy.wav"

load=$(cut -d' ' -f1-3 /proc/loadavg 2>/dev/null || sysctl -n vm.loadavg)
rows=()
for f in en-sentence en-paragraph en-long en-noisy es-paragraph fr-paragraph it-paragraph; do
  # No language: each model detects it, so every model is timed the same way (some refuse a language; see #23).
  q="model=nova-3&punctuate=true"
  secs=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$work/$f.wav")
  post() {
    curl -sS --fail -o "$work/out.json" -w '%{time_total}' -X POST "$url/v1/listen?$q" -H @"$auth" \
      -H 'Content-Type: audio/wav' --data-binary @"$work/$f.wav"
  }
  post >/dev/null   # warm-up
  times=()
  for ((i = 0; i < runs; i++)); do times+=("$(post)"); done
  heard=$(jq -r '.results.channels[0].alternatives[0].transcript' "$work/out.json" | cut -c1-48)
  model=$(jq -r '.metadata.model_info[.metadata.models[0]].name // .metadata.models[0]' "$work/out.json")
  rows+=("$(printf '%s\n' "${times[@]}" | sort -n | h=${heard//|/\\|} awk -v f="$f" -v s="$secs" '
    { t[NR] = $1 } END {
      p50 = t[int((NR + 1) / 2)]; p95 = t[int((95 * NR + 99) / 100)]   # nearest rank
      printf "| %s | %.1f | %.0f | %.0f | %.3f | %s |", f, s, p50 * 1000, p95 * 1000, p50 / s, ENVIRON["h"] }')")
done

health=$(curl -sS --fail "$url/health")
# The engine and its version, from /v1/stats when this caller may read it (the master key, or a keyless Mauna).
engine=$(curl -sS --fail -H @"$auth" "$url/v1/stats" 2>/dev/null | jq -r '.engine // empty' || true)
cpu=$( (lscpu 2>/dev/null | sed -n 's/^Model name: *//p' | head -1) || true)
[[ -z $cpu ]] && cpu=$(sysctl -n machdep.cpu.brand_string 2>/dev/null || echo unknown)
gpu=$( (vulkaninfo --summary 2>/dev/null | sed -n 's/^[[:space:]]*deviceName[[:space:]]*=[[:space:]]*//p' \
  | head -1) || true)
[[ -z $gpu ]] && gpu=$( (lspci 2>/dev/null | sed -n 's/^.*\(VGA\|Display\)[^:]*: *//p' | head -1) || true)
[[ -z $gpu ]] && gpu=$(system_profiler SPDisplaysDataType 2>/dev/null | sed -n 's/^ *Chipset Model: *//p' | head -1 || true)

entry=$(cat <<MD
## $(date -u +%Y-%m-%dT%H:%MZ): $model, $backend

Mauna $(jq -r .version <<<"$health"), ${engine:-engine unknown}. CPU: $cpu. GPU: ${gpu:-unknown}. Load before: $load. $runs runs a clip after one
warm-up, the language detected; times are the client's, request to answer. RTF is p50 over the clip's length.

| clip | audio s | p50 ms | p95 ms | RTF | heard |
|---|---|---|---|---|---|
$(printf '%s\n' "${rows[@]}")

MD
)
results=$here/results.md
if [[ ! -f $results ]]; then
  cat > "$results" <<'HEAD'
# Bench results

Newest first. Made by bench/run.sh, on clips from bench/MakeClips.java: synthetic speech (Kokoro), so these time
the models and don't rank their accuracy; Kokoro's Spanish, French and Italian are themselves misspoken in places.

HEAD
fi
# The new entry goes above the first one, so the newest is first.
ENTRY=$entry awk 'BEGIN { entry = ENVIRON["ENTRY"] } !done && /^## / { print entry; print ""; done = 1 } { print } END { if (!done) print entry }' \
  "$results" > "$work/results.md"
mv "$work/results.md" "$results"
printf '%s\n' "$entry"
