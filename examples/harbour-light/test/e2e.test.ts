import { describe, expect, it } from 'vitest'
import { ClockPlayback, heardAsWritten, readWav, wav, words } from '../scripts/e2e.ts'

describe('the e2e run', () => {
    it('compares words as speech recognition writes them', () => {
        expect(words("Hi! I’d like a nice room for Friday, please.")).toBe("hi i'd like a nice room for friday please")
        expect(words('That comes to $11,300.')).toBe(words('That comes to $11300'))
        expect(words('Two nights')).not.toBe(words('Three nights'))
    })

    it('takes a guest line as the script or AS_HEARD has it, by the same line', () => {
        expect(heardAsWritten(0, "Hi! I'd like a nice room for Friday, please. Two nights.")).toBe(true)
        expect(heardAsWritten(3, 'Yes, uh, please.')).toBe(true)
        expect(heardAsWritten(2, 'Yes, uh, please.')).toBe(false)
        expect(heardAsWritten(4, 'K, thanks.')).toBe(false)
    })

    it('reads back the WAV it writes', () => {
        const samples = Int16Array.from([0, 1, -1, 32767, -32768])
        expect(Array.from(readWav(wav(samples), 'test'))).toEqual(Array.from(samples))
    })

    it('reads a data chunk sized past the end, as a streamed WAV may have, to the end', () => {
        const bytes = Buffer.concat([wav(Int16Array.from([1, 2, 3])), Buffer.from([9])])
        bytes.writeUInt32LE(0xffffffff, 40)
        expect(Array.from(readWav(bytes, 'test'))).toEqual([1, 2, 3])
    })

    it('refuses a WAV at another rate', () => {
        const bytes = wav(Int16Array.from([1]))
        bytes.writeUInt32LE(16000, 24)
        expect(() => readWav(bytes, 'guest-1.wav')).toThrow(/guest-1\.wav: not mono/)
    })

    it('takes what was played in order, cut where it was stopped, then starts afresh', () => {
        const playback = new ClockPlayback()
        const second = new Int16Array(24000).fill(2)
        const first = new Int16Array(24000).fill(1)
        // Queued out of order: the second second first.
        playback.play(second, 1)
        playback.play(first, 0)
        expect(playback.take().length).toBe(48000)
        playback.play(first, 0)
        playback.play(second, 1)
        Object.defineProperty(playback, 'currentTime', { get: () => 1.5 })
        playback.stopAll()
        const cut = playback.take()
        expect(cut.length).toBe(36000)
        expect(cut[23999]).toBe(1)
        expect(cut[24000]).toBe(2)
        expect(playback.take().length).toBe(0)
    })
})
