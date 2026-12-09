#!/usr/bin/env bash
# Records Deepgram's own answers to the pre-recorded requests in src/test/resources/golden/deepgram/requests.txt, so
# Mauna's tests compare against what Deepgram does rather than what its docs suggest. Needs DEEPGRAM_API_KEY in the
# environment; never prints it or puts it in a command line.
#
#   DEEPGRAM_API_KEY=... scripts/record-golden.sh speech.wav
#
# Each request costs a few tenths of a cent (pre-recorded nova-3, per minute of audio).
set -euo pipefail
clip=${1:?usage: record-golden.sh <16 kHz mono WAV>}
: "${DEEPGRAM_API_KEY:?set DEEPGRAM_API_KEY}"
dir=$(cd "$(dirname "$0")/.." && pwd)/src/test/resources/golden/deepgram
while IFS='|' read -r name query; do
  [[ -z $name || $name == \#* ]] && continue
  # Into a variable first: a failed request stops the script before it overwrites the last good recording.
  json=$(curl -sS --fail -X POST "https://api.deepgram.com/v1/listen?$query" \
    -H @<(printf 'Authorization: Token %s\n' "$DEEPGRAM_API_KEY") \
    -H 'Content-Type: audio/wav' --data-binary @"$clip" | jq -S .)
  printf '%s\n' "$json" > "$dir/$name.json"
  echo "$name: $(jq -r '.results.channels[0].alternatives[0].transcript | .[0:60]' "$dir/$name.json")"
done < "$dir/requests.txt"
