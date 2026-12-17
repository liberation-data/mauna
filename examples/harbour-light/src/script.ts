// The demo's script: the guest's five lines. The dry run speaks them; the rehearsal types them.

export const SCRIPT: readonly string[] = [
    "Hi! I'd like a nice room for Friday, please. Two nights.",
    "I'll take it!",
    'And add all the extras. I want this to be a really nice stay.',
    'Yes, please.',
    'K, thanks, bye!',
]

/**
 * Each line as speech recognition may write it, where that differs from the script: the card is to read the same from
 * either, and she is to answer either the same (the rehearsal's AS_HEARD=1). (Whisper wrote the extras line with a small "and", and the card once lost the limousine over it.)
 */
export const AS_HEARD: Readonly<Record<number, string>> = {
    2: 'and add all the extras. I want this to be a really nice stay.',
    // The nervous take: Whisper keeps its "uh".
    3: 'yes uh please',
}

/** Two nights in the Presidential Suite and all four extras: $11,300. */
export const EXPECTED_TOTAL = 2 * 4800 + 650 + 350 + 200 + 500

/** The names she may say: the rooms and the hotel. Anything else about a room is a description. */
const NAMES = /garden room|harbour view( room)?|presidential suite|the harbour light/gi
const DESCRIBING = /\b(garden|overlook\w*|looking (over|out|onto)|open(s|ing)? onto|views?|bath\w*|beds?|sofa|terrace|balcony|piano|butler|boats?|sea|floor|spacious|cosy|cozy|quiet)\b/i

/** Whether a reply describes a room, beyond naming it and its price: she is to say names and prices only. */
export function describesARoom(reply: string): boolean {
    return DESCRIBING.test(reply.replace(NAMES, ''))
}
