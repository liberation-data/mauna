import { describe, expect, it } from 'vitest'
import { PendingAudio } from '../src/pending-audio.ts'

const chunk = (value: number, bytes = 4) => new Uint8Array(bytes).fill(value).buffer

describe('PendingAudio', () => {
    it('gives back what it kept, oldest first, and is empty after', () => {
        const pending = new PendingAudio(100)
        pending.push(chunk(1), 10)
        pending.push(chunk(2), 20)
        expect(pending.drain().map((c) => new Uint8Array(c)[0])).toEqual([1, 2])
        expect(pending.drain()).toEqual([])
    })

    it('drops the oldest past its size, and says when the audio kept now starts', () => {
        const pending = new PendingAudio(8)
        expect(pending.push(chunk(1), 10)).toBe(10)
        expect(pending.push(chunk(2), 20)).toBe(10)
        expect(pending.push(chunk(3), 30)).toBe(20)
        expect(pending.drain().map((c) => new Uint8Array(c)[0])).toEqual([2, 3])
    })

    it('keeps the newest chunk even when it is over the size alone', () => {
        const pending = new PendingAudio(2)
        pending.push(chunk(1), 10)
        expect(pending.push(chunk(2), 20)).toBe(20)
        expect(pending.drain().map((c) => new Uint8Array(c)[0])).toEqual([2])
    })
})
