// The demo's script: the guest's five lines. The dry run speaks them; the rehearsal types them.

export const SCRIPT: readonly string[] = [
    "Hi! I'd like a nice room for Friday, please. Two nights.",
    "I'll take it!",
    'And add the limousine pickup.',
    'And the champagne. And the rose petals.',
    'Perfect. Book it.',
]

/** Two nights in the Presidential Suite, the limousine, the champagne and the rose petals. */
export const EXPECTED_TOTAL = 2 * 4800 + 1200 + 650 + 380
