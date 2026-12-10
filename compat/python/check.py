"""Deepgram's Python SDK, run against a Mauna as a Deepgram client would run it.

MAUNA_URL is the Mauna, MAUNA_KEY its master key, and MAUNA_HEARD what its scripted engine hears in any audio. Prints a
line per check and exits 1 if any fails. The SDK reads answers leniently, and skips a socket message it can't read
with only a warning, so each check names the fields it needs rather than trusting a parse.
"""

import io
import math
import os
import struct
import sys
import threading
import wave

from deepgram import DeepgramClient, DeepgramClientEnvironment
from deepgram.core.api_error import ApiError
from deepgram.core.events import EventType
from deepgram.speak.v1.types import SpeakV1Text

URL = os.environ["MAUNA_URL"]
KEY = os.environ["MAUNA_KEY"]
HEARD = os.environ["MAUNA_HEARD"]
WS = "ws" + URL[len("http"):]
ENV = DeepgramClientEnvironment(base=URL, production=WS, agent=WS, agent_rest=URL)
RATE = 16_000

failures = []


def check(name, ok, detail=None):
    print(("ok   " if ok else "FAIL ") + name + ("" if ok or detail is None else f": {detail}"))
    if not ok:
        failures.append(name)


def client(**auth):
    return DeepgramClient(environment=ENV, reconnect=False, telemetry_opt_out=True, **auth)


def pcm(seconds):
    n = int(RATE * seconds)
    return struct.pack(f"<{n}h", *(int(6000 * math.sin(2 * math.pi * 220 * i / RATE)) for i in range(n)))


def wav(seconds):
    out = io.BytesIO()
    with wave.open(out, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(pcm(seconds))
    return out.getvalue()


def transcript(response):
    return response.results.channels[0].alternatives[0].transcript


def prerecorded(c, label):
    r = c.listen.v1.media.transcribe_file(request=wav(1.0), model="nova-3", punctuate=True)
    check(f"{label}: pre-recorded transcript", transcript(r) == HEARD, transcript(r))
    check(f"{label}: pre-recorded metadata", bool(r.metadata.request_id) and r.metadata.duration > 0, r.metadata)
    return r


def listen_to(conn, got, errors):
    """Collects a socket's messages and errors on a thread, which ends when the server closes it."""
    conn.on(EventType.MESSAGE, got.append)
    conn.on(EventType.ERROR, errors.append)
    listening = threading.Thread(target=conn.start_listening, daemon=True)
    listening.start()
    return listening


def streaming(c):
    got, errors = [], []
    with c.listen.v1.connect(model="nova-3", encoding="linear16", sample_rate=str(RATE), interim_results="true",
                             vad_events="true") as conn:
        listening = listen_to(conn, got, errors)
        audio = pcm(1.0)
        for i in range(0, len(audio), 3200):
            conn.send_media(audio[i:i + 3200])
        conn.send_close_stream()
        listening.join(10)
        closed = not listening.is_alive()
    types = [getattr(m, "type", None) for m in got]
    check("listen socket: SpeechStarted", "SpeechStarted" in types, types)
    partials = [m for m in got if getattr(m, "type", None) == "Results" and m.is_final is False]
    finals = [m for m in got if getattr(m, "type", None) == "Results" and m.is_final]
    check("listen socket: interim Results", len(partials) > 0, types)
    check("listen socket: a final Results with the words", len(finals) == 1
          and finals[0].channel.alternatives[0].transcript == HEARD
          and [w.word for w in finals[0].channel.alternatives[0].words] == HEARD.split()
          and finals[0].speech_final is True, finals)
    check("listen socket: Metadata last", types[-1:] == ["Metadata"] and got[-1].duration > 0.9, types)
    check("listen socket: closed normally", closed and not errors, errors or "still open")


def speaking(c):
    got, errors = [], []
    flushed = threading.Event()
    with c.speak.v1.connect(model="aura-2-thalia-en", encoding="linear16", sample_rate="16000") as conn:
        conn.on(EventType.MESSAGE, lambda m: getattr(m, "type", None) == "Flushed" and flushed.set())
        listening = listen_to(conn, got, errors)
        conn.send_text(SpeakV1Text(text="Hello there."))
        conn.send_flush()
        flushed.wait(10)   # then Close, answered or not, for the checks below to report
        conn.send_close()
        listening.join(10)
        closed = not listening.is_alive()
    audio = b"".join(m for m in got if isinstance(m, bytes))
    types = [getattr(m, "type", None) for m in got if not isinstance(m, bytes)]
    check("speak socket: Metadata first", types[:1] == ["Metadata"] and bool(got[0].request_id), types)
    # The scripted engine speaks 0.25 s, at the rate asked for: linear16 at 16 kHz is 2 bytes a sample.
    check("speak socket: audio at 16 kHz", len(audio) == 2 * 16_000 // 4, len(audio))
    check("speak socket: Flushed", any(getattr(m, "type", None) == "Flushed" and m.sequence_id == 0 for m in got),
          types)
    check("speak socket: closed normally", closed and not errors, errors or "still open")


def speak_rest(c):
    audio = b"".join(c.speak.v1.audio.generate(text="Hello there.", model="aura-2-thalia-en", encoding="linear16",
                                               container="wav", sample_rate=16000))
    # The scripted engine speaks 0.25 s: at 16 kHz, a 44-byte WAV header and 8000 bytes of linear16.
    check("speak: a WAV at 16 kHz", audio[:4] == b"RIFF" and int.from_bytes(audio[24:28], "little") == 16_000
          and len(audio) == 44 + 2 * 16_000 // 4, (audio[:4], len(audio)))


def manage(c):
    projects = c.manage.v1.projects.list().projects
    check("projects: one", len(projects) == 1, projects)
    project = projects[0].project_id
    made = c.manage.v1.projects.keys.create(project, comment="compat", scopes=["member"], tags=["sdk"])
    check("keys: created", bool(made.key) and bool(made.api_key_id) and made.comment == "compat", made)
    listed = c.manage.v1.projects.keys.list(project).api_keys
    check("keys: listed", any(k.api_key.api_key_id == made.api_key_id for k in listed), listed)
    one = c.manage.v1.projects.keys.get(project, made.api_key_id)
    check("keys: one", one.item.member.api_key.api_key_id == made.api_key_id, one)

    member = client(api_key=made.key)
    prerecorded(member, "member key")
    try:
        member.manage.v1.projects.keys.list(project)
        check("member key: refused the keys", False, "listed them")
    except ApiError as e:
        check("member key: refused the keys", e.status_code == 403, e.status_code)

    token = member.auth.v1.tokens.grant(ttl_seconds=60)
    check("token: granted", bool(token.access_token) and token.expires_in > 0, token)
    prerecorded(client(access_token=token.access_token), "token")

    usage = c.manage.v1.projects.usage.breakdown.get(project, grouping="accessor")
    mine = [r for r in usage.results if r.grouping.accessor == made.api_key_id]
    check("usage: per key", len(mine) == 1 and mine[0].requests == 2 and mine[0].hours > 0, usage.results)

    gone = c.manage.v1.projects.keys.delete(project, made.api_key_id)
    check("keys: deleted", bool(gone.message), gone)
    try:
        member.listen.v1.media.transcribe_file(request=wav(0.5), model="nova-3")
        check("deleted key: refused", False, "transcribed")
    except ApiError as e:
        check("deleted key: refused", e.status_code == 401, e.status_code)


def main():
    c = client(api_key=KEY)
    try:
        client(api_key="wrong").listen.v1.media.transcribe_file(request=wav(0.5), model="nova-3")
        check("wrong key: refused", False, "transcribed")
    except ApiError as e:
        check("wrong key: refused", e.status_code == 401, e.status_code)
    prerecorded(c, "master key")
    streaming(c)
    speaking(c)
    speak_rest(c)
    manage(c)
    print(f"{len(failures)} failed" if failures else "all passed")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
