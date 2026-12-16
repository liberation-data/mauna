// The demo's script: the guest's six lines. The dry run speaks them; the rehearsal types them.

export const SCRIPT: readonly string[] = [
    "Hi! I'd like a nice room for Friday, please. Two nights.",
    "I'll take it!",
    'And add the limousine pickup.',
    'And the champagne. And the rose petals.',
    'Perfect. Book it.',
    'K, thanks, bye!',
]

/** Two nights in the Presidential Suite, the limousine, the champagne and the rose petals. */
export const EXPECTED_TOTAL = 2 * 4800 + 1200 + 650 + 380

/** The names she may say: the rooms and the hotel. Anything else about a room is a description. */
const NAMES = /garden room|harbour view( room)?|presidential suite|the harbour light/gi
const DESCRIBING = /\b(garden|overlook\w*|looking (over|out|onto)|open(s|ing)? onto|views?|bath\w*|beds?|sofa|terrace|balcony|piano|butler|boats?|sea|floor|spacious|cosy|cozy|quiet)\b/i

/** Whether a reply describes a room, beyond naming it and its price: she is to say names and prices only. */
export function describesARoom(reply: string): boolean {
    return DESCRIBING.test(reply.replace(NAMES, ''))
}
