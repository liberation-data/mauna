# /// script
# requires-python = ">=3.10"
# dependencies = ["websockets==15.0.1"]
# ///
"""Records what Deepgram does with a speak `speed` out of range or not a number, and with `Close` while speech is
still pending, so Mauna matches Deepgram rather than its docs. Writes, as record-golden-streams.py does, to
src/test/resources/golden/deepgram/streams:

- speak-speed.jsonl: for each speed, on POST /v1/speak and on the speak socket, whether it was refused (status and
  body), or how many bytes of audio the same text made: the same as at speed 1 means ignored.
- speak-close-flush.jsonl, speak-close.jsonl: a long Speak, then Flush and Close at once, or Close alone; each message
  with the milliseconds since Close was sent, and how the socket closed.

    DEEPGRAM_API_KEY=... uv run scripts/record-speak-checks.py

The key is read from the environment, sent only as a header, and never printed. Cost: aura-2 speaking about 2,000
characters in all, a few US cents at list price.
"""

import asyncio
import json
import os
import pathlib
import time
import urllib.error
import urllib.request

import websockets

KEY = os.environ["DEEPGRAM_API_KEY"]
AUTH = {"Authorization": "Token " + KEY}
OUT = pathlib.Path(__file__).resolve().parent.parent / "src/test/resources/golden/deepgram/streams"
QUERY = "model=aura-2-thalia-en&encoding=linear16&sample_rate=24000&container=none"
SHORT = "The weather today is cool and clear."
LONG = ("The weather today is cool and clear, with a light wind from the west. Tomorrow it should warm up a little in "
        "the afternoon, with some cloud by evening. Later in the week a band of rain moves in from the coast, and the "
        "nights turn colder. By the weekend the sun should be back, though the wind will stay fresh.")
SPEEDS = [None, "0.1", "0.5", "0.7", "1.5", "2.0", "5", "fast"]


def write(name, messages):
    OUT.mkdir(parents=True, exist_ok=True)
    with open(OUT / f"{name}.jsonl", "w") as f:
        for m in messages:
            f.write(json.dumps(m, sort_keys=True) + "\n")
    print(f"{name}: {len(messages)} entries")
    for m in messages:
        print("   ", json.dumps(m, sort_keys=True))


def query(speed):
    return QUERY + ("" if speed is None else "&speed=" + speed)


def rest(speed):
    req = urllib.request.Request(f"https://api.deepgram.com/v1/speak?{query(speed)}",
                                 data=json.dumps({"text": SHORT}).encode(), method="POST",
                                 headers={**AUTH, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req) as r:
            return {"type": "(rest)", "speed": speed, "status": r.status, "bytes": len(r.read())}
    except urllib.error.HTTPError as e:
        return {"type": "(rest)", "speed": speed, "status": e.code, "body": e.read().decode(errors="replace")}


async def socket(speed):
    entry = {"type": "(socket)", "speed": speed}
    try:
        ws = await websockets.connect(f"wss://api.deepgram.com/v1/speak?{query(speed)}", additional_headers=AUTH)
    except websockets.InvalidStatus as e:
        entry.update(status=e.response.status_code, body=e.response.body.decode(errors="replace"))
        return entry
    got = []
    async with ws:
        await ws.send(json.dumps({"type": "Speak", "text": SHORT}))
        await ws.send(json.dumps({"type": "Flush"}))
        audio = 0
        try:
            async with asyncio.timeout(15):
                async for message in ws:
                    if isinstance(message, bytes):
                        audio += len(message)
                        continue
                    kind = json.loads(message).get("type")
                    if kind != "Metadata":
                        got.append(json.loads(message))
                    if kind == "Flushed":
                        break
        except websockets.ConnectionClosed:
            pass
        entry["bytes"] = audio
        entry["messages"] = got
        if ws.close_code is not None:
            entry["closed"] = {"code": ws.close_code, "reason": ws.close_reason}
        else:
            await ws.send(json.dumps({"type": "Close"}))
    return entry


async def close(name, flush):
    got = []
    async with websockets.connect(f"wss://api.deepgram.com/v1/speak?{QUERY}", additional_headers=AUTH) as ws:
        first = await ws.recv()   # the opening Metadata, before anything is spoken
        got.append({"type": json.loads(first)["type"]})
        await ws.send(json.dumps({"type": "Speak", "text": LONG}))
        if flush:
            await ws.send(json.dumps({"type": "Flush"}))
        await ws.send(json.dumps({"type": "Close"}))
        sent = time.monotonic()

        def ms():
            return round((time.monotonic() - sent) * 1000, -1)

        try:
            async with asyncio.timeout(30):
                async for message in ws:
                    if isinstance(message, bytes):
                        # Consecutive frames fold into one entry, as record-golden-streams.py folds them.
                        if got[-1].get("type") == "(audio)":
                            got[-1]["bytes"] += len(message)
                            got[-1]["frames"] += 1
                            got[-1]["last_ms"] = ms()
                        else:
                            got.append({"type": "(audio)", "bytes": len(message), "frames": 1, "ms": ms(),
                                        "last_ms": ms()})
                    else:
                        got.append({**json.loads(message), "ms": ms()})
        except websockets.ConnectionClosed:
            pass
        got.append({"type": "(closed)", "code": ws.close_code, "reason": ws.close_reason, "ms": ms()})
    write(name, got)


async def main():
    speeds = []
    for s in SPEEDS:
        speeds.append(rest(s))
    for s in SPEEDS:
        speeds.append(await socket(s))
    write("speak-speed", speeds)
    await close("speak-close-flush", True)
    await close("speak-close", False)


asyncio.run(main())
