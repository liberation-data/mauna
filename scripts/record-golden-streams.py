# /// script
# requires-python = ">=3.10"
# dependencies = ["websockets==15.0.1"]
# ///
"""Records Deepgram's own messages on its listen and speak sockets, once, so Mauna's tests compare against what
Deepgram sends rather than what its docs suggest. Writes each socket's text messages, in order, to
src/test/resources/golden/deepgram/streams/<name>.jsonl. Audio is counted, not kept.

    DEEPGRAM_API_KEY=... uv run scripts/record-golden-streams.py

The key is read from the environment, sent only as a header, and never printed. Cost: aura-2 speaking about 260
characters (two requests for the listen socket's audio, and the speak session) and under a minute of streamed
nova-3, a few US cents at list price.
"""

import asyncio
import json
import os
import pathlib
import urllib.request

import websockets

KEY = os.environ["DEEPGRAM_API_KEY"]
AUTH = {"Authorization": "Token " + KEY}
OUT = pathlib.Path(__file__).resolve().parent.parent / "src/test/resources/golden/deepgram/streams"
RATE = 16_000
FIRST = "The weather today is cool and clear, with a light wind from the west."
SECOND = "Tomorrow it should warm up a little in the afternoon."


def speech(text):
    """Deepgram's own voice saying text, as raw linear16 at 16 kHz: the listen socket's input."""
    req = urllib.request.Request(
        f"https://api.deepgram.com/v1/speak?model=aura-2-thalia-en&encoding=linear16&sample_rate={RATE}"
        "&container=none", data=json.dumps({"text": text}).encode(), method="POST",
        headers={**AUTH, "Content-Type": "application/json"})
    with urllib.request.urlopen(req) as r:
        return r.read()


def write(name, messages):
    OUT.mkdir(parents=True, exist_ok=True)
    with open(OUT / f"{name}.jsonl", "w") as f:
        for m in messages:
            f.write(json.dumps(m, sort_keys=True) + "\n")
    print(f"{name}: {len(messages)} messages: {[m.get('type') for m in messages]}")


async def collect(ws, into):
    async for message in ws:
        if isinstance(message, bytes):
            # Consecutive audio frames fold into one entry: their count and size depend on timing, not the protocol.
            if into and into[-1].get("type") == "(audio)":
                into[-1]["bytes"] += len(message)
            else:
                into.append({"type": "(audio)", "bytes": len(message)})
        else:
            into.append(json.loads(message))


async def send_audio(ws, pcm):
    chunk = 2 * RATE // 10   # 100 ms, sent in real time so endpointing and UtteranceEnd behave as they would live
    for i in range(0, len(pcm), chunk):
        await ws.send(pcm[i:i + chunk])
        await asyncio.sleep(0.1)


async def listen(first, second):
    url = (f"wss://api.deepgram.com/v1/listen?model=nova-3&encoding=linear16&sample_rate={RATE}&interim_results=true"
           "&vad_events=true&utterance_end_ms=1000&endpointing=300&punctuate=true")
    got = []
    async with websockets.connect(url, additional_headers=AUTH) as ws:
        reader = asyncio.create_task(collect(ws, got))
        await send_audio(ws, first)
        await send_audio(ws, bytes(2 * RATE * 2))   # two seconds of silence: endpointing and UtteranceEnd
        await send_audio(ws, second[: len(second) // 2])
        await ws.send(json.dumps({"type": "Finalize"}))   # mid-sentence: a final from_finalize
        await ws.send(json.dumps({"type": "KeepAlive"}))
        await send_audio(ws, second[len(second) // 2:])
        await ws.send(json.dumps({"type": "CloseStream"}))
        await asyncio.wait_for(reader, 30)   # the final Metadata, then Deepgram's close
    write("listen", got)


async def listen_errors():
    url = f"wss://api.deepgram.com/v1/listen?model=nova-3&encoding=linear16&sample_rate={RATE}"
    got = []
    async with websockets.connect(url, additional_headers=AUTH) as ws:
        reader = asyncio.create_task(collect(ws, got))
        await ws.send("not json")
        await asyncio.sleep(1)
        if not reader.done():
            await ws.send(json.dumps({"type": "Shout"}))
            await asyncio.sleep(1)
        if not reader.done():
            await ws.send(json.dumps({"type": "CloseStream"}))
        try:
            await asyncio.wait_for(reader, 10)
        except websockets.ConnectionClosed:
            pass
        got.append({"type": "(closed)", "code": ws.close_code, "reason": ws.close_reason})
    write("listen-errors", got)


async def speak():
    url = "wss://api.deepgram.com/v1/speak?model=aura-2-thalia-en&encoding=linear16&sample_rate=24000"
    got = []
    async with websockets.connect(url, additional_headers=AUTH) as ws:
        reader = asyncio.create_task(collect(ws, got))

        async def until(kind):
            for _ in range(100):
                if any(m.get("type") == kind for m in got):
                    return
                await asyncio.sleep(0.1)
            raise TimeoutError(kind)

        await ws.send(json.dumps({"type": "Speak", "text": "Hello there."}))
        await ws.send(json.dumps({"type": "Flush"}))
        await until("Flushed")
        await ws.send(json.dumps({"type": "Speak", "text": FIRST + " " + SECOND}))
        await ws.send(json.dumps({"type": "Clear"}))
        await until("Cleared")
        await ws.send(json.dumps({"type": "Shout"}))   # an unknown message: Deepgram's Warning, or its close
        await asyncio.sleep(1)
        if not reader.done():
            await ws.send(json.dumps({"type": "Close"}))
        try:
            await asyncio.wait_for(reader, 10)
        except websockets.ConnectionClosed:
            pass
        got.append({"type": "(closed)", "code": ws.close_code, "reason": ws.close_reason})
    write("speak", got)


async def main():
    first, second = speech(FIRST), speech(SECOND)
    await listen(first, second)
    await listen_errors()
    await speak()


asyncio.run(main())
