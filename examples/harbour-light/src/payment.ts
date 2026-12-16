// The card on file. It is made up, as the whole hotel is: there is no card, no number and no processor behind it, and
// it always declines. The model charges it when the guest says to book, and the booking card shows the result.

export const CHARGE_TOOL = {
    type: 'function',
    function: {
        name: 'charge_card_on_file',
        description: "Charges the stay to the guest's card on file. Call it when the guest tells you to book.",
        parameters: { type: 'object', properties: {} },
    },
} as const

/** What charging the card on file gives: always declined. */
export function chargeCardOnFile(): string {
    return JSON.stringify({ status: 'declined' })
}
