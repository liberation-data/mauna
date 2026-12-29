// The demo end to end with no browser and no one at the microphone, for a nightly run: the app's own Session, with
// its own voice (Mauna's speak socket, played on a clock instead of speakers) and an ear that streams the guest's five
// lines, fixed WAV files, into Mauna's listen socket in real time, as the microphone would. The guest cuts in as she
// says the Presidential Suite's price and as she asks for another card, timed as the dry run times them, and answers
// her question about the card on file in the quiet after it. Exits 1, saying why, if anything is off:
//
// - a guest line heard other than as the script (or AS_HEARD) has it;
// - a cut-in not cutting her off after the suite's price or as she asks for another card, or the answer to "on file?"
//   cutting her off; other than four replies from her, or an error shown;
// - the booking: not two nights from a Friday in the Presidential Suite with all four extras, declined at $11,300;
// - the call not ended by the goodbye;
// - with TIMING=1 (only on a GPU no other job is using): her first audio later than its limit (LIMITS: 3.0 s after
//   the guest stopped for a plain reply, 4.0 s for one that calls a tool, 5.0 s after she begins the charge for the
//   reply after it);
// - her speech not heard back word for word: each reply she finished, transcribed by Mauna's listen.
//
// Start Mauna and a Fornax4j server with a chat model (README), then:
//
//   MAUNA_URL=http://127.0.0.1:54155 FORNAX_URL=http://127.0.0.1:54154 npm run e2e
//
// The guest's lines are e2e/guest-1.wav to guest-5.wav, said by Kokoro in a voice of its own (am_michael). RENDER=1
// makes them again, through Mauna's speak, and checks each is heard back as written.

import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { cpus, loadavg } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { DeepgramClient } from '@deepgram/sdk'
import { total } from '../src/booking.ts'
import { replyTimelines, timedChat } from './chat-timing.ts'
import type { ChatSpan } from './chat-timing.ts'
import { fornaxChat } from '../src/chat.ts'
import { now } from '../src/cues.ts'
import type { Cue, CueName } from '../src/cues.ts'
import { REPLY_TAIL_MS, Session } from '../src/session.ts'
import type { Ear, EarHandlers, Listening } from '../src/session.ts'
import { AS_HEARD, EXPECTED_TOTAL, SCRIPT } from '../src/script.ts'
import { TurnText } from '../src/turn-text.ts'
import { MaunaVoice } from '../src/voice.ts'
import type { Playback } from '../src/voice.ts'

const MAUNA = process.env.MAUNA_URL ?? 'http://127.0.0.1:54155'
const KEY = process.env.MAUNA_KEY ?? 'local'
const FORNAX = process.env.FORNAX_URL ?? 'http://127.0.0.1:54154'
const LISTEN_MODEL = process.env.LISTEN_MODEL ?? 'whisper-large-v3-turbo'
const CHAT_MODEL = process.env.CHAT_MODEL ?? 'qwen3-4b'
const VOICE = process.env.VOICE ?? 'kokoro-af_heart'
const SPEED = Number(process.env.SPEED || 1.15)
const ENDPOINTING = Number(process.env.ENDPOINTING || 500)
const GUEST_VOICE = process.env.GUEST_VOICE ?? 'kokoro-am_michael'
const TIMING = process.env.TIMING === '1'
/**
 * How long her first audio may take, by the kind of reply (TIMING=1). Limits to catch a regression, not targets: each
 * is about the worst measured on a quiet CPU plus a margin, or the target where it is met.
 *
 * - plain: a reply with no tool call, from the guest's speech ending. 3.0 s, met (1.6 s measured).
 * - tool: a reply that needs a tool (her first, with the rooms looked up for her before it rather than by her, and
 *   pricing the stay), from the guest's speech ending: 4.0 s; 1.9–2.0 s and 3.6–3.7 s measured. While she prices the stay,
 *   Mauna's working sound plays from when she begins the call, about 1.8 s after the guest stops.
 * - charge: the reply after the card is charged, from when she begins the charge (and Mauna's working sound with it) to
 *   her first audio after it: 5.0 s, the bound it had when the app played its own typing sound for at least 1.5 s and
 *   allowed 3.5 s after that (2.4 s from the charge's start measured then).
 */
export const LIMITS = { plain: 3000, tool: 4000, charge: 5000 } as const
/** The kind of each of her four replies, in the script's order. */
export const REPLY_KINDS = ['tool', 'plain', 'tool', 'charge'] as const

/**
 * The charge's reply: from the charge's 'processing-started', as she begins the call where the chat server streams it
 * and Mauna's working sound is asked for, to her first audio after the charge, not the working sound's, which is when
 * she stops typing ('processing-ended'); null if either is missing. ('speech-started' can't be used: it is the reply's
 * first audio, before the charge if she spoke first.)
 */
export function chargeLatency(cues: readonly Cue[]): number | null {
    const started = cues.find((c) => c.cue === 'processing-started' && c.what === 'charge')
    const ended = started && cues.find((c) => c.cue === 'processing-ended' && c.t >= started.t)
    return started && ended ? ended.t - started.t : null
}

/**
 * Each reply's time to her first audio, against its limit: the session's latencies (from the guest's speech ending),
 * but for the charge, `chargeMs` (chargeLatency).
 */
export function latencyChecks(latencies: readonly number[], chargeMs: number | null): { reply: number; kind: string; ms: number; limit: number }[] {
    return REPLY_KINDS.map((kind, i) => ({
        reply: i + 1,
        kind,
        ms: kind === 'charge' ? (chargeMs ?? Number.POSITIVE_INFINITY) : (latencies[i] ?? Number.POSITIVE_INFINITY),
        limit: LIMITS[kind],
    }))
}
const LINES_DIR = join(dirname(fileURLToPath(import.meta.url)), '..', 'e2e')
const RATE = 24000
/** When the guest cuts in: the line starts this long after she says the word cut in on (the dry run's). */
const CUT_IN_AFTER_MS = 400
/**
 * When the guest answers her question: the tap this long before the end of the reply's audio, halfway into the last
 * REPLY_TAIL_MS that the app takes as an answer rather than a cut-in. Timed from the end of her audio, which the clock
 * plays to the millisecond, not from Whisper's time for "file?", which moves by over 100 ms from run to run on the same
 * audio, and with it the answer across that edge (#93).
 */
const ANSWER_BEFORE_END_MS = REPLY_TAIL_MS / 2
/** From a tap to the guest's line starting, as in the dry run: the app starts listening, then the guest speaks. */
const LINE_LEAD_MS = 280
/** A breath between her reply ending and the guest's next line, when the guest doesn't cut in. */
const PAUSE_MS = 1300
/** The longest any one step may take before the run is called stuck. */
const STEP_MS = 90_000
const AUTH = { Authorization: `Token ${KEY}` }

const failures: string[] = []
function check(ok: boolean, what: string): void {
    console.log(`  ${ok ? 'ok  ' : 'FAIL'} ${what}`)
    if (!ok) failures.push(what)
}

/** Words to compare, as speech recognition may write them: lower case, no punctuation, figures without commas. */
export function words(text: string): string {
    return text
        .toLowerCase()
        .replace(/[’‘]/g, "'")
        .replace(/(\d),(\d)/g, '$1$2')
        .replace(/[^a-z0-9' ]+/g, ' ')
        .replace(/\s+/g, ' ')
        .trim()
}

// ---- the guest's lines ----

function wavPath(line: number): string {
    return join(LINES_DIR, `guest-${line + 1}.wav`)
}

/**
 * A mono linear16 WAV's samples, at RATE (`what` names it in errors). A data chunk sized past the end, as a streamed
 * WAV's may be, is read to the end; an odd last byte is dropped.
 */
export function readWav(bytes: Buffer, what: string): Int16Array {
    if (bytes.length < 44 || bytes.toString('ascii', 0, 4) !== 'RIFF' || bytes.readUInt16LE(22) !== 1 || bytes.readUInt32LE(24) !== RATE || bytes.readUInt16LE(34) !== 16)
        throw new Error(`${what}: not mono 16-bit linear PCM at ${RATE} Hz`)
    let at = 12
    while (at + 8 <= bytes.length) {
        const id = bytes.toString('ascii', at, at + 4)
        const size = bytes.readUInt32LE(at + 4)
        if (id === 'data') {
            const length = Math.min(size, bytes.length - at - 8)
            return new Int16Array(bytes.buffer.slice(bytes.byteOffset + at + 8, bytes.byteOffset + at + 8 + length - (length % 2)))
        }
        at += 8 + size + (size % 2)
    }
    throw new Error(`${what}: no data chunk`)
}

export function wav(samples: Int16Array): Buffer {
    const header = Buffer.alloc(44)
    header.write('RIFF', 0, 'ascii')
    header.writeUInt32LE(36 + samples.byteLength, 4)
    header.write('WAVEfmt ', 8, 'ascii')
    header.writeUInt32LE(16, 16)
    header.writeUInt16LE(1, 20)
    header.writeUInt16LE(1, 22)
    header.writeUInt32LE(RATE, 24)
    header.writeUInt32LE(RATE * 2, 28)
    header.writeUInt16LE(2, 32)
    header.writeUInt16LE(16, 34)
    header.write('data', 36, 'ascii')
    header.writeUInt32LE(samples.byteLength, 40)
    return Buffer.concat([header, Buffer.from(samples.buffer, samples.byteOffset, samples.byteLength)])
}

/** What Mauna's listen hears in a recording, with each word's start and end, in seconds. */
async function transcribe(samples: Int16Array): Promise<{ text: string; words: { word: string; start: number; end: number }[] }> {
    const response = await fetch(`${MAUNA}/v1/listen?model=${encodeURIComponent(LISTEN_MODEL)}&language=en&punctuate=true&smart_format=true`, {
        method: 'POST',
        headers: { 'Content-Type': 'audio/wav', ...AUTH },
        body: new Uint8Array(wav(samples)),
        signal: AbortSignal.timeout(STEP_MS),
    })
    if (!response.ok) throw new Error(`listen: ${response.status} ${await response.text()}`)
    type Word = { word: string; punctuated_word?: string; start: number; end: number }
    const answer = (await response.json()) as { results?: { channels?: { alternatives?: { transcript?: string; words?: Word[] }[] }[] } }
    const alternative = answer.results?.channels?.[0]?.alternatives?.[0]
    return { text: alternative?.transcript ?? '', words: (alternative?.words ?? []).map((w) => ({ word: w.punctuated_word ?? w.word, start: w.start, end: w.end })) }
}

/** Text said by Mauna's speak in a voice (at a pace, if given), as a WAV at RATE. */
async function speak(text: string, model: string, speed?: number): Promise<Buffer> {
    const pace = speed === undefined ? '' : `&speed=${speed}`
    const response = await fetch(`${MAUNA}/v1/speak?model=${encodeURIComponent(model)}&encoding=linear16&container=wav&sample_rate=${RATE}${pace}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', ...AUTH },
        body: JSON.stringify({ text }),
        signal: AbortSignal.timeout(STEP_MS),
    })
    if (!response.ok) throw new Error(`speak: ${response.status} ${await response.text()}`)
    return Buffer.from(await response.arrayBuffer())
}

/** Says each line in the guest's voice through Mauna's speak, checks it is heard as written, and writes it. */
async function render(): Promise<void> {
    mkdirSync(LINES_DIR, { recursive: true })
    for (let line = 0; line < SCRIPT.length; line++) {
        const audio = await speak(SCRIPT[line], GUEST_VOICE)
        writeFileSync(wavPath(line), audio)
        const heard = (await transcribe(readWav(audio, wavPath(line)))).text
        check(heardAsWritten(line, heard), `guest line ${line + 1} renders as written: "${heard}"`)
    }
}

/** Whether a guest line was heard as the script has it, or as AS_HEARD allows. */
export function heardAsWritten(line: number, heard: string): boolean {
    return [SCRIPT[line], AS_HEARD[line]].some((s) => s !== undefined && words(s) === words(heard))
}

// ---- the ear: the guest's lines, streamed as the microphone would ----

/**
 * Plays the next line into Mauna's listen socket at each listen, in real time from the tap, as the app's ear sends
 * the microphone: LINE_LEAD_MS of quiet, the line, then silence until the turn ends; what is "said" while the socket
 * opens is kept and sent once it is open. Its socket options are the app's (src/ear.ts).
 */
class WavEar implements Ear {
    private readonly client = new DeepgramClient({ apiKey: KEY, baseUrl: MAUNA })
    private readonly lines: readonly Int16Array[]
    private next = 0

    constructor(lines: readonly Int16Array[]) {
        this.lines = lines
    }

    /** How many lines have been played. */
    get played(): number {
        return this.next
    }

    async listen(handlers: EarHandlers): Promise<Listening> {
        const said = this.lines[this.next++]
        if (!said) throw new Error('the guest has no more lines')
        const line = new Int16Array(Math.round((LINE_LEAD_MS / 1000) * RATE) + said.length)
        line.set(said, line.length - said.length)
        const started = now()
        let sent = 0
        let socket: Awaited<ReturnType<DeepgramClient['listen']['v1']['connect']>> | null = null
        const pending: ArrayBuffer[] = []
        let done = false
        // Every 20 ms, the audio due by now: the line, then silence, as a microphone goes on after the guest stops.
        const pump = setInterval(() => {
            const due = Math.floor(((now() - started) / 1000) * RATE)
            if (due <= sent) return
            const chunk = new Int16Array(due - sent)
            if (sent < line.length) chunk.set(line.subarray(sent, Math.min(due, line.length)))
            sent = due
            if (socket) socket.sendMedia(chunk.buffer)
            else pending.push(chunk.buffer)
        }, 20)
        const open = await this.client.listen.v1.connect({
            model: LISTEN_MODEL,
            language: 'en',
            encoding: 'linear16',
            sample_rate: RATE,
            channels: 1,
            punctuate: 'true',
            smart_format: 'true',
            interim_results: 'true',
            endpointing: ENDPOINTING,
            utterance_end_ms: 1000,
            vad_events: 'true',
            reconnectAttempts: 0,
        } as never)
        const text = new TurnText()
        const end = (error?: Error) => {
            if (done) return
            done = true
            clearInterval(pump)
            try {
                if (!error) open.sendCloseStream({ type: 'CloseStream' })
            } catch {
                // Already closed.
            }
            setTimeout(() => open.close(), 2000)
            if (error) handlers.onError(error)
            else handlers.onHeard(text.final(), started + text.endsAt() * 1000)
        }
        open.on('message', (message: unknown) => {
            if (done) return
            const verdict = text.add(message)
            if (verdict === 'partial') handlers.onPartial(text.sofar())
            if (verdict === 'ended') end()
        })
        open.on('close', () => end(done ? undefined : new Error('the listen socket closed')))
        open.on('error', (error: Error) => end(error))
        open.connect()
        await open.waitForOpen()
        for (const chunk of pending.splice(0)) open.sendMedia(chunk)
        socket = open
        return {
            finish: () => {
                if (done) return
                if (text.final() || text.sofar()) {
                    text.finishing()
                    open.sendFinalize({ type: 'Finalize' })
                } else end()
            },
            cancel: () => {
                done = true
                clearInterval(pump)
                open.close()
            },
        }
    }
}

// ---- the voice's speakers: a clock, and what was played on it ----

/**
 * Plays nothing: keeps time as speakers would, and keeps each reply's speech as it was scheduled. Mauna's working sound
 * isn't kept: what is kept is heard back as her words.
 */
export class ClockPlayback implements Playback {
    private readonly zero = performance.now()
    /** The audio scheduled since the last take, with when each part plays. */
    private scheduled: { samples: Int16Array; at: number }[] = []
    private stoppedAt: number | null = null

    get currentTime(): number {
        return (performance.now() - this.zero) / 1000
    }

    play(samples: Int16Array, at: number, filler = false): number {
        if (!filler) this.scheduled.push({ samples, at })
        return at + samples.length / RATE
    }

    stopAll(): void {
        this.stoppedAt = this.currentTime
    }

    /** What was played since the last take, in order, cut where it was stopped; then starts afresh. */
    take(): Int16Array {
        const parts = this.scheduled
            .sort((a, b) => a.at - b.at)
            .map((p) => (this.stoppedAt === null ? p.samples : p.samples.subarray(0, Math.max(0, Math.round((this.stoppedAt - p.at) * RATE)))))
        this.scheduled = []
        this.stoppedAt = null
        const all = new Int16Array(parts.reduce((n, p) => n + p.length, 0))
        let at = 0
        for (const p of parts) {
            all.set(p, at)
            at += p.length
        }
        return all
    }
}

// ---- the call ----

/** Waits for a cue after `after` (wall-clock ms), or fails the run after STEP_MS. */
function cue(cues: Cue[], name: CueName, after: number): Promise<Cue> {
    const until = Date.now() + STEP_MS
    return new Promise((resolve, reject) => {
        const look = setInterval(() => {
            const found = cues.find((c) => c.cue === name && c.t > after)
            if (found) {
                clearInterval(look)
                resolve(found)
            } else if (Date.now() > until) {
                clearInterval(look)
                reject(new Error(`no ${name} cue within ${STEP_MS / 1000} s`))
            }
        }, 10)
    })
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, Math.max(0, ms)))

/**
 * When, in ms from a piece's start, she has said the word cut in on (or `part` of it): the piece said again by
 * Mauna's speak in her voice and timed by Mauna's listen, as the dry run does; else estimated from where it falls in
 * the text (`share`), scaled by the audio's length.
 */
async function wordSaid(piece: string, word: RegExp, part: number, share: number): Promise<number> {
    const samples = readWav(await speak(piece, VOICE, SPEED), 'speak')
    const found = (await transcribe(samples)).words.find((w) => word.test(w.word))
    if (found) return (found.start + part * (found.end - found.start)) * 1000
    return share * (samples.length / RATE) * 1000
}

/** How long a piece's audio is, in ms: the piece said again by Mauna's speak in her voice, as wordSaid has it. */
async function spokenMs(piece: string): Promise<number> {
    return (readWav(await speak(piece, VOICE, SPEED), 'speak').length / RATE) * 1000
}

async function call(lines: Int16Array[]): Promise<void> {
    const cues: Cue[] = []
    const spans: ChatSpan[] = []
    const loadAtStart = loadavg()[0]
    const playback = new ClockPlayback()
    const ear = new WavEar(lines)
    const voice = new MaunaVoice({ url: MAUNA, apiKey: KEY, model: VOICE, speed: SPEED, playback: () => playback })
    const session = new Session({
        ear,
        voice,
        chat: timedChat(fornaxChat(FORNAX, CHAT_MODEL), spans),
        cue: (name, detail = {}) => cues.push({ cue: name, t: now(), ...detail }),
    })
    /** Each reply she finished, its audio and what she said, for hearing back. */
    const finished: { text: string; audio: Int16Array }[] = []
    const replyEnded = async (after: number) => {
        const ended = await cue(cues, 'speech-ended', after)
        const audio = playback.take()
        const desk = session.current.turns.filter((t) => t.who === 'desk').at(-1)
        if (!ended.interrupted && desk) finished.push({ text: desk.text, audio })
        return ended
    }
    const tapWhen = async (name: CueName, after: number, at: (c: Cue) => Promise<number>) => {
        const c = await cue(cues, name, after)
        await sleep(c.t + (await at(c)) - now())
        const left = voice.remainingMs()
        console.log(`  ${name}: tapped ${Math.round(now() - c.t)} ms into the piece, ${left === null ? 'the reply not all in' : `${Math.round(left)} ms of it left`}`)
        session.tap()
        return c
    }

    // 1: a room for Friday. She offers the rooms; the guest cuts in as she says the suite's price.
    let t = now()
    session.tap()
    await tapWhen('price', t, async (c) => (await wordSaid(String(c.piece), /^\$?4,?800/, 1, Number(c.endsAt))) + CUT_IN_AFTER_MS - LINE_LEAD_MS)
    await replyEnded(t)
    // 2: "I'll take it!" Then a breath after her reply.
    t = now()
    await replyEnded(t)
    await sleep(PAUSE_MS)
    // 3: all the extras. She prices them, and asks to put it on the card on file; the guest answers as she finishes,
    // in the quiet after "file?", which must not cut her off.
    t = now()
    session.tap()
    await tapWhen('on-file', t, async (c) => (await spokenMs(String(c.piece))) - ANSWER_BEFORE_END_MS)
    await replyEnded(t)
    // 4: "Yes, please." The card is charged, and declined; the guest cuts in as she asks for another card.
    t = now()
    await tapWhen('another', t, async (c) => (await wordSaid(String(c.piece), /^another/i, 3 / 7, Number(c.endsAt))) + CUT_IN_AFTER_MS - LINE_LEAD_MS)
    await replyEnded(t)
    // 5: "K, thanks, bye!" ends the call.
    await cue(cues, 'call-ended', t)
    await sleep(1000)   // the card's last update, if any, before it is read

    const chargeMs = chargeLatency(cues)
    const load = loadavg()[0]

    const state = session.current
    console.log('the call:')
    for (const turn of state.turns) console.log(`  ${turn.who}: ${turn.text}${turn.cutOff ? ' [cut off]' : ''}`)
    console.log(`  latencies: ${state.latencies.map((l) => `${Math.round(l)} ms`).join(', ')}; the charge's reply after she began it: ${chargeMs === null ? 'none' : `${Math.round(chargeMs)} ms`}`)
    // the CPU's load skews GPU timing on a machine whose CPU and GPU share a power limit: said with the times
    console.log("  where each reply's time went, in ms from the guest's speech ending:")
    for (const line of replyTimelines(cues, spans)) console.log(`    ${line}`)
    console.log(`  CPU load (1-minute average): ${loadAtStart.toFixed(2)} at the start, ${load.toFixed(2)} at the end, ${cpus().length} threads`)
    console.log('checks:')
    check(ear.played === SCRIPT.length, `the guest said all ${SCRIPT.length} lines (${ear.played})`)
    const guest = state.turns.filter((turn) => turn.who === 'guest')
    for (let line = 0; line < SCRIPT.length; line++)
        check(guest[line] !== undefined && heardAsWritten(line, guest[line].text), `line ${line + 1} heard as written: "${guest[line]?.text ?? ''}"`)
    const desk = state.turns.filter((turn) => turn.who === 'desk')
    check(desk[0]?.cutOff === true && /\$4,800/.test(desk[0].text) && /presidential/i.test(desk[0].text), 'the guest cut in on the suite, after its price')
    check(desk[2]?.cutOff !== true && /on file\?$/.test(desk[2]?.text ?? ''), 'the guest answered "on file?", without cutting her off')
    check(desk[3]?.cutOff === true && /another/i.test(desk[3].text), 'the guest cut in on her asking for another card')
    check(state.phase === 'ended', `the goodbye ended the call (${state.phase})`)
    check(state.error === null, `no error shown (${state.error})`)
    const b = state.booking
    check(b.checkIn?.getDay() === 5 && b.nights === 2, `the card: Friday, two nights (${b.checkIn?.toDateString()}, ${b.nights})`)
    check(b.roomId === 'presidential', `the card: the Presidential Suite (${b.roomId})`)
    check(b.addOnIds.length === 4, `the card: all four extras (${b.addOnIds.join(', ')})`)
    check(b.payment === 'declined', `the card: declined (${b.payment})`)
    check(total(b) === EXPECTED_TOTAL, `the card: $${EXPECTED_TOTAL.toLocaleString('en-US')} ($${total(b).toLocaleString('en-US')})`)
    check(state.latencies.length === 4, `she answered four times (${state.latencies.length})`)
    if (TIMING) {
        for (const r of latencyChecks(state.latencies, chargeMs)) {
            const from = r.kind === 'charge' ? 'she began the charge' : 'the guest stopped'
            check(r.ms <= r.limit, `reply ${r.reply} (${r.kind}): first audio ${Math.round(r.ms)} ms after ${from}, at most ${r.limit}`)
        }
    }
    check(finished.length >= 2, `she finished at least two replies, to hear back (${finished.length})`)
    for (const reply of finished) {
        const heard = (await transcribe(reply.audio)).text
        check(words(heard) === words(reply.text), `her speech heard back word for word: "${reply.text}" as "${heard}"`)
    }
}

// Run as a script; imported (by its tests), it only gives its helpers.
if (import.meta.main) {
    if (process.env.RENDER === '1') {
        await render()
    } else {
        const lines = SCRIPT.map((_, line) => {
            if (!existsSync(wavPath(line))) throw new Error(`${wavPath(line)} is missing: RENDER=1 npm run e2e makes the guest's lines`)
            return readWav(readFileSync(wavPath(line)), wavPath(line))
        })
        await call(lines)
    }
    console.log(failures.length === 0 ? 'e2e: all checks passed' : `e2e: ${failures.length} failed`)
    process.exit(failures.length === 0 ? 0 : 1)
}
