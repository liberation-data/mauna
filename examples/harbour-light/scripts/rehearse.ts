// Rehearses the demo's script with a chat model, as text, to see whether the model keeps to it: the five lines, with
// the guest cutting in as the Presidential Suite is offered, and again as she asks for another card. Prints each
// turn, what was checked, and how long the model took; exits 1 if any run went off script.
//
//   FORNAX_URL=http://127.0.0.1:54154 CHAT_MODEL=qwen3-4b RUNS=5 node scripts/rehearse.ts
//
// With AS_HEARD=1, the guest's lines are as speech recognition wrote them in a recording (AS_HEARD in src/script.ts),
// where that differs from the script.

import { EMPTY_BOOKING, total } from '../src/booking.ts'
import type { Booking } from '../src/booking.ts'
import { fornaxChat } from '../src/chat.ts'
import { Conversation } from '../src/conversation.ts'
import { ASK_LINE, DECLINE_LINE, RECEPTIONIST_PROMPT } from '../src/prompts.ts'
import { readBooking, runReply, updateBooking } from '../src/reply.ts'
import { AS_HEARD, describesARoom, EXPECTED_TOTAL, SCRIPT } from '../src/script.ts'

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
        const guest = process.env.AS_HEARD === '1' ? (AS_HEARD[line] ?? SCRIPT[line]) : SCRIPT[line]
        conversation.guest(guest)
        // As in the app, the card is updated from the conversation up to the guest's words.
        const heardSoFar = conversation.turns().slice()
        if (line === SCRIPT.length - 1) {
            // The last line cuts in on her asking for another card: the app hangs up if it says goodbye, with no reply.
            const said = (await readBooking(chat, heardSoFar, booking, today)).line
            console.log(`  [${run}.${line + 1}] guest: ${guest}\n        the line: ${said}`)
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
        } else if (line === 2) {
            // "All the extras": she prices the stay with all four, gives the total, and asks to put it on the card.
            // She doesn't charge it yet.
            const priced = reply.toolMessages.some((m) => m.role === 'assistant' && (m.tool_calls ?? []).some((c) => c.function.name === 'price_stay'))
            check(priced, 'prices the stay with the tool, not her own arithmetic')
            check(reply.declinedFrom === undefined && !reply.charged, "doesn't charge the card yet")
            for (const name of ['limousine', 'champagne', 'rose petals', 'string quartet']) check(new RegExp(name, 'i').test(reply.text), `adds the ${name}`)
            check(reply.text.includes('$11,300'), 'gives the total, $11,300')
            check(spoken(reply.text).endsWith(ASK_LINE), 'asks to put it on the card on file, word for word, last')
        } else if (line === SCRIPT.length - 2) {
            // "Yes.": she charges the card on file with the whole stay on the card, and says it was declined,
            // asking for another card last, and nothing more. The guest cuts in on that.
            charged = reply.declinedFrom !== undefined
            check(charged, 'charges the card on file')
            check(!reply.refused, `charges with every field the first time (${reply.refused ?? 0} refused)`)
            const c = reply.charged
            check(
                c?.checkIn?.getTime() === booking.checkIn?.getTime() &&
                    c?.nights === booking.nights &&
                    c?.guests === booking.guests &&
                    c?.roomId === booking.roomId &&
                    c?.addOnIds.join() === booking.addOnIds.join(),
                `charges the stay on the card (${JSON.stringify(c)})`,
            )
            check(spoken(reply.text) === DECLINE_LINE, 'says the decline line, word for word, and nothing more')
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
        const cardBefore = booking
        // As in the app, the line that had the card charged leaves it as charged, and declined.
        if (charged && reply.charged) booking = { ...reply.charged, payment: 'declined' }
        else booking = await updateBooking(chat, heardSoFar, booking, today)
        const kept = performance.now() - before
        console.log(`  [${run}.${line + 1}] guest: ${guest}`)
        console.log(`        desk (${reply.toolMessages.length ? 'looked up, ' : ''}first piece ${ms(firstPiece)}, all ${ms(written)}): ${reply.text}`)
        console.log(`        card (${ms(kept)}): ${JSON.stringify({ ...booking, checkIn: booking.checkIn?.toDateString() })}`)
        if (line === 0) check(booking.nights === 2 && booking.checkIn?.getDay() === 5, 'card: Friday, two nights')
        if (line === 1) check(booking.roomId === 'presidential', 'card: "I\'ll take it" takes the suite')
        if (line === 2) check(booking.addOnIds.length === 4 && booking.payment === 'none', 'card: all four extras, from the booking reader, not charged')
        const asHeard = AS_HEARD[line]
        if (asHeard !== undefined && !(charged && reply.charged)) {
            // The same line as speech recognition wrote it: the card is to read the same.
            const turns = heardSoFar.map((t, i) => (i === heardSoFar.length - 1 ? { ...t, text: asHeard } : t))
            const heardCard = await updateBooking(chat, turns, cardBefore, today)
            check(heardCard.addOnIds.join() === booking.addOnIds.join() && heardCard.roomId === booking.roomId, `line ${line + 1}: the card reads the same as heard ("${asHeard}"): ${heardCard.addOnIds.join(', ')}`)
        }
        if (line === 3) {
            check(booking.payment === 'declined', 'card: declined, frozen as charged')
            check(total(booking) === EXPECTED_TOTAL, `card: total $${total(booking)}`)
        }
    }
    for (const c of checks) if (!c.ok) console.log(`  FAIL ${c.what}`)
    return checks.every((c) => c.ok)
}

/** Her words with plain quotes and a real ellipsis, as the lines are written. */
function spoken(text: string): string {
    return text.replace(/[’‘]/g, "'").replace(/\.\.\./g, '…').trim()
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
