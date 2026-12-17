// A dry run of the demo with no one at the microphone: a headless Chromium at phone size plays the guest's five
// lines into the app as its microphone, records the screen and everything said (both voices), and muxes them into
// an MP4. Timed by the app's cues, it cuts in as she says the Presidential Suite's price, and again as she asks for
// another card; once the call has ended it holds a beat, then shows an end card.
//
// Start the server (README), then the app with cues on, then this:
//
//   VITE_CUES=1 CUES_FILE=/tmp/harbour-cues.jsonl npm run dev
//   CUES_FILE=/tmp/harbour-cues.jsonl LINES=1.wav,2.wav,3.wav,4.wav,5.wav OUT=/tmp/dry-run.mp4 \
//     CHROMIUM=/path/to/chrome npm run dry-run
//
// LINES are the guest's lines, in the script's order, as WAV files. COLOR_SCHEME is light (default) or dark. SPEED
// is the voice's pace the app was started with (VITE_SPEED, 1.15 by default). TYPING_SOUND is a sound file to play
// while she charges the card (start the app with VITE_TYPING_SOUND=/__typing-sound); without it, the app's own
// typing sound plays. The clip is muxed with ffmpeg, which must be on the PATH.

import { execFileSync } from 'node:child_process'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { chromium } from 'playwright-core'
import type { Page } from 'playwright-core'
import type { Cue } from '../src/cues.ts'
import { EXPECTED_TOTAL } from '../src/script.ts'

const APP = process.env.APP_URL ?? 'http://localhost:5173'
/**
 * A typing sound file to play while she charges the card, if any: served to the app at /__typing-sound, so start the
 * app with VITE_TYPING_SOUND=/__typing-sound. The file is read where it is; nothing is copied.
 */
const TYPING_SOUND = process.env.TYPING_SOUND || null
const MAUNA = process.env.MAUNA_URL ?? 'http://localhost:54155'
const VOICE = process.env.VOICE ?? 'kokoro-af_heart'
/** The voice's pace, as the app was started with (VITE_SPEED); the app's default is 1.15. */
const SPEED = Number(process.env.SPEED || 1.15)
const CUES_FILE = required('CUES_FILE')
const LINES = required('LINES').split(',')
const OUT = required('OUT')
const CHROMIUM = required('CHROMIUM')
const SCHEME = process.env.COLOR_SCHEME === 'dark' ? 'dark' : 'light'
/** When the guest cuts in: the line starts this long after she says the word cut in on. */
const CUT_IN_AFTER_MS = Number(process.env.CUT_IN_AFTER_MS || 400)
/** A breath between her reply ending and the guest's next line, when the guest doesn't cut in. */
const PAUSE_MS = 1300
/** From a tap to the guest's line starting: the app starts listening, then the line is played 250 ms on. */
const LINE_LEAD_MS = 280
/** The model that times her words, to find when she says the one cut in on. */
const LISTEN_MODEL = process.env.LISTEN_MODEL ?? 'whisper-large-v3-turbo'
const WORK = join(dirname(OUT), 'harbour-light-dry-run')
/** The end card, shown a beat after the call ends. */
const END_CARD = ['Mauna + Fornax4j:', 'speech, voice and reasoning, all on this computer.']
const BEAT_MS = 1000
const END_CARD_MS = 3000

/** When the guest answers her question as she finishes it: the line starts this long after her last word. */
const ANSWER_AFTER_MS = Number(process.env.ANSWER_AFTER_MS || 500)

/**
 * Where the guest comes in on her, by the line it is before: on the cue for the piece she is saying, after the word
 * matched, or after `part` of it ("ano" is three letters of the seven in "another"). A cut-in stops her; an answer
 * comes as she finishes her question, a natural reply's beat after it, and must not cut her off.
 */
const CUT_INS: Record<number, { readonly cue: string; readonly word: RegExp; readonly part: number; readonly what: string; readonly answer?: boolean }> = {
    1: { cue: 'price', word: /^\$?4,?800/, part: 1, what: 'the price' },
    3: { cue: 'on-file', word: /^file/i, part: 1, what: '"file?"', answer: true },
    4: { cue: 'another', word: /^another/i, part: 3 / 7, what: '"ano"' },
}

function required(name: string): string {
    const value = process.env[name]
    if (!value) throw new Error(`${name} is not set: see the top of scripts/dry-run.ts`)
    return value
}

if (LINES.length !== 5) throw new Error('LINES needs the five lines, in order')
mkdirSync(WORK, { recursive: true })
writeFileSync(CUES_FILE, '')

function cues(): Cue[] {
    return readFileSync(CUES_FILE, 'utf8')
        .split('\n')
        .filter(Boolean)
        .map((line) => JSON.parse(line))
}

async function cue(name: string, after: number, timeoutMs = 60000): Promise<Cue> {
    const until = Date.now() + timeoutMs
    for (;;) {
        const found = cues().find((c) => c.cue === name && c.t > after)
        if (found) return found
        if (Date.now() > until) throw new Error(`no ${name} cue within ${timeoutMs} ms`)
        await new Promise((resolve) => setTimeout(resolve, 20))
    }
}

/**
 * When, in ms from the start of the piece's audio, she has said the word to cut in on (or `part` of it). Mauna's speak
 * gives no word timings, so the piece is spoken again by Mauna's speak (the same voice says it the same way) and its
 * words timed by Mauna's listen. If the word isn't among those heard, it is estimated from where it falls in the
 * text (`share`, from the cue), scaled by the audio's length.
 */
async function wordSaid(piece: string, word: RegExp, part: number, share: number): Promise<{ ms: number; by: 'words' | 'estimate' }> {
    const speech = await fetch(`${MAUNA}/v1/speak?model=${encodeURIComponent(VOICE)}&encoding=linear16&container=wav&sample_rate=24000&speed=${SPEED}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', Authorization: 'Token local' },
        body: JSON.stringify({ text: piece }),
    })
    if (!speech.ok) throw new Error(`speak: ${speech.status}`)
    const wav = await speech.arrayBuffer()
    const length = ((wav.byteLength - 44) / 2 / 24000) * 1000
    const heard = await fetch(`${MAUNA}/v1/listen?model=${encodeURIComponent(LISTEN_MODEL)}&language=en`, {
        method: 'POST',
        headers: { 'Content-Type': 'audio/wav', Authorization: 'Token local' },
        body: wav,
    })
    if (heard.ok) {
        type Word = { word: string; punctuated_word?: string; start: number; end: number }
        const answer = (await heard.json()) as { results?: { channels?: { alternatives?: { words?: Word[] }[] }[] } }
        const words = answer.results?.channels?.[0]?.alternatives?.[0]?.words ?? []
        const found = words.find((w) => word.test(w.punctuated_word ?? w.word))
        if (found) return { ms: (found.start + part * (found.end - found.start)) * 1000, by: 'words' }
    }
    return { ms: share * length, by: 'estimate' }
}

/**
 * Runs in the page before the app. The microphone is a stream the runner plays the guest's lines into; every sound
 * the page plays, and the guest's lines, are also recorded, mixed, for the clip.
 */
function stage() {
    const w = window as unknown as Record<string, unknown>
    const mix = new AudioContext({ sampleRate: 48000 })
    const recorded = mix.createMediaStreamDestination()
    // A silent source keeps the recorded stream running from the start. Without one, the recorder gets no audio until
    // the first sound is connected, and its clip starts then: the sound lands ahead of the picture by that much.
    const hold = mix.createConstantSource()
    hold.offset.value = 0
    hold.connect(recorded)
    hold.start()
    const taps = new WeakMap<BaseAudioContext, MediaStreamAudioDestinationNode>()
    const tap = (context: BaseAudioContext) => {
        let node = taps.get(context)
        if (!node && context instanceof AudioContext && context !== mix) {
            node = context.createMediaStreamDestination()
            taps.set(context, node)
            mix.createMediaStreamSource(node.stream).connect(recorded)
        }
        return node
    }
    const connect = AudioNode.prototype.connect as (...args: unknown[]) => unknown
    AudioNode.prototype.connect = function (this: AudioNode, ...args: unknown[]) {
        const result = connect.apply(this, args)
        if (args[0] instanceof AudioDestinationNode) {
            const node = tap(this.context)
            if (node) connect.call(this, node)
        }
        return result
    } as typeof AudioNode.prototype.connect

    const mic = new AudioContext({ sampleRate: 48000 })
    const micOut = mic.createMediaStreamDestination()
    navigator.mediaDevices.getUserMedia = async () => micOut.stream
    w.__say = async (base64: string) => {
        await mic.resume()
        const bytes = Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))
        const buffer = await mic.decodeAudioData(bytes.buffer)
        const source = mic.createBufferSource()
        source.buffer = buffer
        source.connect(micOut)
        source.connect(tap(mic)!)
        const started = performance.timeOrigin + performance.now()
        source.start()
        await new Promise((resolve) => (source.onended = resolve))
        return { started, ended: started + buffer.duration * 1000 }
    }

    let recorder: MediaRecorder | null = null
    const chunks: Blob[] = []
    w.__record = async () => {
        await mix.resume()
        recorder = new MediaRecorder(recorded.stream, { mimeType: 'audio/webm;codecs=opus', audioBitsPerSecond: 128000 })
        recorder.ondataavailable = (e) => chunks.push(e.data)
        recorder.start(250)
        return performance.timeOrigin + performance.now()
    }
    w.__stopRecording = async () => {
        await new Promise((resolve) => {
            recorder!.onstop = resolve
            recorder!.stop()
        })
        const bytes = new Uint8Array(await new Blob(chunks).arrayBuffer())
        let binary = ''
        for (let i = 0; i < bytes.length; i += 0x8000) binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000))
        return btoa(binary)
    }
}

async function phase(page: Page): Promise<string> {
    return (await page.getAttribute('.hl-talk', 'data-phase')) ?? ''
}

async function waitForPhase(page: Page, want: string, timeoutMs = 60000): Promise<void> {
    await page.waitForSelector(`.hl-talk[data-phase="${want}"]`, { timeout: timeoutMs })
}

async function say(page: Page, file: string): Promise<{ started: number; ended: number }> {
    return page.evaluate((b64) => (window as unknown as { __say(b: string): Promise<{ started: number; ended: number }> }).__say(b64), readFileSync(file).toString('base64'))
}

const browser = await chromium.launch({
    executablePath: CHROMIUM,
    headless: true,
    args: [
        '--autoplay-policy=no-user-gesture-required',
        '--use-fake-ui-for-media-stream',
        '--mute-audio',
        // Headless Chromium hands the recorder frames at the page's CSS size unless the scale is forced: forced, they
        // are drawn at twice that, so the clip is a real 780 x 1688 and not one scaled up.
        '--force-device-scale-factor=2',
    ],
})
const context = await browser.newContext({
    viewport: { width: 390, height: 844 },
    deviceScaleFactor: 2,
    hasTouch: true,
    colorScheme: SCHEME,
    recordVideo: { dir: WORK, size: { width: 780, height: 1688 } },
})
await context.addInitScript(stage)
if (TYPING_SOUND) await context.route('**/__typing-sound', (route) => route.fulfill({ path: TYPING_SOUND }))
const videoStarted = Date.now()
const page = await context.newPage()
page.on('console', (m) => {
    if (m.type() === 'error' || m.type() === 'warning') console.log(`page ${m.type()}: ${m.text()}`)
})
await page.goto(APP)
await page.waitForSelector('.hl-talk')
const audioStarted: number = await page.evaluate(() => (window as unknown as { __record(): Promise<number> }).__record())
await page.waitForTimeout(1500)

const timings: { line: number; ended: number; firstAudio: number | null; appLatency: number | null }[] = []
const cutIns: { line: number; what: string; said: number; by: string; tapped: number; lineStarted?: number }[] = []
for (let i = 0; i < LINES.length; i++) {
    const cutIn = CUT_INS[i]
    if (i > 0 && !cutIn) {
        await waitForPhase(page, 'idle', 90000)
        await page.waitForTimeout(PAUSE_MS)
    }
    if (cutIn) {
        // Cut in as she says the word: the guest's line starts just after it.
        const on = await cue(cutIn.cue, timings.at(-1)?.ended ?? 0, 90000)
        const said = await wordSaid(String(on.piece), cutIn.word, cutIn.part, Number(on.endsAt))
        const at = on.t + said.ms + (cutIn.answer ? ANSWER_AFTER_MS : CUT_IN_AFTER_MS) - LINE_LEAD_MS
        await page.waitForTimeout(Math.max(0, at - Date.now()))
        cutIns.push({ line: i + 1, what: cutIn.what, said: on.t + said.ms, by: said.by, tapped: Date.now() })
    }
    await page.tap('.hl-talk')
    await waitForPhase(page, 'listening', 10000)
    await page.waitForTimeout(250)
    const spoken = await say(page, LINES[i])
    if (cutIn) {
        const c = cutIns[cutIns.length - 1]
        c.lineStarted = spoken.started
        console.log(`line ${i + 1} ${cutIn.answer ? 'answers' : 'cuts in'}: ${c.what} said (${c.by}), tap ${Math.round(c.tapped - c.said)} ms after it, the line ${Math.round(spoken.started - c.said)} ms after it`)
        if (cutIn.answer) {
            // Her question was heard whole: the answer didn't cut her off.
            const asked = cues().findLast((e) => e.cue === cutIn.cue)!.t
            const ended = cues().find((e) => e.cue === 'speech-ended' && e.t > asked)
            if (ended?.interrupted !== false) throw new Error(`line ${i + 1} cut her off instead of answering her`)
        }
    }
    if (i === LINES.length - 1) break
    const started = await cue('speech-started', spoken.ended, 60000).catch(() => null)
    timings.push({
        line: i + 1,
        ended: spoken.ended,
        firstAudio: started ? started.t - spoken.ended : null,
        appLatency: started ? Number(started.latency) : null,
    })
    console.log(`line ${i + 1}: first audio ${started ? Math.round(started.t - spoken.ended) : '?'} ms after the line ended (app: ${started ? Math.round(Number(started.latency)) : '?'} ms from the last word)`)
    if ((await phase(page)) === 'listening') await waitForPhase(page, 'thinking')
    if (i === 0) {
        await cue('piece-started', spoken.ended, 30000)
        await page.waitForTimeout(1500)
        await page.screenshot({ path: join(WORK, `${SCHEME}-speaking.png`) })
    }
}
// The last line says goodbye: the call ends, with no reply. A beat of silence, then the end card.
await cue('call-ended', 0, 30000)
// A take with the wrong stay on the card is no take: the card must show the script's whole stay, declined.
const declined = cues().findLast((c) => c.cue === 'declined' && c.t > videoStarted)
if (Number(declined?.total) !== EXPECTED_TOTAL) throw new Error(`the card was declined at ${declined?.total ?? 'nothing'}, not ${EXPECTED_TOTAL}`)
await page.waitForTimeout(BEAT_MS / 2)
await page.screenshot({ path: join(WORK, `${SCHEME}-declined.png`) })
await page.waitForTimeout(BEAT_MS / 2)
await page.evaluate((lines) => {
    // On Desk's ground, in its type: the tokens are read where the app's window is, so the theme's values apply.
    const root = document.querySelector<HTMLElement>('.desk-window') ?? document.body
    const card = document.createElement('div')
    card.style.cssText =
        'position:fixed;inset:0;z-index:9999;display:grid;place-content:center;gap:var(--desk-space-2);padding:var(--desk-space-6);' +
        'background:var(--desk-ground);color:var(--desk-ink);font-family:var(--desk-font);text-align:center;' +
        'font-size:var(--desk-text-display);line-height:1.4'
    const [head, rest] = lines
    const strong = document.createElement('strong')
    strong.textContent = head
    strong.style.fontWeight = 'var(--desk-weight-title)'
    const p = document.createElement('span')
    p.textContent = rest
    card.append(strong, p)
    root.append(card)
}, END_CARD)
await page.waitForTimeout(END_CARD_MS)

const audio = Buffer.from(await page.evaluate(() => (window as unknown as { __stopRecording(): Promise<string> }).__stopRecording()), 'base64')
const video = page.video()
await page.close()
await context.close()
await browser.close()
const videoFile = await video!.path()
const audioFile = join(WORK, 'audio.webm')
writeFileSync(audioFile, audio)
writeFileSync(join(WORK, 'timings.json'), JSON.stringify({ videoStarted, audioStarted, timings, cutIns, cues: cues() }, null, 2))

// The audio began this long after the video: delay it by as much.
const offset = Math.max(0, (audioStarted - videoStarted) / 1000)
execFileSync('ffmpeg', [
    '-y', '-loglevel', 'error',
    '-i', videoFile,
    '-itsoffset', offset.toFixed(3), '-i', audioFile,
    '-map', '0:v', '-map', '1:a',
    '-c:v', 'libx264', '-pix_fmt', 'yuv420p', '-crf', '18', '-r', '30',
    '-c:a', 'aac', '-b:a', '160k',
    '-shortest', OUT,
])
console.log(existsSync(OUT) ? `wrote ${OUT}` : 'no clip written')
