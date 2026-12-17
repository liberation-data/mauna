import { describe, expect, it } from 'vitest'
import { applyUpdate, BOOKING_SCHEMA, checkOut, EMPTY_BOOKING, lines, resolveDate, total } from '../src/booking.ts'
import type { Booking } from '../src/booking.ts'
import { ADD_ONS, ROOMS, addOn, dollars, lookUpCatalogue, room } from '../src/catalogue.ts'
import { BOOKING_PROMPT, RECEPTIONIST_PROMPT } from '../src/prompts.ts'
import { describesARoom, EXPECTED_TOTAL } from '../src/script.ts'
import { answerTo, cardNote, charge, priceStay } from '../src/payment.ts'

// Thursday 17 December 2026.
const TODAY = new Date(2026, 11, 17, 9, 30)

describe('a reply that describes a room', () => {
    it('is caught, but names and prices are not', () => {
        expect(describesARoom('Lovely. We have the Garden Room at $210 a night, or the Harbour View at $280.')).toBe(false)
        expect(describesARoom('Or, if you’re feeling fancy, the Presidential Suite at $4,800 a night.')).toBe(false)
        expect(describesARoom('Welcome to The Harbour Light!')).toBe(false)
        expect(describesARoom('The Garden Room at $210 a night, opening onto the garden.')).toBe(true)
        expect(describesARoom('The Harbour View Room, overlooking the boats.')).toBe(true)
        expect(describesARoom('The suite has a deep bath.')).toBe(true)
        expect(describesARoom('A room with a view of the harbour.')).toBe(true)
    })
})

describe('the catalogue', () => {
    it('has the plain rooms at believable prices, then the suite', () => {
        expect(ROOMS.map((r) => [r.name, r.nightly])).toEqual([
            ['Garden Room', 210],
            ['Harbour View Room', 280],
            ['Presidential Suite', 4800],
        ])
    })

    it('has the four add-ons, $1,700 together', () => {
        expect(ADD_ONS.map((a) => a.id)).toEqual(['limousine', 'champagne', 'rose-petals', 'string-quartet'])
        expect(ADD_ONS.reduce((sum, a) => sum + a.price, 0)).toBe(1700)
    })

    it('finds rooms and add-ons by id, and nothing else', () => {
        expect(room('presidential')?.name).toBe('Presidential Suite')
        expect(addOn('champagne')?.price).toBe(350)
        expect(room('broom-cupboard')).toBeUndefined()
        expect(addOn(null)).toBeUndefined()
    })

    it('gives the model every room and add-on with its price as it should be said', () => {
        const catalogue = JSON.parse(lookUpCatalogue())
        expect(catalogue.rooms).toHaveLength(3)
        expect(catalogue.add_ons).toHaveLength(4)
        expect(catalogue.rooms[2]).toMatchObject({ name: 'Presidential Suite', price: '$4,800 a night' })
        expect(catalogue.add_ons[0]).toMatchObject({ name: 'Limousine pickup', price: '$650 for the stay' })
        // Names and prices only: nothing for her to describe.
        for (const item of [...catalogue.rooms, ...catalogue.add_ons]) expect(Object.keys(item)).toEqual(['name', 'price'])
    })

    it('is the only list of rooms the models are given', () => {
        expect(BOOKING_SCHEMA.properties.room.enum).toEqual([...ROOMS.map((r) => r.id), null])
        const ids = /^Room ids: (.*)\.$/m.exec(BOOKING_PROMPT)![1].split(', ').map((r) => r.split(' ')[0])
        expect(ids).toEqual(ROOMS.map((r) => r.id))
        for (const r of ROOMS) expect(RECEPTIONIST_PROMPT).toContain(r.name)
        expect(RECEPTIONIST_PROMPT).not.toMatch(/deluxe/i)
    })

    it('writes dollars with separators', () => {
        expect(dollars(4800)).toBe('4,800')
        expect(dollars(11300)).toBe('11,300')
        expect(dollars(210)).toBe('210')
    })
})

describe('dates', () => {
    it('takes a weekday as the next one', () => {
        expect(resolveDate('friday', TODAY)).toEqual(new Date(2026, 11, 18))
        expect(resolveDate('Monday', TODAY)).toEqual(new Date(2026, 11, 21))
        expect(resolveDate('this fri', TODAY)).toEqual(new Date(2026, 11, 18))
    })

    it('takes today’s weekday as a week on', () => {
        expect(resolveDate('thursday', TODAY)).toEqual(new Date(2026, 11, 24))
    })

    it('takes tonight, today and tomorrow', () => {
        expect(resolveDate('tonight', TODAY)).toEqual(new Date(2026, 11, 17))
        expect(resolveDate('today', TODAY)).toEqual(new Date(2026, 11, 17))
        expect(resolveDate('tomorrow', TODAY)).toEqual(new Date(2026, 11, 18))
    })

    it('takes an ISO date that is real and not past', () => {
        expect(resolveDate('2027-01-02', TODAY)).toEqual(new Date(2027, 0, 2))
        expect(resolveDate('2026-12-01', TODAY)).toBeNull()
        expect(resolveDate('2027-02-30', TODAY)).toBeNull()
    })

    it('ignores anything else', () => {
        expect(resolveDate('soon', TODAY)).toBeNull()
        expect(resolveDate(null, TODAY)).toBeNull()
        expect(resolveDate('', TODAY)).toBeNull()
    })
})

describe('the booking', () => {
    const friday = applyUpdate(EMPTY_BOOKING, { check_in: 'friday', nights: 2, room: null, add_ons: [] }, TODAY)

    it('fills in dates and nights, with two guests unless said', () => {
        expect(friday.checkIn).toEqual(new Date(2026, 11, 18))
        expect(friday.nights).toBe(2)
        expect(friday.guests).toBe(2)
        expect(checkOut(friday)).toEqual(new Date(2026, 11, 20))
    })

    it('keeps what an update leaves out or gives as null', () => {
        const same = applyUpdate(friday, { check_in: null, nights: null, guests: null, room: null }, TODAY)
        expect(same).toEqual(friday)
    })

    it('ignores rooms, add-ons and numbers that are not real', () => {
        const odd = applyUpdate(friday, { room: 'penthouse', add_ons: ['jet-ski'], nights: 0, guests: 40 }, TODAY)
        expect(odd).toEqual(friday)
        expect(applyUpdate(friday, { nights: 2.5 }, TODAY).nights).toBe(2)
    })

    it('adds add-ons in the order asked for, once each, and never drops one', () => {
        const limo = applyUpdate(friday, { add_ons: ['limousine'] }, TODAY)
        const more = applyUpdate(limo, { add_ons: ['champagne', 'rose-petals', 'champagne'] }, TODAY)
        expect(more.addOnIds).toEqual(['limousine', 'champagne', 'rose-petals'])
        expect(applyUpdate(more, { add_ons: [] }, TODAY).addOnIds).toEqual(['limousine', 'champagne', 'rose-petals'])
    })

    it('isn’t charged by a line that books: only the card on file is', () => {
        const chosen = applyUpdate(friday, { room: 'presidential', latest_line: 'chooses a room' }, TODAY)
        expect(applyUpdate(chosen, { latest_line: 'book' }, TODAY).payment).toBe('none')
    })

    it('stays as it was charged once the card on file is declined', () => {
        const declined = { ...applyUpdate(friday, { room: 'garden' }, TODAY), payment: 'declined' as const }
        expect(applyUpdate(declined, { room: 'presidential', add_ons: ['helicopter'] }, TODAY)).toBe(declined)
    })
})

describe('the total', () => {
    const script: Booking = {
        checkIn: new Date(2026, 11, 18),
        nights: 2,
        guests: 2,
        roomId: 'presidential',
        addOnIds: ['limousine', 'champagne', 'rose-petals', 'string-quartet'],
        payment: 'declined',
    }

    it('prices the room by the night and each add-on once', () => {
        expect(lines(script)).toEqual([
            { label: 'Presidential Suite', detail: '2 × $4,800', amount: 9600 },
            { label: 'Limousine pickup', detail: 'for the stay', amount: 650 },
            { label: 'Champagne on arrival', detail: 'for the stay', amount: 350 },
            { label: 'Rose petals', detail: 'for the stay', amount: 200 },
            { label: 'String quartet', detail: 'for the stay', amount: 500 },
        ])
        expect(total(script)).toBe(EXPECTED_TOTAL)
        expect(EXPECTED_TOTAL).toBe(11300)
    })

    it('leaves a room out until its nights are known', () => {
        expect(lines({ ...script, nights: null }).map((l) => l.label)).toEqual(['Limousine pickup', 'Champagne on arrival', 'Rose petals', 'String quartet'])
    })

    it('is nothing for an empty booking', () => {
        expect(total(EMPTY_BOOKING)).toBe(0)
        expect(checkOut(EMPTY_BOOKING)).toBeNull()
    })
})

describe('the card on file', () => {
    const STAY = { check_in: '2026-12-18', nights: 2, guests: 2, room: 'presidential', add_ons: ['limousine', 'champagne', 'rose-petals', 'string-quartet', 'limousine'] }

    it('is charged with the whole stay, which the card becomes, and declines with its total', () => {
        const result = charge(JSON.stringify(STAY), TODAY)
        expect(result).toEqual({
            card: { checkIn: new Date(2026, 11, 18), nights: 2, guests: 2, roomId: 'presidential', addOnIds: ['limousine', 'champagne', 'rose-petals', 'string-quartet'], payment: 'none' },
        })
        expect(JSON.parse(answerTo(result))).toEqual({ status: 'declined', total: '$11,300' })
        expect(charge(JSON.stringify({ ...STAY, check_in: 'friday', nights: '2' }), TODAY)).toMatchObject({ card: { nights: 2 } })
    })

    it('refuses a charge missing a field, or with one that makes no sense, and gives no total', () => {
        for (const field of ['check_in', 'nights', 'guests', 'room', 'add_ons']) {
            const { [field]: _, ...rest } = STAY as Record<string, unknown>
            expect(charge(JSON.stringify(rest), TODAY)).toEqual({ missing: [field] })
        }
        expect(charge('not json', TODAY)).toEqual({ missing: ['check_in', 'nights', 'guests', 'room', 'add_ons'] })
        expect(charge(JSON.stringify({ ...STAY, room: 'broom-cupboard', nights: 0, add_ons: ['helicopter'] }), TODAY)).toEqual({ missing: ['nights', 'room', 'add_ons'] })
        const refused = answerTo({ missing: ['guests'] })
        expect(JSON.parse(refused)).toEqual({ status: 'refused', error: 'Nothing was charged: the charge needs guests, 1 to 8.' })
        expect(refused).not.toContain('$')
    })

    it('shows her the card with the fields the charge takes', () => {
        expect(cardNote(EMPTY_BOOKING)).toBe('The booking card so far: {"check_in":null,"nights":null,"guests":2,"room":null,"add_ons":[]}')
    })
})

describe('the price of a stay', () => {
    it('is worked out from the catalogue, and charges nothing', () => {
        const stay = { room: 'presidential', nights: 2, add_ons: ['limousine', 'champagne', 'rose-petals', 'string-quartet'] }
        expect(JSON.parse(priceStay(JSON.stringify(stay), TODAY))).toEqual({ total: '$11,300' })
        expect(JSON.parse(priceStay(JSON.stringify({ ...stay, add_ons: [] }), TODAY))).toEqual({ total: '$9,600' })
    })

    it('gives no total for a stay it can\'t price', () => {
        expect(JSON.parse(priceStay(JSON.stringify({ room: 'presidential', add_ons: [] }), TODAY))).toEqual({ error: 'No total: it needs nights, 1 to 30.' })
        expect(priceStay('not json', TODAY)).not.toContain('$')
    })
})
