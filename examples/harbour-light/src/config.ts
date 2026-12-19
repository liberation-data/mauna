// Where the services are and which models to use, from Vite's environment (VITE_*), with the defaults the README's
// setup gives: Mauna as a plugin in a Fornax4j server on this machine.

const env = import.meta.env

export const config = {
    /** Mauna: listen and speak, Deepgram's protocol. */
    maunaUrl: env.VITE_MAUNA_URL ?? 'http://localhost:54155',
    /** Mauna asks keyless clients on this machine for nothing; a keyed Mauna wants a key or a short-lived token. */
    maunaKey: env.VITE_MAUNA_KEY ?? 'local',
    /** The Fornax4j server: its OpenAI-compatible chat API. */
    fornaxUrl: env.VITE_FORNAX_URL ?? 'http://localhost:54154',
    listenModel: env.VITE_LISTEN_MODEL ?? 'whisper-large-v3-turbo',
    chatModel: env.VITE_CHAT_MODEL ?? 'qwen3-4b',
    voice: env.VITE_VOICE ?? 'kokoro-af_heart',
    /** The voice's pace: 1.15 times Kokoro's own, which is a little slow for a front desk. Mauna takes 0.7 to 1.5. */
    speed: Number(env.VITE_SPEED || 1.15),
    /** How long a silence ends the guest's turn, in ms. */
    endpointing: Number(env.VITE_ENDPOINTING ?? 500),
    /**
     * The typing sound, as a URL the page can fetch, to play while she prices the stay or charges the card on file: by default our own
     * recording, public/sounds/typing.ogg. If it won't load, the app makes its own key clicks.
     */
    typingSound: env.VITE_TYPING_SOUND || `${env.BASE_URL}sounds/typing.ogg`,
    /** Dev only: report timing cues to the dev server (see vite.config.ts). */
    cues: env.DEV && env.VITE_CUES === '1',
}

/** Each model's name as it is shown, by the id it is asked for by. An id not here is shown as it is. */
const NAMES: Record<string, string> = {
    'whisper-large-v3-turbo': 'Whisper large-v3-turbo',
    'whisper-base.en': 'Whisper base.en',
    'qwen3-4b': 'Qwen3 4B Instruct 2507',
    'qwen3-0.6b': 'Qwen3 0.6B',
    kokoro: 'Kokoro 82M',
}

export function modelName(id: string): string {
    const model = id.startsWith('kokoro-') ? 'kokoro' : id
    return NAMES[model] ?? id
}

/** The models the app uses, by their shown names: listening, answering, speaking. */
export function modelNames(): string[] {
    return [config.listenModel, config.chatModel, config.voice].map(modelName)
}
