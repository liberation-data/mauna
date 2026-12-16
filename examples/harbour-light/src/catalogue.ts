// The Harbour Light's catalogue: its rooms and the extras a stay can carry. Every price is in US dollars. A room is
// charged by the night; an add-on once for the stay.

export type RoomId = 'garden' | 'harbour-view' | 'deluxe-king' | 'presidential'
export type AddOnId = 'limousine' | 'champagne' | 'rose-petals' | 'string-quartet' | 'helicopter'

export interface Room {
    readonly id: RoomId
    readonly name: string
    readonly nightly: number
    readonly sleeps: number
    readonly about: string
}

export interface AddOn {
    readonly id: AddOnId
    readonly name: string
    readonly price: number
    readonly about: string
}

export const ROOMS: readonly Room[] = [
    { id: 'garden', name: 'Garden Room', nightly: 210, sleeps: 2, about: 'a queen bed, opening onto the garden' },
    { id: 'harbour-view', name: 'Harbour View Room', nightly: 280, sleeps: 2, about: 'a king bed, looking over the boats' },
    { id: 'deluxe-king', name: 'Deluxe King', nightly: 340, sleeps: 2, about: 'a king bed, a sofa and a deep bath' },
    {
        id: 'presidential',
        name: 'Presidential Suite',
        nightly: 4800,
        sleeps: 4,
        about: 'the whole top floor: a terrace, a grand piano and a butler called Geoffrey',
    },
]

export const ADD_ONS: readonly AddOn[] = [
    { id: 'limousine', name: 'Limousine pickup', price: 1200, about: 'a stretch limousine from the airport' },
    { id: 'champagne', name: 'Champagne on arrival', price: 650, about: 'a magnum of vintage champagne, on ice' },
    { id: 'rose-petals', name: 'Rose petals', price: 380, about: 'rose petals from the door to the bed' },
    { id: 'string-quartet', name: 'String quartet', price: 2400, about: 'a string quartet on the terrace for an evening' },
    { id: 'helicopter', name: 'Helicopter transfer', price: 3900, about: 'a helicopter from the airport to the roof' },
]

export const ROOM_IDS = ROOMS.map((r) => r.id)
export const ADD_ON_IDS = ADD_ONS.map((a) => a.id)

export function room(id: string | null | undefined): Room | undefined {
    return ROOMS.find((r) => r.id === id)
}

export function addOn(id: string | null | undefined): AddOn | undefined {
    return ADD_ONS.find((a) => a.id === id)
}

/**
 * The one tool the model has: everything the hotel offers, as the model reads it. The catalogue is small, so it is
 * given whole: a model that looked up the rooms alone would make up the add-ons' prices later. Prices are whole
 * dollars and say how they are charged, so the model quotes them as they are.
 */
export function lookUpCatalogue(): string {
    return JSON.stringify({
        rooms: ROOMS.map((r) => ({ name: r.name, price: `$${dollars(r.nightly)} a night`, about: r.about })),
        add_ons: ADD_ONS.map((a) => ({ name: a.name, price: `$${dollars(a.price)} for the stay`, about: a.about })),
    })
}

export const CATALOGUE_TOOL = {
    type: 'function',
    function: {
        name: 'look_up_catalogue',
        description: "The Harbour Light's rooms and add-ons, with their prices. Look them up before quoting a price.",
        parameters: { type: 'object', properties: {} },
    },
} as const

/** A whole number of dollars with thousands separators: 4800 → "4,800". */
export function dollars(amount: number): string {
    return Math.round(amount).toLocaleString('en-US')
}
