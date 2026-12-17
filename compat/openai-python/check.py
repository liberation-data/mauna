"""OpenAI's Python SDK, run against a Mauna's Realtime API as a client of OpenAI's would run it.

MAUNA_URL is the Mauna, MAUNA_KEY its master key, and MAUNA_HEARD what its scripted engine hears in any audio. Prints a
line per check and exits 1 if any fails. Nothing here calls OpenAI: the client's base URL is the Mauna.

The SDK reads a server event leniently (it builds the event's class without validating it), so each event is read twice:
by the SDK, which must give the class the check expects, and validated strictly against that class, which fails on a
missing field or one of the wrong type. Each check then names the fields it needs.
"""

import asyncio
import base64
import json
import math
import os
import struct
import sys
import time

from openai import AsyncOpenAI
from openai.types.realtime import (
    ClientSecretCreateResponse,
    ConversationItemInputAudioTranscriptionCompletedEvent,
    ConversationItemInputAudioTranscriptionDeltaEvent,
    InputAudioBufferCommittedEvent,
    RealtimeErrorEvent,
    RealtimeTranscriptionSessionCreateRequest,
    RealtimeTranscriptionSessionCreateResponse,
    SessionCreatedEvent,
    SessionUpdatedEvent,
)
from pydantic import TypeAdapter, ValidationError

URL = os.environ["MAUNA_URL"]
KEY = os.environ["MAUNA_KEY"]
HEARD = os.environ["MAUNA_HEARD"]
RATE = 24_000
WAIT = 10   # seconds for any one event: a Mauna that doesn't answer fails the check rather than hanging the run

failures = []


def check(name, ok, detail=None):
    print(("ok   " if ok else "FAIL ") + name + ("" if ok or detail is None else f": {detail}"))
    if not ok:
        failures.append(name)


def client(key):
    # max_retries=0: a refusal is reported, not retried.
    return AsyncOpenAI(api_key=key, base_url=URL + "/v1", max_retries=0)


def pcm(seconds):
    n = int(RATE * seconds)
    return struct.pack(f"<{n}h", *(int(6000 * math.sin(2 * math.pi * 220 * i / RATE)) for i in range(n)))


async def recv(conn, expected):
    """The next event, as the SDK reads it and validated strictly as `expected`; None, reported, if it isn't one."""
    raw = await asyncio.wait_for(conn.recv_bytes(), WAIT)
    event = conn.parse_event(raw)
    try:
        strict = TypeAdapter(expected).validate_json(raw, strict=True)
    except ValidationError as e:
        check(f"{expected.__name__} parses", False, f"{e} in {raw!r}")
        return None
    if not isinstance(event, expected):
        check(f"{expected.__name__} parses", False, f"the SDK read {type(event).__name__} from {raw!r}")
        return None
    return strict


def transcription(event):
    return isinstance(event.session, RealtimeTranscriptionSessionCreateRequest) and event.session.type == "transcription"


def pcm_24k(session):
    f = session.audio.input.format if session.audio and session.audio.input else None
    return f is not None and f.type == "audio/pcm" and f.rate == RATE


async def opened(conn, label):
    created = await recv(conn, SessionCreatedEvent)
    check(f"{label}: session.created, a transcription session", created is not None and transcription(created)
          and bool(created.event_id), created)
    return created


async def session(c):
    async with c.realtime.connect(extra_query={"intent": "transcription"}) as conn:
        await opened(conn, "master key")

        await conn.session.update(session={"type": "transcription", "audio": {"input": {
            "format": {"type": "audio/pcm", "rate": RATE},
            "transcription": {"model": "gpt-4o-transcribe"},
            "turn_detection": None}}})
        updated = await recv(conn, SessionUpdatedEvent)
        check("session.updated: pcm at 24 kHz, manual turns", updated is not None and transcription(updated)
              and pcm_24k(updated.session) and updated.session.audio.input.turn_detection is None
              and updated.session.audio.input.transcription.model == "gpt-4o-transcribe", updated)

        audio = pcm(1.0)
        for i in range(0, len(audio), 2 * RATE // 5):   # 200 ms an event, as a live client sends
            await conn.input_audio_buffer.append(audio=base64.b64encode(audio[i:i + 2 * RATE // 5]).decode())
        await conn.input_audio_buffer.commit()

        deltas, committed, completed = [], None, None
        while completed is None:
            raw = await asyncio.wait_for(conn.recv_bytes(), WAIT)
            kind = json.loads(raw).get("type")
            expected = {
                "conversation.item.input_audio_transcription.delta": ConversationItemInputAudioTranscriptionDeltaEvent,
                "input_audio_buffer.committed": InputAudioBufferCommittedEvent,
                "conversation.item.input_audio_transcription.completed":
                    ConversationItemInputAudioTranscriptionCompletedEvent,
            }.get(kind)
            if expected is None:
                check("only transcription events after a commit", False, raw)
                break
            event = conn.parse_event(raw)
            try:
                strict = TypeAdapter(expected).validate_json(raw, strict=True)
            except ValidationError as e:
                check(f"{expected.__name__} parses", False, f"{e} in {raw!r}")
                break
            check(f"{kind}: read by the SDK as {expected.__name__}", isinstance(event, expected), type(event).__name__)
            if kind.endswith(".delta"):
                deltas.append(strict)
            elif kind == "input_audio_buffer.committed":
                committed = strict
            else:
                completed = strict

        item = committed.item_id if committed else None
        check("input_audio_buffer.committed: an item", committed is not None and bool(item), committed)
        check("transcription deltas for the item", len(deltas) > 0
              and all(d.item_id == item and d.content_index == 0 and d.delta for d in deltas), deltas)
        check("transcription completed: the transcript heard", completed is not None and completed.transcript == HEARD
              and completed.item_id == item and completed.content_index == 0
              and HEARD.startswith("".join(d.delta for d in deltas)), completed)
        usage = completed.usage if completed else None
        check("transcription completed: usage in seconds", usage is not None and usage.type == "duration"
              and abs(usage.seconds - 1.0) < 0.05, usage)

        await conn.send({"type": "mauna.compat.unknown", "event_id": "event_compat_1"})
        error = await recv(conn, RealtimeErrorEvent)
        check("an unknown event: error", error is not None and error.error.type == "invalid_request_error"
              and error.error.event_id == "event_compat_1" and bool(error.error.message), error)

        # A conversation's events are phase 2: a transcription session refuses them, and stays open.
        await conn.response.create()
        error = await recv(conn, RealtimeErrorEvent)
        check("response.create: error", error is not None and error.error.type == "invalid_request_error", error)
        await conn.input_audio_buffer.commit()   # nothing to commit: answered, so the socket is still open
        error = await recv(conn, RealtimeErrorEvent)
        check("still open after errors", error is not None and error.error.code == "input_audio_buffer_commit_empty",
              error)


async def client_secret(c):
    raw = await c.realtime.client_secrets.with_raw_response.create(
        expires_after={"anchor": "created_at", "seconds": 60},
        session={"type": "transcription", "audio": {"input": {"format": {"type": "audio/pcm", "rate": RATE}}}})
    secret = raw.parse()
    try:
        strict = ClientSecretCreateResponse.model_validate_json(raw.http_response.content, strict=True)
    except ValidationError as e:
        check("client secret parses", False, e)
        return
    check("client secret: read by the SDK", isinstance(secret, ClientSecretCreateResponse)
          and isinstance(secret.session, RealtimeTranscriptionSessionCreateResponse), type(secret.session).__name__)
    now = int(time.time())
    check("client secret: value and expires_at", bool(strict.value) and strict.value != KEY
          and now < strict.expires_at <= now + 61, strict)
    check("client secret: its session", isinstance(strict.session, RealtimeTranscriptionSessionCreateResponse)
          and strict.session.type == "transcription" and pcm_24k(strict.session), strict.session)

    async with client(strict.value).realtime.connect(extra_query={"intent": "transcription"}) as conn:
        await opened(conn, "client secret")


async def main():
    c = client(KEY)
    await session(c)
    await client_secret(c)
    print(f"{len(failures)} failed" if failures else "all passed")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
