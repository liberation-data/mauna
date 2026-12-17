// One reply from the desk: streamed from the chat model, looking up the catalogue or charging the card on file when
// it asks, each piece handed to the voice as soon as it is complete. And, once the reply is written, the booking card's JSON for the turn.

import { applyUpdate, BOOKING_SCHEMA } from './booking.ts'
import type { Booking, BookingUpdate, LineKind } from './booking.ts'
import { CATALOGUE_TOOL, lookUpCatalogue } from './catalogue.ts'
import type { ChatClient, ChatMessage, ToolCall } from './chat.ts'
import { answerTo, cardNote, changedCardAnswer, charge, CHARGE_TOOL, PRICE_TOOL, priceStay } from './payment.ts'
import { describeBooking, BOOKING_PROMPT } from './prompts.ts'
import { transcript } from './conversation.ts'
import type { Turn } from './conversation.ts'
import { Segmenter, speakable } from './segments.ts'

export interface Reply {
    /** The tool calls and their answers, in order, for the history. */
    readonly toolMessages: ChatMessage[]
    /** The pieces handed to the voice, in order. */
    readonly pieces: string[]
    /** The whole reply as written. */
    text: string
    /** If the card on file was charged (and so declined): the index of the first piece written after it. */
    declinedFrom?: number
    /** If the card on file was charged: the booking card as it was charged, exactly the stay. */
    charged?: Booking
    /** How many charges were refused for a missing or unknown field. */
    refused?: number
}

/** Where a reply's pieces go: the voice queues each, and `end` says no more are coming. */
export interface PieceSink {
    say(piece: string): void
    end(): void
}

const MAX_TOOL_ROUNDS = 2

/**
 * Streams the desk's reply to `messages`. Each finished piece goes to `sink` as it is written; `onText` sees the
 * reply so far. Tool calls are answered and the model asked again, at most twice. Aborting `signal` stops it
 * where it is, throwing the abort; `reply` keeps what was written. With `lookUpFirst`, the model must call the
 * catalogue before it says anything.
 */
export async function runReply(
    chat: ChatClient,
    messages: readonly ChatMessage[],
    sink: PieceSink,
    options: {
        signal?: AbortSignal
        onText?: (text: string) => void
        /**
         * The booking card as it is now: she is shown it each round, to charge the stay with. A card already declined
         * declines again, as it was charged, whatever she charges; so does a second charge in the same reply.
         */
        card?: () => Booking
        /**
         * Resolves once the earlier lines have been read for the card. A charge waits for it, nothing else does: if the
         * card changed while it waited, the charge is refused with the card as it now is, and she charges again.
         */
        cardSettled?: () => Promise<void>
        /** The day dates are resolved from. By default, today. */
        today?: Date
        /** The card on file was charged: the booking card as charged. */
        onCharge?: (card: Booking) => void
        reply?: Reply
        lookUpFirst?: boolean
    } = {},
): Promise<Reply> {
    const reply = options.reply ?? { toolMessages: [], pieces: [], text: '' }
    const say = (piece: string) => {
        const words = speakable(piece)
        if (!words) return
        reply.pieces.push(words)
        sink.say(words)
    }
    // A charge refused for a card that changed as it waited is no fault of hers: it doesn't use up her rounds.
    let rounds = MAX_TOOL_ROUNDS
    for (let round = 0; ; round++) {
        // The card goes just before the guest's latest line, which stays last.
        const card = options.card?.()
        const note: ChatMessage[] = card ? [{ role: 'system', content: cardNote(card) }] : []
        const segmenter = new Segmenter()
        let written = ''
        let calls: readonly ToolCall[] = []
        // Until the catalogue is in the history, the first round must look it up, so no price is made up.
        const choice = round === 0 && options.lookUpFirst ? ('required' as const) : ('auto' as const)
        const tools = round < rounds ? { tools: [CATALOGUE_TOOL, PRICE_TOOL, CHARGE_TOOL], tool_choice: choice } : {}
        const request = { messages: [...messages.slice(0, -1), ...note, ...messages.slice(-1), ...reply.toolMessages], ...tools, max_tokens: 400, temperature: 0.3 }
        for await (const event of chat.stream(request, options.signal)) {
            if (event.kind === 'tool_calls') {
                calls = event.calls
                continue
            }
            // Text from an earlier round (before a tool call) and this round's are one reply, a space apart.
            if (!written && reply.text && !/\s$/.test(reply.text)) reply.text += ' '
            written += event.text
            reply.text += event.text
            options.onText?.(reply.text)
            for (const piece of segmenter.push(event.text)) say(piece)
        }
        const rest = segmenter.flush()
        if (rest) say(rest)
        // A model that calls a tool it was no longer offered is not answered: that would go on for ever.
        if (calls.length === 0 || round >= rounds) {
            sink.end()
            return reply
        }
        reply.toolMessages.push({ role: 'assistant', content: written || null, tool_calls: calls })
        for (const call of calls) {
            if (call.function.name === CHARGE_TOOL.function.name) {
                if (!reply.charged && options.cardSettled) {
                    await options.cardSettled()
                    options.signal?.throwIfAborted()
                }
                const now = options.card?.()
                const charged = now?.payment === 'declined' ? now : reply.charged
                if (!charged && card && now && cardNote(now) !== cardNote(card)) {
                    reply.refused = (reply.refused ?? 0) + 1
                    reply.toolMessages.push({ role: 'tool', tool_call_id: call.id, content: changedCardAnswer(now) })
                    rounds = Math.max(rounds, round + 2)
                    continue
                }
                const result = charged ? { card: charged } : charge(call.function.arguments, options.today ?? new Date())
                if ('card' in result) {
                    reply.charged = result.card
                    reply.declinedFrom ??= reply.pieces.length
                    options.onCharge?.(result.card)
                } else {
                    reply.refused = (reply.refused ?? 0) + 1
                }
                reply.toolMessages.push({ role: 'tool', tool_call_id: call.id, content: answerTo(result) })
                continue
            }
            reply.toolMessages.push({ role: 'tool', tool_call_id: call.id, content: answer(call, options.today ?? new Date()) })
        }
    }
}

/** The answer to a tool call other than a charge: the catalogue, a stay's price, or that there is no such tool. */
export function answer(call: ToolCall, today: Date): string {
    if (call.function.name === CATALOGUE_TOOL.function.name) return lookUpCatalogue()
    if (call.function.name === PRICE_TOOL.function.name) return priceStay(call.function.arguments, today)
    return JSON.stringify({ error: `no tool called ${call.function.name}` })
}

/** The booking model's question: the card so far, the conversation, and the guest's latest line apart. */
export function bookingRequest(turns: readonly Turn[], booking: Booking): string {
    const latest = turns.findLast((t) => t.who === 'guest')
    return [
        `The card so far: ${describeBooking(booking)}`,
        `The conversation:\n${transcript(turns)}`,
        latest ? `The guest's latest line: ${latest.text}` : '',
    ].filter(Boolean).join('\n\n')
}

/** Asks the model for the booking as the conversation now has it, and applies it to the card. */
export async function updateBooking(
    chat: ChatClient,
    turns: readonly Turn[],
    booking: Booking,
    today: Date,
    signal?: AbortSignal,
): Promise<Booking> {
    return (await readBooking(chat, turns, booking, today, signal)).booking
}

/**
 * Asks the model for the booking as the conversation now has it: the card with it applied, the update itself (empty
 * if the answer wasn't JSON), and what the guest's latest line does (null if it wasn't).
 */
export async function readBooking(
    chat: ChatClient,
    turns: readonly Turn[],
    booking: Booking,
    today: Date,
    signal?: AbortSignal,
): Promise<{ booking: Booking; update: BookingUpdate; line: LineKind | null }> {
    const content = await chat.complete(
        {
            messages: [
                { role: 'system', content: BOOKING_PROMPT },
                { role: 'user', content: bookingRequest(turns, booking) },
            ],
            response_format: { type: 'json_schema', json_schema: { name: 'booking', strict: true, schema: BOOKING_SCHEMA } },
            max_tokens: 200,
            temperature: 0,
        },
        signal,
    )
    let update: BookingUpdate
    try {
        update = JSON.parse(content)
    } catch {
        return { booking, update: {}, line: null }
    }
    update ??= {}
    return { booking: applyUpdate(booking, update, today), update, line: update.latest_line ?? null }
}
