// The card on file. It is made up, as the whole hotel is: there is no card, no number and no processor behind it, and
// it always declines. The model charges it with the stay; the app puts that on the booking card and gives back the
// card's total, so the figure she quotes is the card's, never the model's arithmetic.

import { total } from './booking.ts'
import type { Booking, BookingUpdate } from './booking.ts'
import { ADD_ON_IDS, dollars, ROOM_IDS } from './catalogue.ts'

export const CHARGE_TOOL = {
    type: 'function',
    function: {
        name: 'charge_card_on_file',
        description: "Charges the stay to the guest's card on file: the room, the nights and the add-ons. Gives the total.",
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

/**
 * The stay a charge asks for, from the tool call's JSON, as an update to the card (which checks it against the
 * catalogue). Nothing, if it can't be read: the charge still goes through, and is still declined.
 */
export function stayCharged(args: string): BookingUpdate {
    let asked: unknown
    try {
        asked = JSON.parse(args)
    } catch {
        return {}
    }
    if (typeof asked !== 'object' || asked === null) return {}
    const { room, nights, add_ons } = asked as Record<string, unknown>
    return {
        room: typeof room === 'string' ? room : null,
        nights: nights === null || nights === undefined || nights === '' || !Number.isFinite(Number(nights)) ? null : Number(nights),
        add_ons: Array.isArray(add_ons) ? add_ons.map(String) : [],
    }
}

/** The card on file's answer to a charge of the card as it now is: always declined, with its total. */
export function declined(card: Booking): string {
    return JSON.stringify({ status: 'declined', total: `$${dollars(total(card))}` })
}
