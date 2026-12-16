// The call: who is talking, and what a tap does. Tap to talk; the turn ends at a pause (or another tap); the desk
// replies, spoken piece by piece as it is written; tap while she talks to cut in, which stops her at once and keeps
// what was heard. The booking card follows each of the guest's turns.
//
// The ear, the voice and the chat model are interfaces, so the sequencing is tested without a browser.

import { EMPTY_BOOKING } from './booking.ts'
import { dollars, room } from './catalogue.ts'
import type { Booking } from './booking.ts'
import type { ChatClient } from './chat.ts'
import { Conversation } from './conversation.ts'
import type { Turn } from './conversation.ts'
import type { CueSink } from './cues.ts'
import { RECEPTIONIST_PROMPT } from './prompts.ts'
import { runReply, updateBooking } from './reply.ts'
import type { PieceSink, Reply } from './reply.ts'

/** One turn of listening, open until the guest pauses. */
export interface Listening {
    /** Ends the turn now, keeping what was heard (a tap while listening). */
    finish(): void
    /** Ends the turn and drops what was heard. */
    cancel(): void
}

export interface EarHandlers {
    /** What is heard so far, firming up. */
    onPartial(text: string): void
    /** The turn is over: what was said, and when the speech in it ended (ms since the epoch). Empty text if none. */
    onHeard(text: string, speechEndedAt: number): void
    onError(error: Error): void
}

export interface Ear {
    listen(handlers: EarHandlers): Promise<Listening>
}

export interface VoiceHandlers {
    /** A piece began playing: the first of a reply is when she starts speaking. */
    onPieceStart(piece: string, index: number, at: number): void
    /** Everything said for the reply has played. */
    onFinished(): void
    onError(error: Error): void
}

/** Speaks one reply at a time: pieces as they come, `end` when there are no more. */
export interface Voice extends PieceSink {
    /** Readies the voice for a new reply. */
    begin(handlers: VoiceHandlers): void
    /** Stops at once, giving the pieces that had started playing. */
    stop(): string[]
}

export type Phase = 'idle' | 'listening' | 'thinking' | 'speaking'

export interface SessionState {
    readonly phase: Phase
    readonly turns: readonly Turn[]
    /** The guest's words while they are being heard. */
    readonly partial: string
    /** The desk's reply as it is written, before it is in `turns`. */
    readonly writing: string
    readonly booking: Booking
    readonly error: string | null
    /** Each reply's time from the end of the guest's speech to her first audio, in ms. */
    readonly latencies: readonly number[]
}

export interface SessionDeps {
    readonly ear: Ear
    readonly voice: Voice
    readonly chat: ChatClient
    readonly cue?: CueSink
    readonly today?: () => Date
}

const INITIAL: SessionState = { phase: 'idle', turns: [], partial: '', writing: '', booking: EMPTY_BOOKING, error: null, latencies: [] }

export class Session {
    private readonly deps: SessionDeps
    private readonly listeners = new Set<(state: SessionState) => void>()
    private conversation = new Conversation(RECEPTIONIST_PROMPT)
    private state: SessionState = INITIAL
    private listening: Listening | null = null
    /** Bumped by every new turn, so a late event from an old one is dropped. */
    private turn = 0
    private reply: { readonly reply: Reply; readonly abort: AbortController; readonly turn: number } | null = null
    private bookingQueue: Promise<void> = Promise.resolve()

    constructor(deps: SessionDeps) {
        this.deps = deps
    }

    get current(): SessionState {
        return this.state
    }

    subscribe(listener: (state: SessionState) => void): () => void {
        this.listeners.add(listener)
        return () => this.listeners.delete(listener)
    }

    /** The one control: talk, finish talking, or cut in. */
    tap(): void {
        switch (this.state.phase) {
            case 'idle':
                void this.listen()
                break
            case 'listening':
                this.listening?.finish()
                break
            case 'thinking':
            case 'speaking':
                this.interrupt()
                void this.listen()
                break
        }
    }

    /** Back to an empty card and a new conversation. */
    reset(): void {
        this.turn++
        this.listening?.cancel()
        this.listening = null
        if (this.reply) this.interrupt()
        this.conversation = new Conversation(RECEPTIONIST_PROMPT)
        this.bookingQueue = Promise.resolve()
        this.set(INITIAL)
    }

    private set(patch: Partial<SessionState>): void {
        this.state = { ...this.state, ...patch }
        for (const listener of this.listeners) listener(this.state)
    }

    private cue(name: Parameters<CueSink>[0], detail?: Record<string, unknown>): void {
        this.deps.cue?.(name, detail)
    }

    private async listen(): Promise<void> {
        const turn = ++this.turn
        this.set({ phase: 'listening', partial: '', error: null })
        this.cue('listening-started')
        let ended = false
        const handlers: EarHandlers = {
            onPartial: (text) => {
                if (turn === this.turn && !ended) this.set({ partial: text })
            },
            onHeard: (text, speechEndedAt) => {
                if (turn !== this.turn || ended) return
                ended = true
                this.listening = null
                this.cue('listening-stopped', { text, speechEndedAt })
                if (text.trim()) void this.respond(text.trim(), speechEndedAt, turn)
                else this.set({ phase: 'idle', partial: '' })
            },
            onError: (error) => {
                if (turn !== this.turn || ended) return
                ended = true
                this.listening = null
                this.cue('listening-stopped', { error: error.message })
                this.set({ phase: 'idle', partial: '', error: `Couldn't listen: ${error.message}. Check that Mauna is running and the microphone is allowed, then tap Talk.` })
            },
        }
        try {
            const listening = await this.deps.ear.listen(handlers)
            if (turn === this.turn && !ended) this.listening = listening
            else listening.cancel()
        } catch (error) {
            handlers.onError(asError(error))
        }
    }

    private async respond(text: string, speechEndedAt: number, turn: number): Promise<void> {
        const conversation = this.conversation
        const lookUpFirst = !this.conversation.hasLookedUp()
        this.conversation.guest(text)
        // The card follows the guest's words, so it is updated from the conversation up to them, once the reply is
        // written or cut off: the one chat model then isn't asked for both at once.
        const heardSoFar = this.conversation.turns().slice()
        this.set({ phase: 'thinking', partial: '', writing: '', turns: heardSoFar })
        const reply: Reply = { toolMessages: [], pieces: [], text: '' }
        const abort = new AbortController()
        this.reply = { reply, abort, turn }
        this.deps.voice.begin({
            onPieceStart: (piece, index, at) => {
                if (this.reply?.reply !== reply) return
                if (index === 0) {
                    const latency = at - speechEndedAt
                    this.set({ phase: 'speaking', latencies: [...this.state.latencies, latency] })
                    this.cue('speech-started', { latency })
                }
                this.cue('piece-started', { index, piece })
                const price = suitePriceAt(piece)
                if (price !== null) this.cue('price', { piece, endsAt: price })
            },
            onFinished: () => {
                if (this.reply?.reply !== reply) return
                this.settle(null)
            },
            onError: (error) => {
                if (this.reply?.reply !== reply) return
                // Stop writing too: what is written after this would be spoken by a voice no one is listening for.
                this.interrupt()
                this.set({ error: `Couldn't speak: ${error.message}. Check that Mauna is running, then tap Talk to try again.` })
            },
        })
        try {
            await runReply(this.deps.chat, this.conversation.messages(), this.deps.voice, {
                signal: abort.signal,
                reply,
                lookUpFirst,
                onText: (writing) => {
                    if (this.reply?.reply === reply) this.set({ writing })
                },
            })
        } catch (error) {
            if (!abort.signal.aborted && this.reply?.reply === reply) {
                this.settle(this.deps.voice.stop())
                this.set({ error: `Couldn't reply: ${asError(error).message}. Check that the Fornax4j server is running, then tap Talk to try again.` })
            }
        }
        this.queueBookingUpdate(conversation, heardSoFar)
    }

    /** Cuts the desk off: the reply stops being written and spoken, and the history keeps what was heard. */
    private interrupt(): void {
        const current = this.reply
        if (!current) return
        current.abort.abort()
        this.settle(this.deps.voice.stop())
    }

    /** The reply is over, played whole (`heard` null) or cut off: into the history, and the call goes idle. */
    private settle(heard: string[] | null): void {
        const current = this.reply
        if (!current) return
        this.reply = null
        this.conversation.desk(current.reply, heard)
        this.cue('speech-ended', { interrupted: heard !== null })
        this.set({ phase: 'idle', writing: '', turns: [...this.conversation.turns()] })
    }

    /** Updates the card from `conversation`'s turns, after any update before it, unless the call has started over. */
    private queueBookingUpdate(conversation: Conversation, turns: readonly Turn[]): void {
        this.bookingQueue = this.bookingQueue.then(async () => {
            if (conversation !== this.conversation) return
            try {
                const today = this.deps.today?.() ?? new Date()
                const booking = await updateBooking(this.deps.chat, turns, this.state.booking, today)
                if (conversation !== this.conversation) return
                const confirmedNow = booking.confirmed && !this.state.booking.confirmed
                this.set({ booking })
                this.cue('booking', { roomId: booking.roomId, addOnIds: booking.addOnIds, confirmed: booking.confirmed })
                if (confirmedNow) this.cue('confirmed')
            } catch (error) {
                if (conversation !== this.conversation) return
                this.set({ error: `Couldn't update the card: ${asError(error).message}. It catches up at your next turn.` })
            }
        })
    }
}

function asError(error: unknown): Error {
    return error instanceof Error ? error : new Error(String(error))
}

/** The Presidential Suite's price as she says it: "4,800". */
const SUITE_PRICE = dollars(room('presidential')?.nightly ?? 0)

/**
 * Where the suite's price ends in a piece, as a share of the piece's characters (0 to 1), or null if the piece doesn't
 * quote it. The cue carries it so a recording can tell, roughly, when the price is said.
 */
export function suitePriceAt(piece: string): number | null {
    const found = piece.replace(/(\d),(\d)/g, '$1$2').indexOf(SUITE_PRICE.replace(',', ''))
    if (found < 0) return null
    const ends = piece.indexOf(SUITE_PRICE) >= 0 ? piece.indexOf(SUITE_PRICE) + SUITE_PRICE.length : found + SUITE_PRICE.length - 1
    return ends / piece.length
}
