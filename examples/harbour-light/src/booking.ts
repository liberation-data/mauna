// The booking card's state. The model never writes it directly: after each turn it emits a small JSON (constrained
// by BOOKING_SCHEMA), and the app checks that against the catalogue and works out the dates and totals itself, so
// a figure on the card is never the model's arithmetic.

import { ADD_ON_IDS, addOn, ROOM_IDS, room } from './catalogue.ts'
import type { AddOnId, RoomId } from './catalogue.ts'

export interface Booking {
    /** The first night, as a local calendar date. */
    readonly checkIn: Date | null
    readonly nights: number | null
    readonly guests: number
    readonly roomId: RoomId | null
    readonly addOnIds: readonly AddOnId[]
    readonly confirmed: boolean
}

export const DEFAULT_GUESTS = 2

export const EMPTY_BOOKING: Booking = {
    checkIn: null,
    nights: null,
    guests: DEFAULT_GUESTS,
    roomId: null,
    addOnIds: [],
    confirmed: false,
}

/** What the model emits after a turn: the booking as the guest has asked for it so far. */
export interface BookingUpdate {
    readonly check_in?: string | null
    readonly nights?: number | null
    readonly guests?: number | null
    readonly room?: string | null
    readonly add_ons?: readonly string[] | null
    /**
     * What the guest's latest line does. Only `book` confirms. A small model asked yes-or-no "has the guest asked to
     * book?" says yes to "I'll take it"; choosing among these it tells the two apart.
     */
    readonly latest_line?: LineKind | null
}

export const LINE_KINDS = ['asks for a room', 'chooses a room', 'adds an extra', 'book', 'other'] as const
export type LineKind = (typeof LINE_KINDS)[number]

const WEEKDAYS = ['sunday', 'monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday']

export const BOOKING_SCHEMA = {
    type: 'object',
    properties: {
        check_in: {
            type: ['string', 'null'],
            description: 'The first night: a weekday name such as "friday", "tomorrow", "tonight", or YYYY-MM-DD',
        },
        nights: { type: ['integer', 'null'] },
        guests: { type: ['integer', 'null'] },
        room: { enum: [...ROOM_IDS, null] },
        add_ons: { type: 'array', items: { enum: [...ADD_ON_IDS] } },
        latest_line: { enum: [...LINE_KINDS] },
    },
    required: ['latest_line', 'check_in', 'nights', 'guests', 'room', 'add_ons'],
} as const

/**
 * The booking after an update. Anything the update leaves out, or gives as null, stays as it was; anything not in the
 * catalogue, or out of range, is ignored rather than shown. Add-ons only accumulate: the script never takes one away,
 * and a small model forgetting one it listed last turn shouldn't make the card lose it. A confirmed booking stays
 * confirmed and unchanged.
 */
export function applyUpdate(booking: Booking, update: BookingUpdate, today: Date): Booking {
    if (booking.confirmed) return booking
    const checkIn = resolveDate(update.check_in, today) ?? booking.checkIn
    const nights = inRange(update.nights, 1, 30) ?? booking.nights
    const guests = inRange(update.guests, 1, 8) ?? booking.guests
    const roomId = room(update.room)?.id ?? booking.roomId
    const added = (update.add_ons ?? []).map((id) => addOn(id)?.id).filter((id): id is AddOnId => !!id)
    const addOnIds = [...booking.addOnIds, ...added.filter((id, i) => !booking.addOnIds.includes(id) && added.indexOf(id) === i)]
    const confirmed = update.latest_line === 'book' && isComplete({ ...booking, checkIn, nights, roomId })
    return { checkIn, nights, guests, roomId, addOnIds, confirmed }
}

/** Whether there is enough to book: dates and a room. */
export function isComplete(booking: Pick<Booking, 'checkIn' | 'nights' | 'roomId'>): boolean {
    return booking.checkIn !== null && booking.nights !== null && booking.roomId !== null
}

export interface Line {
    readonly label: string
    readonly detail: string
    readonly amount: number
}

/** The card's priced lines, room first, add-ons in the order asked for. A room needs its nights to be priced. */
export function lines(booking: Booking): Line[] {
    const out: Line[] = []
    const r = room(booking.roomId)
    if (r && booking.nights !== null) {
        out.push({ label: r.name, detail: `${booking.nights} × $${r.nightly.toLocaleString('en-US')}`, amount: r.nightly * booking.nights })
    }
    for (const id of booking.addOnIds) {
        const a = addOn(id)
        if (a) out.push({ label: a.name, detail: 'for the stay', amount: a.price })
    }
    return out
}

export function total(booking: Booking): number {
    return lines(booking).reduce((sum, line) => sum + line.amount, 0)
}

/** The night after the last, or null without both. */
export function checkOut(booking: Booking): Date | null {
    if (!booking.checkIn || booking.nights === null) return null
    return addDays(booking.checkIn, booking.nights)
}

/**
 * A date as the model gives it, from the guest's words: a weekday name is the next such day (a Friday asked for on a
 * Friday is a week on, as "for Friday" means), "tonight" and "today" are today, "tomorrow" the day after, and
 * YYYY-MM-DD that date if it isn't past. Anything else is null.
 */
export function resolveDate(text: string | null | undefined, today: Date): Date | null {
    if (!text) return null
    const t = text.trim().toLowerCase().replace(/^(this|next|on)\s+/, '')
    const start = startOfDay(today)
    if (t === 'tonight' || t === 'today') return start
    if (t === 'tomorrow') return addDays(start, 1)
    const day = WEEKDAYS.findIndex((w) => t === w || t === w.slice(0, 3))
    if (day >= 0) {
        const ahead = (day - start.getDay() + 7) % 7 || 7
        return addDays(start, ahead)
    }
    const iso = /^(\d{4})-(\d{2})-(\d{2})$/.exec(t)
    if (iso) {
        const date = new Date(Number(iso[1]), Number(iso[2]) - 1, Number(iso[3]))
        const valid = date.getMonth() === Number(iso[2]) - 1 && date.getDate() === Number(iso[3])
        return valid && date >= start ? date : null
    }
    return null
}

function inRange(n: number | null | undefined, min: number, max: number): number | null {
    return typeof n === 'number' && Number.isInteger(n) && n >= min && n <= max ? n : null
}

function startOfDay(d: Date): Date {
    return new Date(d.getFullYear(), d.getMonth(), d.getDate())
}

function addDays(d: Date, days: number): Date {
    return new Date(d.getFullYear(), d.getMonth(), d.getDate() + days)
}
