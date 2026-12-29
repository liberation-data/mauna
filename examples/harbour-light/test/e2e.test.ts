import { describe, expect, it } from 'vitest'
import { chargeLatency, ClockPlayback, heardAsWritten, latencyChecks, LIMITS, readWav, wav, words } from '../scripts/e2e.ts'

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
    it('keeps her speech for hearing back, not the working sound', () => {
        const playback = new ClockPlayback()
        playback.play(new Int16Array(240).fill(9), 0, true)
        playback.play(new Int16Array(240).fill(1), 0.01)
        expect(Array.from(new Set(playback.take()))).toEqual([1])
    })
    it('judges each reply by its kind, the charge from when she began it', () => {
        const checks = latencyChecks([2746, 1559, 3332, 4409], 2909)
        expect(checks.map((c) => [c.kind, c.ms, c.limit])).toEqual([
            ['tool', 2746, LIMITS.tool],
            ['plain', 1559, LIMITS.plain],
            ['tool', 3332, LIMITS.tool],
            ['charge', 2909, LIMITS.charge],
        ])
        expect(checks.every((c) => c.ms <= c.limit)).toBe(true)
        // a charge with no reply after it heard, or a reply missing, fails rather than passing unmeasured
        expect(latencyChecks([2746, 1559], null).filter((c) => c.ms > c.limit).map((c) => c.reply)).toEqual([3, 4])
    })
    it("times the charge's reply from when she began it to her first audio after it, not the working sound's", () => {
        // She stops typing as she speaks: 'processing-ended' comes with her first audio after the charge.
        const quiet = [
            { cue: 'processing-started' as const, t: 10000, what: 'charge' },
            { cue: 'processing-ended' as const, t: 12909 },
            { cue: 'speech-started' as const, t: 12909 },
        ]
        expect(chargeLatency(quiet)).toBe(2909)
        // She spoke before the charge: her reply's 'speech-started' came first, and none follows the charge.
        const spokeFirst = [
            { cue: 'speech-started' as const, t: 9000 },
            { cue: 'processing-started' as const, t: 10000, what: 'charge' },
            { cue: 'processing-ended' as const, t: 12909 },
        ]
        expect(chargeLatency(spokeFirst)).toBe(2909)
        expect(chargeLatency([{ cue: 'processing-started' as const, t: 10000, what: 'charge' }])).toBeNull()
        // She typed earlier while she priced the stay: only the charge's counts.
        const pricedFirst = [
            { cue: 'processing-started' as const, t: 5000, what: 'price' },
            { cue: 'processing-ended' as const, t: 6000 },
            ...quiet,
        ]
        expect(chargeLatency(pricedFirst)).toBe(2909)
    })
})
