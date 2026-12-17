// The card on file. It is made up, as the whole hotel is: there is no card, no number and no processor behind it, and
// it always declines. The model charges it with the whole stay; the booking card becomes exactly that stay, and she is
// told its total, worked out by the app, so the figure she quotes is never the model's arithmetic.

import { applyUpdate, EMPTY_BOOKING, total } from './booking.ts'
import type { Booking } from './booking.ts'
import { ADD_ON_IDS, addOn, dollars, room, ROOM_IDS } from './catalogue.ts'

export const CHARGE_TOOL = {
    type: 'function',
    function: {
        name: 'charge_card_on_file',
        description: "Charges the whole stay to the guest's card on file: the booking card's stay, with its add-ons and any the guest just asked for. Gives the total.",
        parameters: {
            type: 'object',
            properties: {
                check_in: { type: 'string', description: 'The first night, YYYY-MM-DD.' },
                nights: { type: 'integer' },
                guests: { type: 'integer' },
                room: { enum: [...ROOM_IDS] },
                add_ons: { type: 'array', items: { enum: [...ADD_ON_IDS] } },
            },
            required: ['check_in', 'nights', 'guests', 'room', 'add_ons'],
        },
    },
} as const

export const PRICE_TOOL = {
    type: 'function',
    function: {
        name: 'price_stay',
        description: 'Gives the total for a stay: the room for the nights, and the add-ons. Charges nothing.',
        parameters: {
            type: 'object',
            properties: {
                room: { enum: [...ROOM_IDS] },
                nights: { type: 'integer' },
                add_ons: { type: 'array', items: { enum: [...ADD_ON_IDS] } },
            },
            required: ['room', 'nights', 'add_ons'],
        },
    },
} as const

/** A tool call's JSON arguments as an object; empty if it can't be read, so every field is missing. */
function readArgs(args: string): Record<string, unknown> {
    try {
        const parsed: unknown = JSON.parse(args)
        if (typeof parsed === 'object' && parsed !== null) return parsed as Record<string, unknown>
    } catch {
        // Nothing it could read.
    }
    return {}
}

/** The total for the stay in `args` (the tool call's JSON), from the catalogue; refused if a field is missing. */
export function priceStay(args: string, today: Date): string {
    const asked = readArgs(args)
    // Priced as a charge would be, with a date and guests that don't change the total.
    const result = charge(JSON.stringify({ ...asked, check_in: 'tomorrow', guests: 1 }), today)
    if ('missing' in result) return JSON.stringify({ error: `No total: it needs ${result.missing.map((f) => NEEDS[f] ?? f).join(', ')}.` })
    return JSON.stringify({ total: `$${dollars(total(result.card))}` })
}

/** A charge: the booking card as charged, or, refused, the fields it lacked or couldn't use. */
export type Charge = { readonly card: Booking } | { readonly missing: readonly string[] }

/**
 * Charges the card on file with the stay in `args` (the tool call's JSON). Every field must be there and make sense
 * (a date, nights, guests, a room and add-ons from the catalogue); otherwise nothing is charged.
 */
export function charge(args: string, today: Date): Charge {
    const asked = readArgs(args)
    const number = (v: unknown) => (typeof v === 'number' ? v : typeof v === 'string' && v.trim() !== '' ? Number(v) : null)
    const addOns = Array.isArray(asked.add_ons) ? asked.add_ons.map(String) : null
    const guests = number(asked.guests)
    const card = applyUpdate(
        EMPTY_BOOKING,
        {
            check_in: typeof asked.check_in === 'string' ? asked.check_in : null,
            nights: number(asked.nights),
            guests,
            room: typeof asked.room === 'string' ? asked.room : null,
            add_ons: addOns,
        },
        today,
    )
    const missing = [
        card.checkIn ? null : 'check_in',
        card.nights ? null : 'nights',
        // The empty card has the usual two guests: the charge must say how many itself, and the card take it.
        guests !== null && card.guests === guests ? null : 'guests',
        room(card.roomId) ? null : 'room',
        addOns && addOns.every((id) => addOn(id)) ? null : 'add_ons',
    ].filter((f): f is string => f !== null)
    return missing.length ? { missing } : { card }
}

/** What each field of a charge must be, for a refusal to say. */
const NEEDS: Record<string, string> = {
    check_in: 'check_in, a date that is not in the past (YYYY-MM-DD)',
    nights: 'nights, 1 to 30',
    guests: 'guests, 1 to 8',
    room: "room, one of the catalogue's",
    add_ons: "add_ons, the catalogue's (or none)",
}

/** The card on file's answer to a charge: declined, with the stay's total; or refused, with no total. */
export function answerTo(result: Charge): string {
    if ('card' in result) return JSON.stringify({ status: 'declined', total: `$${dollars(total(result.card))}` })
    return JSON.stringify({ status: 'refused', error: `Nothing was charged: the charge needs ${result.missing.map((f) => NEEDS[f] ?? f).join(', ')}.` })
}

/** Refused: the card changed (an earlier line's read landed) after she was shown it. She charges again from it. */
export function changedCardAnswer(card: Booking): string {
    return JSON.stringify({ status: 'refused', error: `Nothing was charged: the booking card has changed. ${cardNote(card)}. Call again with the stay as it has it.` })
}

/** The booking card as she is shown it, to charge the stay with: the fields the charge takes. */
export function cardNote(card: Booking): string {
    const d = card.checkIn
    const checkIn = d ? `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}` : null
    const stay = { check_in: checkIn, nights: card.nights, guests: card.guests, room: card.roomId, add_ons: card.addOnIds }
    return `The booking card so far: ${JSON.stringify(stay)}`
}
