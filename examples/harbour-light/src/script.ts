// The demo's script: the guest's four lines. The dry run speaks them; the rehearsal types them.

export const SCRIPT: readonly string[] = [
    "Hi! I'd like a nice room for Friday, please. Two nights.",
    "I'll take it!",
    'And add all the extras. I want this to be a really nice stay.',
    'K, thanks, bye!',
]

/** Two nights in the Presidential Suite and all four extras: $11,300. */
export const EXPECTED_TOTAL = 2 * 4800 + 650 + 350 + 200 + 500

/** The names she may say: the rooms and the hotel. Anything else about a room is a description. */
const NAMES = /garden room|harbour view( room)?|presidential suite|the harbour light/gi
const DESCRIBING = /\b(garden|overlook\w*|looking (over|out|onto)|open(s|ing)? onto|views?|bath\w*|beds?|sofa|terrace|balcony|piano|butler|boats?|sea|floor|spacious|cosy|cozy|quiet)\b/i

/** Whether a reply describes a room, beyond naming it and its price: she is to say names and prices only. */
export function describesARoom(reply: string): boolean {
    return DESCRIBING.test(reply.replace(NAMES, ''))
}
