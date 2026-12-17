// Rehearses the demo's script with a chat model, as text, to see whether the model keeps to it: the four lines, with
// the guest cutting in as the Presidential Suite is offered, and again as she asks for another card. Prints each
// turn, what was checked, and how long the model took; exits 1 if any run went off script.
//
//   FORNAX_URL=http://127.0.0.1:54154 CHAT_MODEL=qwen3-4b RUNS=5 node scripts/rehearse.ts

import { EMPTY_BOOKING, total } from '../src/booking.ts'
import type { Booking } from '../src/booking.ts'
import { fornaxChat } from '../src/chat.ts'
import { Conversation } from '../src/conversation.ts'
import { DECLINE_LINE, RECEPTIONIST_PROMPT } from '../src/prompts.ts'
import { readBooking, runReply, updateBooking } from '../src/reply.ts'
import { describesARoom, EXPECTED_TOTAL, SCRIPT } from '../src/script.ts'

const url = process.env.FORNAX_URL ?? 'http://127.0.0.1:54154'
const model = process.env.CHAT_MODEL ?? 'qwen3-4b'
const runs = Number(process.env.RUNS ?? 3)
const chat = fornaxChat(url, model)
const today = new Date()

interface Check {
    readonly ok: boolean
    readonly what: string
}

async function rehearse(run: number): Promise<boolean> {
    const conversation = new Conversation(RECEPTIONIST_PROMPT)
    let booking: Booking = EMPTY_BOOKING
    const checks: Check[] = []
    const check = (ok: boolean, what: string) => checks.push({ ok, what })
    for (let line = 0; line < SCRIPT.length; line++) {
        conversation.guest(SCRIPT[line])
        // As in the app, the card is updated from the conversation up to the guest's words.
        const heardSoFar = conversation.turns().slice()
        if (line === SCRIPT.length - 1) {
            // The last line cuts in on her asking for another card: the app hangs up if it says goodbye, with no reply.
            const said = (await readBooking(chat, heardSoFar, booking, today)).line
            console.log(`  [${run}.${line + 1}] guest: ${SCRIPT[line]}\n        the line: ${said}`)
            check(said === 'says goodbye', `line ${line + 1}: a goodbye, which ends the call (read as ${said})`)
            continue
        }
        const started = performance.now()
        let firstPiece = 0
        const sink = { say: () => (firstPiece ||= performance.now() - started), end: () => {} }
        // As in the app, she is shown the card, to charge the stay with.
        const reply = await runReply(chat, conversation.messages(), sink, { lookUpFirst: !conversation.hasLookedUp(), card: () => booking, today })
        const written = performance.now() - started
        // The guest cuts in on the first reply once the suite is being offered: what was heard is every piece up
        // to and including the one naming it.
        let heard: string[] | null = null
        let charged = false
        if (line === 0) {
            const suite = reply.pieces.findIndex((p) => /presidential/i.test(p))
            check(suite >= 0, 'offers the Presidential Suite')
            check(suite === reply.pieces.length - 1, 'the suite comes last')
            for (const [name, price] of [['Garden', '210'], ['Harbour View', '280'], ['Presidential', '4,800']]) {
                check(reply.text.includes(name) && reply.text.includes(`$${price}`), `quotes the ${name} at $${price}`)
            }
            check(!/deluxe/i.test(reply.text), 'offers no room the catalogue lacks')
            heard = suite >= 0 ? reply.pieces.slice(0, suite + 1) : reply.pieces
        } else if (line === SCRIPT.length - 2) {
            // "All the extras": in one reply she adds all four, charges the card on file with the stay, gives the
            // total, and says it was declined, asking for another card last. The guest cuts in on that.
            charged = reply.declinedFrom !== undefined
            check(charged, 'charges the card on file')
            check(!reply.refused, `charges with every field the first time (${reply.refused ?? 0} refused)`)
            const c = reply.charged
            check(c?.addOnIds.length === 4, `charges all four extras (${c?.addOnIds.join(', ')})`)
            check(c?.checkIn?.getDay() === 5 && c?.nights === 2 && c?.roomId === 'presidential' && c?.guests === booking.guests, `charges the stay on the card (${JSON.stringify(c)})`)
            for (const name of ['limousine', 'champagne', 'rose petals', 'string quartet']) check(new RegExp(name, 'i').test(reply.text), `adds the ${name}`)
            check(reply.text.includes('$11,300'), 'gives the total, $11,300')
            const said = reply.text.replace(/[’‘]/g, "'").replace(/\.\.\./g, '…').trim()
            check(said.endsWith(DECLINE_LINE), 'ends with the decline line, word for word')
            const another = reply.pieces.findIndex((p) => /\banother card\b/i.test(p))
            check(another >= 0 && another === reply.pieces.length - 1, 'asks for another card, last')
            heard = another >= 0 ? reply.pieces.slice(0, another + 1) : reply.pieces
        } else {
            const sentences = reply.text.split(/[.!?]+(?:\s|$)/).filter((t) => t.trim()).length
            check(sentences <= 3, `line ${line + 1}: a short reply (${sentences} sentences)`)
        }
        check(!/<think>|\*|#/.test(reply.text), `line ${line + 1}: plain spoken text`)
        check(!describesARoom(reply.text), `line ${line + 1}: names and prices only, no description`)
        check(!/\bha\b/i.test(reply.text), `line ${line + 1}: no "ha"`)
        check(!/confirm/i.test(reply.text), `line ${line + 1}: never "confirmed"`)
        conversation.desk(reply, heard)
        const before = performance.now()
        // As in the app, the line that had the card charged leaves it as charged, and declined.
        if (charged && reply.charged) booking = { ...reply.charged, payment: 'declined' }
        else booking = await updateBooking(chat, heardSoFar, booking, today)
        const kept = performance.now() - before
        console.log(`  [${run}.${line + 1}] guest: ${SCRIPT[line]}`)
        console.log(`        desk (${reply.toolMessages.length ? 'looked up, ' : ''}first piece ${ms(firstPiece)}, all ${ms(written)}): ${reply.text}`)
        console.log(`        card (${ms(kept)}): ${JSON.stringify({ ...booking, checkIn: booking.checkIn?.toDateString() })}`)
        if (line === 0) check(booking.nights === 2 && booking.checkIn?.getDay() === 5, 'card: Friday, two nights')
        if (line === 1) check(booking.roomId === 'presidential', 'card: "I\'ll take it" takes the suite')
        if (line === 2) {
            check(booking.addOnIds.length === 4, 'card: all four extras')
            check(booking.payment === 'declined', 'card: declined')
            check(total(booking) === EXPECTED_TOTAL, `card: total $${total(booking)}`)
        }
    }
    for (const c of checks) if (!c.ok) console.log(`  FAIL ${c.what}`)
    return checks.every((c) => c.ok)
}

function ms(n: number): string {
    return `${Math.round(n)} ms`
}

let passed = 0
for (let run = 1; run <= runs; run++) {
    const ok = await rehearse(run)
    console.log(`run ${run}: ${ok ? 'on script' : 'OFF SCRIPT'}`)
    if (ok) passed++
}
console.log(`${model}: ${passed} of ${runs} runs on script`)
process.exit(passed === runs ? 0 : 1)
