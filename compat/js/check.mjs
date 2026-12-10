// Deepgram's JavaScript SDK, run against a Mauna as a Deepgram client would run it.
//
// MAUNA_URL is the Mauna, MAUNA_KEY its master key, and MAUNA_HEARD what its scripted engine hears in any audio. Prints
// a line per check and exits 1 if any fails. Each check names the fields it needs rather than trusting a parse.

import { DeepgramClient, DeepgramError } from "@deepgram/sdk";

const URL = process.env.MAUNA_URL;
const KEY = process.env.MAUNA_KEY;
const HEARD = process.env.MAUNA_HEARD;
const RATE = 16000;

const failures = [];

function check(name, ok, detail) {
  console.log((ok ? "ok   " : "FAIL ") + name + (ok || detail === undefined ? "" : `: ${JSON.stringify(detail)}`));
  if (!ok) failures.push(name);
}

function client(auth) {
  return new DeepgramClient({ baseUrl: URL, ...auth });
}

function pcm(seconds) {
  const n = Math.floor(RATE * seconds);
  const out = Buffer.alloc(2 * n);
  for (let i = 0; i < n; i++) out.writeInt16LE(Math.round(6000 * Math.sin((2 * Math.PI * 220 * i) / RATE)), 2 * i);
  return out;
}

function wav(seconds) {
  const data = pcm(seconds);
  const h = Buffer.alloc(44);
  h.write("RIFF", 0);
  h.writeUInt32LE(36 + data.length, 4);
  h.write("WAVEfmt ", 8);
  h.writeUInt32LE(16, 16);
  h.writeUInt16LE(1, 20);
  h.writeUInt16LE(1, 22);
  h.writeUInt32LE(RATE, 24);
  h.writeUInt32LE(2 * RATE, 28);
  h.writeUInt16LE(2, 32);
  h.writeUInt16LE(16, 34);
  h.write("data", 36);
  h.writeUInt32LE(data.length, 40);
  return Buffer.concat([h, data]);
}

async function refused(name, status, call) {
  try {
    await call();
    check(name, false, "it was answered");
  } catch (e) {
    check(name, e instanceof DeepgramError && e.statusCode === status, e.statusCode ?? String(e));
  }
}

async function prerecorded(c, label) {
  const r = await c.listen.v1.media.transcribeFile(wav(1.0), { model: "nova-3", punctuate: true });
  const text = r.results?.channels?.[0]?.alternatives?.[0]?.transcript;
  check(`${label}: pre-recorded transcript`, text === HEARD, text);
  check(`${label}: pre-recorded metadata`, !!r.metadata?.request_id && r.metadata.duration > 0, r.metadata);
}

/**
 * Runs a socket to its close (each is opened with reconnectAttempts: 0, so a close is the end), collecting every
 * message; `drive` sends, once it is open, and may wait for a message of a type with `arrival(type)`. Gives the
 * messages and the close, or null if the server hadn't closed in 10 s. One handler an event: a second `on` would
 * replace the first.
 */
async function session(connection, drive) {
  const got = [];
  const waiting = [];
  const arrival = (type) => new Promise((resolve) => waiting.push({ type, resolve }));
  const closed = new Promise((resolve) => connection.on("close", resolve));
  connection.on("message", (m) => {
    got.push(m);
    for (const w of waiting) if (m?.type === w.type) w.resolve();
  });
  connection.on("error", (e) => got.push({ type: "SocketError", error: String(e) }));
  connection.connect();
  await connection.waitForOpen();
  await drive(connection, arrival);
  const close = await Promise.race([closed, new Promise((resolve) => setTimeout(() => resolve(null), 10000))]);
  return { got, close };
}

async function streaming(c) {
  const connection = await c.listen.v1.connect({
    model: "nova-3", encoding: "linear16", sample_rate: String(RATE), interim_results: "true", vad_events: "true",
    reconnectAttempts: 0,
  });
  const { got, close } = await session(connection, async (conn) => {
    const audio = pcm(1.0);
    for (let i = 0; i < audio.length; i += 3200) conn.sendMedia(audio.subarray(i, i + 3200));
    conn.sendCloseStream({ type: "CloseStream" });
  });
  const types = got.map((m) => m.type);
  check("listen socket: SpeechStarted", types.includes("SpeechStarted"), types);
  const results = got.filter((m) => m.type === "Results");
  const finals = results.filter((m) => m.is_final);
  check("listen socket: interim Results", results.some((m) => m.is_final === false), types);
  const alt = finals[0]?.channel?.alternatives?.[0];
  check("listen socket: a final Results with the words", finals.length === 1 && alt.transcript === HEARD
    && alt.words.map((w) => w.word).join(" ") === HEARD && finals[0].speech_final === true, finals);
  check("listen socket: Metadata last", types.at(-1) === "Metadata" && got.at(-1).duration > 0.9, types);
  check("listen socket: closed normally", close?.code === 1000, close?.code ?? "still open");
}

async function speaking(c) {
  const connection = await c.speak.v1.connect({
    model: "aura-2-thalia-en", encoding: "linear16", sample_rate: "16000", reconnectAttempts: 0,
  });
  const { got, close } = await session(connection, async (conn, arrival) => {
    // Close once the flush is answered, or after 10 s without it, for the checks below to report.
    const flushed = arrival("Flushed");
    conn.sendText({ type: "Speak", text: "Hello there." });
    conn.sendFlush({ type: "Flush" });
    await Promise.race([flushed, new Promise((resolve) => setTimeout(resolve, 10000))]);
    conn.sendClose({ type: "Close" });
  });
  const isAudio = (m) => m instanceof Blob || m instanceof ArrayBuffer || ArrayBuffer.isView(m);
  const sizes = got.filter(isAudio).map((m) => m.size ?? m.byteLength);
  const messages = got.filter((m) => !isAudio(m));
  const types = messages.map((m) => m.type);
  check("speak socket: Metadata first", types[0] === "Metadata" && !!messages[0].request_id, types);
  // The scripted engine speaks 0.25 s, at the rate asked for: linear16 at 16 kHz is 2 bytes a sample.
  check("speak socket: audio at 16 kHz", sizes.reduce((a, b) => a + b, 0) === (2 * 16000) / 4, sizes);
  check("speak socket: Flushed", messages.some((m) => m.type === "Flushed" && m.sequence_id === 0), messages);
  check("speak socket: closed normally", close?.code === 1000, close?.code ?? "still open");
}

async function speakRest(c) {
  const response = await c.speak.v1.audio.generate({
    text: "Hello there.", model: "aura-2-thalia-en", encoding: "linear16", container: "wav", sample_rate: 16000,
  });
  const audio = Buffer.from(await response.arrayBuffer());
  // The scripted engine speaks 0.25 s: at 16 kHz, a 44-byte WAV header and 8000 bytes of linear16.
  check("speak: a WAV at 16 kHz", audio.toString("ascii", 0, 4) === "RIFF" && audio.readUInt32LE(24) === 16000
    && audio.length === 44 + (2 * 16000) / 4, [audio.toString("ascii", 0, 4), audio.length]);
}

async function manage(c) {
  const { projects } = await c.manage.v1.projects.list();
  check("projects: one", projects?.length === 1, projects);
  const project = projects[0].project_id;
  const made = await c.manage.v1.projects.keys.create(project, { comment: "compat", scopes: ["member"], tags: ["sdk"] });
  check("keys: created", !!made.key && !!made.api_key_id && made.comment === "compat", made);
  const listed = await c.manage.v1.projects.keys.list(project);
  check("keys: listed", listed.api_keys.some((k) => k.api_key.api_key_id === made.api_key_id), listed);
  const one = await c.manage.v1.projects.keys.get(project, made.api_key_id);
  check("keys: one", one.item?.member?.api_key?.api_key_id === made.api_key_id, one);

  const member = client({ apiKey: made.key });
  await prerecorded(member, "member key");
  await refused("member key: refused the keys", 403, () => member.manage.v1.projects.keys.list(project));

  const token = await member.auth.v1.tokens.grant({ ttl_seconds: 60 });
  check("token: granted", !!token.access_token && token.expires_in > 0, token);
  await prerecorded(client({ accessToken: token.access_token }), "token");

  const usage = await c.manage.v1.projects.usage.breakdown.get(project, { grouping: "accessor" });
  const mine = usage.results.filter((r) => r.grouping?.accessor === made.api_key_id);
  check("usage: per key", mine.length === 1 && mine[0].requests === 2 && mine[0].hours > 0, usage.results);

  const gone = await c.manage.v1.projects.keys.delete(project, made.api_key_id);
  check("keys: deleted", !!gone.message, gone);
  await refused("deleted key: refused", 401,
    () => member.listen.v1.media.transcribeFile(wav(0.5), { model: "nova-3" }));
}

const c = client({ apiKey: KEY });
await refused("wrong key: refused", 401,
  () => client({ apiKey: "wrong" }).listen.v1.media.transcribeFile(wav(0.5), { model: "nova-3" }));
await prerecorded(c, "master key");
await streaming(c);
await speaking(c);
await speakRest(c);
await manage(c);
console.log(failures.length ? `${failures.length} failed` : "all passed");
process.exit(failures.length ? 1 : 0);
