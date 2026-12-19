// The call: who is talking, and what a tap does. Tap to talk; the turn ends at a pause (or another tap); the desk
// replies, spoken piece by piece as it is written; tap while she talks to cut in, which stops her at once and keeps
// what was heard. The booking card follows each of the guest's turns.
//
// The ear, the voice and the chat model are interfaces, so the sequencing is tested without a browser.

import { applyUpdate, EMPTY_BOOKING, total } from './booking.ts'
import { dollars, room } from './catalogue.ts'
import type { Booking, LineKind } from './booking.ts'
import type { ChatClient } from './chat.ts'
import { CHARGE_TOOL, PRICE_TOOL } from './payment.ts'
import { Conversation } from './conversation.ts'
import type { Turn } from './conversation.ts'
import { now } from './cues.ts'
import type { CueSink } from './cues.ts'
import { RECEPTIONIST_PROMPT } from './prompts.ts'
import type { Sound } from './keyboard.ts'
import { readBooking, runReply } from './reply.ts'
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
    /** Once the reply is written and all its audio is in: how much is left to play, in ms. Otherwise null. */
    remainingMs(): number | null
}

/** `ended`: the guest said goodbye after the card on file was declined; only Start over goes on from there. */
export type Phase = 'idle' | 'listening' | 'thinking' | 'speaking' | 'ended'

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
    /** Whether the guest's line is being read to see if it ends the call: she isn't writing a reply yet. */
    readonly checking: boolean
    /**
     * What she is typing, the keyboard clacking while she is quiet: pricing the stay, or charging the card on file,
     * until she speaks again. Null when she isn't.
     */
    readonly processing: Processing | null
}

/** What she types for: pricing a stay, or charging the card on file. */
export type Processing = 'price' | 'charge'

export interface SessionDeps {
    readonly ear: Ear
    readonly voice: Voice
    readonly chat: ChatClient
    readonly cue?: CueSink
    readonly today?: () => Date
    /** The keyboard, played while she prices the stay or charges the card on file. */
    readonly keyboard?: Sound
    /** The least time the keyboard plays for a charge before she speaks again, in ms. */
    readonly processingMs?: number
}

/** The least time the keyboard plays for a charge, so it reads as her putting it through. */
export const PROCESSING_MS = 1500

/** A tap with no more than this left of her reply to play answers it, rather than cutting in. */
export const REPLY_TAIL_MS = 300

const INITIAL: SessionState = { phase: 'idle', turns: [], partial: '', writing: '', booking: EMPTY_BOOKING, error: null, latencies: [], checking: false, processing: null }

export class Session {
    private readonly deps: SessionDeps
    private readonly listeners = new Set<(state: SessionState) => void>()
    private conversation = new Conversation(RECEPTIONIST_PROMPT)
    private state: SessionState = INITIAL
    private listening: Listening | null = null
    /** Bumped by every new turn, so a late event from an old one is dropped. */
    private turn = 0
    /** The reply being written or spoken; `heard` is how many turns there were up to the guest's line it answers. */
    private reply: { readonly reply: Reply; readonly abort: AbortController; readonly turn: number; readonly heard: number } | null = null
    private bookingQueue: Promise<void> = Promise.resolve()
    /**
     * Once the card on file is charged, the card is the charged stay, and nothing else writes it: `before` is the card
     * as it was, for a charge that leaves no trace.
     */
    private charged: { readonly before: Booking } | null = null
    /** How many turns the latest queued booking update reads, so a line is read for the card once. */
    private readUpTo = 0
    /** While the keyboard plays: when it started, and the index of the first piece of hers that stops it. */
    private typing: { readonly at: number; readonly from: number } | null = null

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
            case 'speaking': {
                // Her reply is all but over (what is left is the end of its last word, or the quiet after it): the
                // guest answers it, and it was heard whole. Left to play out; any sooner, the guest cuts in.
                const left = this.deps.voice.remainingMs()
                if (left !== null && left <= REPLY_TAIL_MS) this.settle(null)
                else this.interrupt()
                void this.listen()
                break
            }
            case 'thinking':
                this.interrupt()
                void this.listen()
                break
            case 'ended':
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
        this.charged = null
        this.readUpTo = 0
        this.stopProcessing()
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
        this.set({ phase: 'listening', partial: '', error: null, checking: false })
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
        // written or cut off: the reply comes first. (An earlier line's read may still be running as it is written.)
        const heardSoFar = this.conversation.turns().slice()
        this.set({ phase: 'thinking', partial: '', writing: '', turns: heardSoFar })
        // Once the card on file is declined, the guest may hang up: a goodbye then ends the call, with no reply.
        if (this.state.booking.payment === 'declined' && (await this.hangsUp(conversation, heardSoFar, turn))) return
        const reply: Reply = { toolMessages: [], pieces: [], text: '' }
        const abort = new AbortController()
        // After a charge, what she says waits for the keyboard to have played its least time.
        let held: string[] | null = null
        let heldEnd = false
        const sink = {
            say: (piece: string) => (held ? held.push(piece) : this.deps.voice.say(piece)),
            end: () => (held ? (heldEnd = true) : this.deps.voice.end()),
        }
        this.reply = { reply, abort, turn, heard: heardSoFar.length }
        this.deps.voice.begin({
            onPieceStart: (piece, index, at) => {
                if (this.reply?.reply !== reply) return
                // The keyboard stops as she speaks again after the tool call; what she said before it may play over it.
                if (this.typing && index >= this.typing.from) this.stopProcessing()
                if (index === 0) {
                    const latency = at - speechEndedAt
                    this.set({ phase: 'speaking', latencies: [...this.state.latencies, latency] })
                    this.cue('speech-started', { latency })
                }
                this.cue('piece-started', { index, piece })
                // The card shows Declined as she says so: the sentence after the charge that gives its status, or else
                // when the reply ends.
                if (reply.declinedFrom !== undefined && index >= reply.declinedFrom && /declined/i.test(piece)) this.decline()
                const price = suitePriceAt(piece)
                if (price !== null) this.cue('price', { piece, endsAt: price })
                const another = anotherAt(piece)
                if (another !== null) this.cue('another', { piece, endsAt: another })
                const onFile = onFileAt(piece)
                if (onFile !== null) this.cue('on-file', { piece, endsAt: onFile })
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
            await runReply(this.deps.chat, this.conversation.messages(), sink, {
                signal: abort.signal,
                reply,
                lookUpFirst,
                onText: (writing) => {
                    if (this.reply?.reply === reply) this.set({ writing })
                },
                card: () => this.state.booking,
                // A charge takes the card as the earlier lines have it: it waits for their reads, and only it does.
                cardSettled: async () => {
                    for (let queue = this.bookingQueue; ; queue = this.bookingQueue) {
                        await queue
                        if (queue === this.bookingQueue) return
                    }
                },
                today: this.deps.today?.(),
                // She types as soon as she begins pricing the stay or charging the card, while she writes the call.
                onToolStarted: (name) => {
                    if (this.reply?.reply !== reply) return
                    if (name === CHARGE_TOOL.function.name) this.startProcessing('charge', reply)
                    else if (name === PRICE_TOOL.function.name) this.startProcessing('price', reply)
                },
                // The card becomes the stay she charged at once, before she says it, and stays so.
                onCharge: (booking) => {
                    if (this.reply?.reply !== reply || this.charged) return
                    this.charged = { before: this.state.booking }
                    this.set({ booking })
                    this.cue('booking', { roomId: booking.roomId, addOnIds: booking.addOnIds })
                    // She puts it through: the keyboard clacks until she speaks again, and at least its least time from
                    // when it began, which was as she began the call where the chat server says so.
                    this.startProcessing('charge', reply)
                    const since = now() - (this.typing?.at ?? now())
                    held = []
                    setTimeout(() => {
                        const pieces = held ?? []
                        held = null
                        if (this.reply?.reply !== reply) return
                        for (const piece of pieces) this.deps.voice.say(piece)
                        if (heldEnd) this.deps.voice.end()
                    }, Math.max(0, (this.deps.processingMs ?? PROCESSING_MS) - since))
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
        this.stopProcessing()
        // Declined only if she was heard: a reply cut off before a word leaves no trace, its charge included. The
        // card goes back to what it was, and the booking reader takes it from there, reading the line after all.
        const kept = this.conversation.desk(current.reply, heard)
        if (current.reply.declinedFrom !== undefined) {
            if (kept) this.decline()
            else if (this.charged && this.state.booking.payment !== 'declined') {
                const before = this.charged.before
                this.charged = null
                this.set({ booking: before })
                this.cue('booking', { roomId: before.roomId, addOnIds: before.addOnIds })
                this.queueBookingUpdate(this.conversation, this.conversation.turns().slice(0, current.heard))
            }
        }
        this.cue('speech-ended', { interrupted: heard !== null })
        this.set({ phase: 'idle', writing: '', turns: [...this.conversation.turns()] })
    }

    /**
     * The keyboard starts, for `what`, and plays until she speaks a piece after those already written. Already playing,
     * it plays on, over what she wrote since; a price becomes a charge, whose least time counts from now.
     */
    private startProcessing(what: Processing, reply: Reply): void {
        if (this.state.processing && this.typing) {
            if (what === 'charge' && this.state.processing !== 'charge') {
                this.typing = { at: now(), from: reply.pieces.length }
                this.set({ processing: what })
                this.cue('processing-started', { what })
            } else this.typing = { ...this.typing, from: reply.pieces.length }
            return
        }
        this.typing = { at: now(), from: reply.pieces.length }
        this.deps.keyboard?.start()
        this.set({ processing: what })
        this.cue('processing-started', { what })
    }

    /** The keyboard stops: she speaks, or the reply is over. */
    private stopProcessing(): void {
        if (!this.state.processing) return
        this.typing = null
        this.deps.keyboard?.stop()
        this.set({ processing: null })
        this.cue('processing-ended')
    }

    /** The card on file was charged, and she says so: the card shows it declined, with the stay as it was charged. */
    private decline(): void {
        if (this.state.booking.payment === 'declined') return
        this.set({ booking: { ...this.state.booking, payment: 'declined' } })
        this.cue('declined', { total: total(this.state.booking) })
    }

    /**
     * Whether the guest's line, after the card on file was declined, says goodbye: if so, the call ends. Also true
     * if the call moved on while the model was asked (a new turn, or Start over), so the old line gets no reply.
     */
    private async hangsUp(conversation: Conversation, turns: readonly Turn[], turn: number): Promise<boolean> {
        let line: LineKind | null = null
        this.set({ checking: true })
        try {
            line = (await readBooking(this.deps.chat, turns, this.state.booking, this.deps.today?.() ?? new Date())).line
        } catch {
            // Not knowing, she answers as usual.
        }
        if (conversation !== this.conversation || turn !== this.turn) return true
        this.set({ checking: false })
        if (line !== 'says goodbye') return false
        this.set({ phase: 'ended' })
        this.cue('call-ended')
        return true
    }

    /**
     * Updates the card from `conversation`'s turns, after any update before it, unless the call has started over or the
     * card on file is charged: from the charge on, the card is the stay as charged, and no update lands on it. Each line
     * is read once, and its update applies to the card as it is when it lands.
     */
    private queueBookingUpdate(conversation: Conversation, turns: readonly Turn[]): void {
        if (conversation !== this.conversation || this.charged) return
        // Read once: a charging reply cut off as it is written is queued both as it is cut off and as it ends.
        if (turns.length <= this.readUpTo) return
        this.readUpTo = turns.length
        this.bookingQueue = this.bookingQueue.then(async () => {
            if (conversation !== this.conversation || this.charged) return
            try {
                const today = this.deps.today?.() ?? new Date()
                const { update } = await readBooking(this.deps.chat, turns, this.state.booking, today)
                if (conversation !== this.conversation || this.charged) return
                const booking = applyUpdate(this.state.booking, update, today)
                this.set({ booking })
                this.cue('booking', { roomId: booking.roomId, addOnIds: booking.addOnIds })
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

/**
 * Where "ano", the start of "another", ends in a piece, as a share of the piece's characters (0 to 1), or null if the
 * piece doesn't ask for "another card". The cue carries it so a recording can cut in as she asks for another card.
 */
export function anotherAt(piece: string): number | null {
    const found = piece.search(/\banother card\b/i)
    return found < 0 ? null : (found + 3) / piece.length
}

/**
 * Where "file", ending her question "…on the card we have on file?", ends in a piece, as a share of the piece's
 * characters (0 to 1), or null if the piece doesn't ask it. The cue carries it so a recording can answer as she asks.
 */
export function onFileAt(piece: string): number | null {
    const found = piece.search(/\bon file\b/i)
    return found < 0 ? null : (found + 'on file'.length) / piece.length
}
