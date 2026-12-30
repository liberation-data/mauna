// The desk's voice: Mauna's speak socket, through Deepgram's SDK, played with Web Audio.
//
// Each piece is sent as a Speak and a Flush, so the audio that comes before a piece's Flushed is that piece's: the
// voice knows which piece is playing, which is what a cut-in keeps. Stopping drops what is queued and sends Clear;
// audio still on its way is dropped until Mauna says Cleared.
//
// While a tool runs, Mauna plays a working sound on the same socket (StartWorking), until the next piece's speech
// begins. Its frames come between WorkingStarted and WorkingStopped: they are played, but are no piece's, so they don't
// start a piece, end one, or count in what is left to play.

import { DeepgramClient } from '@deepgram/sdk'
import type { Voice, VoiceHandlers } from './session.ts'
import { now } from './cues.ts'

const SAMPLE_RATE = 24000
/** A little headroom before the first chunk plays, so the next can be queued behind it without a gap. */
const LEAD_SECONDS = 0.05

type SpeakSocket = Awaited<ReturnType<DeepgramClient['speak']['v1']['connect']>>

interface Piece {
    readonly text: string
    readonly index: number
    /** When its first audio is due to play, in the audio context's time; null until some arrives. */
    startsAt: number | null
}

export interface Playback {
    /** The context's clock, in seconds. */
    readonly currentTime: number
    /** Queues mono linear16 samples to play from `at` (context time); gives when it ends. `filler`: a working sound's. */
    play(samples: Int16Array, at: number, filler?: boolean): number
    /** Stops everything queued or playing. */
    stopAll(): void
}

export class MaunaVoice implements Voice {
    private readonly client: DeepgramClient
    private readonly model: string
    private readonly speed: number | undefined
    private readonly makePlayback: () => Playback
    private socket: Promise<SpeakSocket> | null = null
    private playback: Playback | null = null
    private handlers: VoiceHandlers | null = null
    private pieces: Piece[] = []
    /** Pieces sent and not yet Flushed: audio goes to the first. */
    private waiting: Piece[] = []
    private ended = false
    private clearing = false
    private nextAt = 0
    private lastEndsAt = 0
    private timers: ReturnType<typeof setTimeout>[] = []
    /** Pieces of this reply whose start is yet to be told: the reply's finish waits for them. */
    private startsDue = 0
    /** The reply's finish, once its audio has played, held while a piece's start is still due. */
    private finishDue: (() => void) | null = null
    private chunks: Promise<void> = Promise.resolve()
    /** A chunk's odd last byte, the first half of a sample the next chunk finishes. */
    private carry: Uint8Array | null = null
    private reply = 0
    /** Whether the frames coming now are the working sound's: between WorkingStarted and WorkingStopped. */
    private filler = false
    /** Whether a working sound was asked for with no piece sent after it to end it. */
    private working = false

    /** `speed` is the voice's pace, 0.7 to 1.5 times its own, as Mauna's speak takes it; left out, its own. */
    constructor(options: { url: string; apiKey: string; model: string; speed?: number; playback: () => Playback }) {
        this.client = new DeepgramClient({ apiKey: options.apiKey, baseUrl: options.url })
        this.model = options.model
        this.speed = options.speed
        this.makePlayback = options.playback
    }

    begin(handlers: VoiceHandlers): void {
        this.reply++
        this.handlers = handlers
        this.pieces = []
        this.waiting = []
        this.ended = false
        this.nextAt = 0
        this.lastEndsAt = 0
        this.startsDue = 0
        this.finishDue = null
        this.carry = null
        this.working = false
        // Opened now, while the reply is being written, so the first piece needn't wait for it.
        void this.open().catch((error) => this.fail(error))
    }

    say(text: string): void {
        const piece: Piece = { text, index: this.pieces.length, startsAt: null }
        this.pieces.push(piece)
        this.waiting.push(piece)
        this.working = false
        this.send(this.open(), (socket) => {
            socket.sendText({ type: 'Speak', text })
            socket.sendFlush({ type: 'Flush' })
        })
    }

    /**
     * Mauna plays the working sound `sound` after what was said before it, until the next piece's speech begins.
     * StartWorking and StopWorking are Mauna's own messages, which Deepgram's SDK doesn't type: sent as JSON, as Speak is.
     */
    startWorking(sound: string): void {
        this.working = true
        this.send(this.open(), (socket) => socket.sendText({ type: 'StartWorking', sound } as never))
    }

    end(): void {
        this.ended = true
        // A working sound with nothing said after it would play on until Mauna stops it: stop it now.
        if (this.working) this.stopWorking()
        this.finishIfDone()
    }

    stop(): string[] {
        this.reply++
        const at = this.playback?.currentTime ?? 0
        const heard = this.pieces.filter((p) => p.startsAt !== null && p.startsAt <= at).map((p) => p.text)
        this.playback?.stopAll()
        for (const timer of this.timers) clearTimeout(timer)
        this.timers = []
        this.startsDue = 0
        this.finishDue = null
        if ((this.waiting.length > 0 || this.working) && this.socket) {
            // Mauna is still speaking some of it, or playing the working sound: have it drop the rest, and drop what
            // arrives until it says so. A socket that never opened sends nothing, so there is nothing to wait for.
            this.clearing = true
            void this.socket
                .then((socket) => socket.sendClear({ type: 'Clear' }))
                .catch(() => {
                    this.clearing = false
                })
        }
        this.waiting = []
        this.pieces = []
        this.working = false
        this.handlers = null
        return heard
    }

    remainingMs(): number | null {
        if (!this.ended || this.waiting.length > 0 || !this.playback) return null
        return Math.max(0, (this.lastEndsAt - this.playback.currentTime) * 1000)
    }

    private open(): Promise<SpeakSocket> {
        if (this.socket) return this.socket
        this.socket = (async () => {
            const socket = await this.client.speak.v1.connect({
                model: this.model as never,
                encoding: 'linear16',
                sample_rate: SAMPLE_RATE as never,
                ...(this.speed === undefined ? {} : { speed: this.speed }),
                reconnectAttempts: 0,
            } as never)
            socket.on('message', (message: unknown) => this.onMessage(message))
            socket.on('close', () => {
                // Opened again for the next piece; a reply in the middle of one fails. A Clear sent to it goes
                // unanswered, and the next socket brings nothing from before it, so stop dropping audio once what
                // this one sent is through.
                this.socket = null
                this.chunks = this.chunks.then(() => {
                    this.clearing = false
                    // No WorkingStopped follows a socket that closed while the sound played.
                    this.filler = false
                })
                if (this.waiting.length > 0) this.fail(new Error('the speak socket closed'))
            })
            socket.connect()
            await socket.waitForOpen()
            return socket
        })()
        this.socket.catch(() => {
            this.socket = null
        })
        return this.socket
    }

    private onMessage(message: unknown): void {
        if (message instanceof Blob) {
            const reply = this.reply
            this.chunks = this.chunks.then(async () => {
                const bytes = new Uint8Array(await message.arrayBuffer())
                if (this.clearing || reply !== this.reply) {
                    // Dropped, and so is any odd byte of it: it isn't half of a sample in what comes next.
                    this.carry = null
                    return
                }
                this.onAudio(this.samples(bytes), reply)
            })
            return
        }
        const type = (message as { type?: string })?.type
        if (type === 'Cleared') {
            this.chunks = this.chunks.then(() => {
                this.clearing = false
                this.filler = false
            })
        } else if (type === 'WorkingStarted' || type === 'WorkingStopped') {
            // In order with the audio, as Flushed is, and kept while clearing: WorkingStopped comes before Cleared.
            const filler = type === 'WorkingStarted'
            this.chunks = this.chunks.then(() => {
                this.filler = filler
            })
        } else if (type === 'Flushed') {
            const reply = this.reply
            this.chunks = this.chunks.then(() => {
                if (this.clearing || reply !== this.reply) return
                this.waiting.shift()
                this.finishIfDone()
            })
        } else if (type === 'Warning' || type === 'Error') {
            console.warn('speak:', message)
        }
    }

    /** Bytes as linear16 samples, a byte left over from the last chunk put first and an odd one kept for the next. */
    private samples(bytes: Uint8Array): Int16Array {
        let all = bytes
        if (this.carry) {
            all = new Uint8Array(this.carry.length + bytes.length)
            all.set(this.carry)
            all.set(bytes, this.carry.length)
        }
        const even = all.length - (all.length % 2)
        this.carry = even < all.length ? all.slice(even) : null
        return new Int16Array(all.slice(0, even).buffer)
    }

    private onAudio(samples: Int16Array, reply: number): void {
        if (this.clearing || reply !== this.reply || samples.length === 0) return
        const playback = (this.playback ??= this.makePlayback())
        if (this.filler) {
            // The working sound: played in turn, but no piece's, and not what is left of the reply.
            this.nextAt = playback.play(samples, Math.max(playback.currentTime + LEAD_SECONDS, this.nextAt), true)
            return
        }
        const piece = this.waiting[0]
        if (!piece) return
        const at = Math.max(playback.currentTime + LEAD_SECONDS, this.nextAt)
        const endsAt = playback.play(samples, at)
        this.nextAt = endsAt
        this.lastEndsAt = endsAt
        if (piece.startsAt === null) {
            piece.startsAt = at
            const handlers = this.handlers
            const wallAt = now() + (at - playback.currentTime) * 1000
            this.startsDue++
            this.timers.push(
                setTimeout(() => {
                    if (reply !== this.reply) return
                    handlers?.onPieceStart(piece.text, piece.index, wallAt)
                    if (--this.startsDue === 0 && this.finishDue) {
                        const finish = this.finishDue
                        this.finishDue = null
                        finish()
                    }
                }, Math.max(0, (at - playback.currentTime) * 1000)),
            )
        }
    }

    /**
     * Once the reply has ended and every piece is spoken, call it finished when the last audio has played, and never
     * before every piece's start has been told. The two are timed apart, from the audio clock as each is worked out, and
     * the clock moves between them: a piece shorter than that, its start timed when its audio came and the finish when
     * its Flushed did, would otherwise be told as finished before it started.
     */
    private finishIfDone(): void {
        if (!this.ended || this.waiting.length > 0 || !this.handlers) return
        const handlers = this.handlers
        const reply = this.reply
        const left = this.playback ? Math.max(0, this.lastEndsAt - this.playback.currentTime) : 0
        this.timers.push(
            setTimeout(() => {
                if (reply !== this.reply) return
                const finish = () => handlers.onFinished()
                if (this.startsDue > 0) this.finishDue = finish
                else finish()
            }, left * 1000),
        )
    }

    /** Stops the working sound on the socket it plays on; one that closed took the sound with it, so none is opened. */
    private stopWorking(): void {
        this.working = false
        this.send(this.socket, (socket) => socket.sendText({ type: 'StopWorking' } as never))
    }

    /** Sends on `socket`, once open, unless the reply it is for has been stopped or followed by then. */
    private send(socket: Promise<SpeakSocket> | null, message: (socket: SpeakSocket) => void): void {
        const reply = this.reply
        void socket
            ?.then((open) => {
                if (reply === this.reply) message(open)
            })
            .catch((error) => this.fail(error))
    }

    private fail(error: unknown): void {
        const handlers = this.handlers
        if (handlers) handlers.onError(error instanceof Error ? error : new Error(String(error)))
    }
}

/** Web Audio playback at the speak socket's rate. */
export function webAudioPlayback(context: AudioContext, destination: AudioNode = context.destination): Playback {
    const sources = new Set<AudioBufferSourceNode>()
    return {
        get currentTime() {
            return context.currentTime
        },
        play(samples, at) {
            const buffer = context.createBuffer(1, samples.length, SAMPLE_RATE)
            const channel = buffer.getChannelData(0)
            for (let i = 0; i < samples.length; i++) channel[i] = samples[i] / 32768
            const source = context.createBufferSource()
            source.buffer = buffer
            source.connect(destination)
            source.onended = () => sources.delete(source)
            sources.add(source)
            source.start(at)
            return at + buffer.duration
        },
        stopAll() {
            for (const source of sources) {
                try {
                    source.stop()
                } catch {
                    // Not started yet, or already ended.
                }
            }
            sources.clear()
        },
    }
}
