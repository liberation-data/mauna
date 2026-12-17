// OpenAI's JavaScript SDK, run against a Mauna's Realtime API as a client of OpenAI's would run it.
//
// MAUNA_URL is the Mauna, MAUNA_KEY its master key, and MAUNA_HEARD what its scripted engine hears in any audio. Prints
// a line per check and exits 1 if any fails. Nothing here calls OpenAI: the clients' base URLs are the Mauna.
//
// The SDK's event types are TypeScript's, checked when an app is compiled; at run time it only parses the JSON and
// dispatches on `type`. So each check names the fields, and their types, that the SDK's type for the event requires.

import OpenAI from "openai";
import { OpenAIRealtimeWS } from "openai/realtime/ws";

const URL = process.env.MAUNA_URL;
const KEY = process.env.MAUNA_KEY;
const HEARD = process.env.MAUNA_HEARD;
const RATE = 24000;
const WAIT = 10000; // ms for any one event: a Mauna that doesn't answer fails the check rather than hanging the run

const failures = [];

function check(name, ok, detail) {
  console.log((ok ? "ok   " : "FAIL ") + name + (ok || detail === undefined ? "" : `: ${JSON.stringify(detail)}`));
  if (!ok) failures.push(name);
}

// maxRetries 0: a refusal is reported, not retried.
const rest = (key) => new OpenAI({ apiKey: key, baseURL: `${URL}/v1`, maxRetries: 0 });
// The SDK's realtime URL is wss: unless the base URL is ws: itself, and Mauna here is plain HTTP on loopback.
const realtime = (key) => new OpenAI({ apiKey: key, baseURL: `${URL.replace(/^http/, "ws")}/v1`, maxRetries: 0 });

function pcm(seconds) {
  const n = Math.floor(RATE * seconds);
  const out = Buffer.alloc(2 * n);
  for (let i = 0; i < n; i++) out.writeInt16LE(Math.round(6000 * Math.sin((2 * Math.PI * 220 * i) / RATE)), 2 * i);
  return out;
}

const str = (v) => typeof v === "string";
const int = (v) => Number.isInteger(v);

/**
 * Opens a transcription session through the SDK and collects its events in order, `error` included (which the SDK
 * delivers as an OpenAIRealtimeError carrying the event's `error`). `next(type)` takes the next event of that type, waiting
 * for it if it hasn't come; `all` keeps every event in order.
 */
async function connect(key) {
  const rt = new OpenAIRealtimeWS({ intent: "transcription" }, realtime(key));
  const events = []; // not yet taken by next()
  const all = []; // every one, in order
  const waiting = [];
  const deliver = (event) => {
    all.push(event);
    events.push(event);
    const i = waiting.findIndex((w) => w.type === event.type);
    if (i >= 0) waiting.splice(i, 1)[0].resolve(event);
  };
  rt.on("event", (event) => { if (event.type !== "error") deliver(event); });
  rt.on("error", (err) => deliver(err.error ? { type: "error", error: err.error, event_id: err.event_id, sdk: err }
    : { type: "sdk-error", message: String(err.message ?? err) }));
  const seen = (type) => events.findIndex((e) => e.type === type);
  const next = (type) => {
    const i = seen(type);
    if (i >= 0) return Promise.resolve(events.splice(i, 1)[0]);
    return new Promise((resolve) => {
      const w = { type, resolve };
      waiting.push(w);
      setTimeout(() => {
        const i = waiting.indexOf(w);
        if (i >= 0) waiting.splice(i, 1);
        resolve(null);
      }, WAIT);
    }).then((e) => { if (e) events.splice(events.indexOf(e), 1); return e; });
  };
  await new Promise((resolve, reject) => {
    rt.socket.once("open", resolve);
    rt.socket.once("error", reject);
  });
  return { rt, next, events, all };
}

function closed(rt) {
  return new Promise((resolve) => {
    rt.socket.once("close", (code) => resolve(code));
    rt.close();
  });
}

const transcription = (s) => s?.type === "transcription";
const pcm24k = (s) => s?.audio?.input?.format?.type === "audio/pcm" && s.audio.input.format.rate === RATE;

async function created(next, label) {
  const e = await next("session.created");
  check(`${label}: session.created, a transcription session`, str(e?.event_id) && transcription(e.session), e);
}

async function session() {
  const { rt, next, events, all } = await connect(KEY);
  await created(next, "master key");

  rt.send({
    type: "session.update", session: {
      type: "transcription", audio: { input: {
        format: { type: "audio/pcm", rate: RATE }, transcription: { model: "gpt-4o-transcribe" }, turn_detection: null,
      } },
    },
  });
  const updated = await next("session.updated");
  check("session.updated: pcm at 24 kHz, manual turns", str(updated?.event_id) && transcription(updated.session)
    && pcm24k(updated.session) && updated.session.audio.input.turn_detection === null
    && updated.session.audio.input.transcription?.model === "gpt-4o-transcribe", updated);

  const audio = pcm(1.0);
  const step = (2 * RATE) / 5; // 200 ms an event, as a live client sends
  for (let i = 0; i < audio.length; i += step) {
    rt.send({ type: "input_audio_buffer.append", audio: audio.subarray(i, i + step).toString("base64") });
  }
  rt.send({ type: "input_audio_buffer.commit" });

  const committed = await next("input_audio_buffer.committed");
  const completed = await next("conversation.item.input_audio_transcription.completed");
  const deltas = all.filter((e) => e.type === "conversation.item.input_audio_transcription.delta");
  const item = committed?.item_id;
  check("input_audio_buffer.committed: an item", str(committed?.event_id) && str(item)
    && (committed.previous_item_id === undefined || committed.previous_item_id === null
      || str(committed.previous_item_id)), committed);
  check("transcription deltas for the item", deltas.length > 0 && deltas.every((d) => str(d.event_id)
    && d.item_id === item && d.content_index === 0 && str(d.delta) && d.delta.length > 0), deltas);
  check("transcription completed: the transcript heard", str(completed?.event_id) && completed.transcript === HEARD
    && completed.item_id === item && completed.content_index === 0
    && HEARD.startsWith(deltas.map((d) => d.delta).join("")), completed);
  check("transcription completed: usage in seconds", completed?.usage?.type === "duration"
    && typeof completed.usage.seconds === "number" && Math.abs(completed.usage.seconds - 1.0) < 0.05, completed?.usage);

  // Not one of the SDK's client events: sent as an app would send an event its version doesn't know yet.
  rt.send({ type: "mauna.compat.unknown", event_id: "event_compat_1" });
  const error = await next("error");
  check("an unknown event: error", str(error?.event_id) && str(error.error?.type) && str(error.error.message)
    && error.error.type === "invalid_request_error" && error.error.event_id === "event_compat_1", error);

  // A conversation's events are phase 2: a transcription session refuses them, and stays open.
  rt.send({ type: "response.create" });
  const refused = await next("error");
  check("response.create: error", refused?.error?.type === "invalid_request_error", refused);
  rt.send({ type: "input_audio_buffer.commit" }); // nothing to commit: answered, so the socket is still open
  const empty = await next("error");
  check("still open after errors", empty?.error?.code === "input_audio_buffer_commit_empty", empty);
  const strays = events.filter((e) => e.type === "sdk-error");
  check("no SDK errors", strays.length === 0, strays);
  check("closed normally", (await closed(rt)) === 1000);
}

async function clientSecret() {
  const secret = await rest(KEY).realtime.clientSecrets.create({
    expires_after: { anchor: "created_at", seconds: 60 },
    session: { type: "transcription", audio: { input: { format: { type: "audio/pcm", rate: RATE } } } },
  });
  const now = Math.floor(Date.now() / 1000);
  check("client secret: value and expires_at", str(secret?.value) && secret.value !== KEY && int(secret.expires_at)
    && now - 1 <= secret.expires_at && secret.expires_at <= now + 61, secret);
  const s = secret?.session;
  check("client secret: its session", str(s?.id) && str(s.object) && transcription(s) && pcm24k(s), s);

  const { rt, next } = await connect(secret.value);
  await created(next, "client secret");
  await closed(rt);
}

await session();
await clientSecret();
console.log(failures.length ? `${failures.length} failed` : "all passed");
process.exit(failures.length ? 1 : 0);
