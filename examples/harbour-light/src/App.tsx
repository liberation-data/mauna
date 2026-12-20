import { Fragment, useEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react'
import { createDesk } from '@liberation-data/desk'
import { Button, Desktop, DeskProvider, Led, Pane, Thread } from '@liberation-data/desk/react'
import type { Message } from '@liberation-data/desk/react'
import '@liberation-data/desk/desk.css'
import './app.css'
import { checkOut, lines, total } from './booking.ts'
import type { Booking } from './booking.ts'
import { dollars, room } from './catalogue.ts'
import { fornaxChat } from './chat.ts'
import { config, modelNames } from './config.ts'
import { cueSink } from './cues.ts'
import { MaunaEar } from './ear.ts'
import { Session } from './session.ts'
import type { Phase, SessionState } from './session.ts'
import { KeyboardSound } from './keyboard.ts'
import { MaunaVoice, webAudioPlayback } from './voice.ts'

const WINDOW = 'front-desk'
const desk = createDesk()
desk.open(WINDOW)

function makeSession(): Session {
    let output: AudioContext | null = null
    return new Session({
        ear: new MaunaEar({ url: config.maunaUrl, apiKey: config.maunaKey, model: config.listenModel, endpointing: config.endpointing }),
        voice: new MaunaVoice({
            url: config.maunaUrl,
            apiKey: config.maunaKey,
            model: config.voice,
            speed: config.speed,
            playback: () => webAudioPlayback((output ??= new AudioContext())),
        }),
        chat: fornaxChat(config.fornaxUrl, config.chatModel),
        cue: cueSink(config.cues),
        keyboard: new KeyboardSound({ url: config.typingSound }),
    })
}

export function App() {
    const session = useMemo(makeSession, [])
    const state = useSyncExternalStore(
        (listener) => session.subscribe(listener),
        () => session.current,
    )
    return (
        <DeskProvider desk={desk}>
            <Desktop
                layout="fullscreen"
                title={() => 'The Harbour Light'}
                info={() => (
                    <p>
                        A voice booking demo. Mauna hears you and speaks the reply; a chat model on Fornax4j answers and
                        keeps the card. Every model runs on your machine.
                    </p>
                )}
                actions={() =>
                    state.turns.length > 0 ? (
                        <Button size="small" onClick={() => session.reset()}>
                            Start over
                        </Button>
                    ) : null
                }
                renderWindow={() => <FrontDesk session={session} state={state} />}
                empty={
                    <div className="hl-empty">
                        <Button intent="default" onClick={() => desk.open(WINDOW)}>
                            Call the front desk
                        </Button>
                    </div>
                }
            />
        </DeskProvider>
    )
}

function FrontDesk({ session, state }: { readonly session: Session; readonly state: SessionState }) {
    const body = useStayAtEnd()
    return (
        // The card stays in view at the top while the conversation scrolls under it.
        <Pane label="Conversation" bodyRef={body} header={<BookingCard booking={state.booking} />} footer={<TalkBar session={session} state={state} />}>
            <Conversation state={state} />
        </Pane>
    )
}

/**
 * Keeps the conversation at its end while the guest hasn't scrolled back. Desk's thread follows a new message, but not
 * one that grows as it is written or said, nor a box that shrinks as the card above it grows: this follows both.
 */
function useStayAtEnd() {
    const ref = useRef<HTMLDivElement>(null)
    useEffect(() => {
        const scroller = ref.current?.querySelector<HTMLElement>('.desk-thread-scroll')
        const column = scroller?.querySelector<HTMLElement>('.desk-thread-column')
        if (!scroller || !column) return
        let atEnd = true
        const onScroll = () => {
            atEnd = scroller.scrollHeight - scroller.scrollTop - scroller.clientHeight < 32
        }
        const resized = new ResizeObserver(() => {
            if (atEnd) scroller.scrollTop = scroller.scrollHeight
        })
        scroller.addEventListener('scroll', onScroll)
        resized.observe(scroller)
        resized.observe(column)
        return () => {
            scroller.removeEventListener('scroll', onScroll)
            resized.disconnect()
        }
    }, [])
    return ref
}

const money = (n: number) => `$${dollars(n)}`
const day = (d: Date) => d.toLocaleDateString('en-US', { weekday: 'short', day: 'numeric', month: 'short' })

function BookingCard({ booking }: { readonly booking: Booking }) {
    const r = room(booking.roomId)
    const out = checkOut(booking)
    const priced = lines(booking)
    const sum = total(booking)
    const dates = booking.checkIn ? (out ? `${day(booking.checkIn)} – ${day(out)}` : `From ${day(booking.checkIn)}`) : null
    const nights = booking.nights === null ? null : `${booking.nights} night${booking.nights === 1 ? '' : 's'}`
    return (
        <section className="hl-stay" aria-label="Your stay">
            <div className="hl-stay-head">
                <h2 className="hl-stay-title">Your stay</h2>
                {booking.payment === 'declined' ? (
                    <span className="hl-status hl-status-declined">
                        <Led color="red" />
                        Declined
                    </span>
                ) : (
                    <span className="hl-status">Not booked yet</span>
                )}
            </div>
            <div className={`hl-card${booking.payment === 'declined' ? ' hl-card-declined' : ''}`}>
                <dl className="hl-facts">
                    <div>
                        <dt>Dates</dt>
                        <dd>{dates ? [dates, nights].filter(Boolean).join(' · ') : <Pending />}</dd>
                    </div>
                    <div>
                        <dt>Guests</dt>
                        <dd>{booking.guests}</dd>
                    </div>
                    <div>
                        <dt>Room</dt>
                        <dd>{r ? `${r.name}, ${money(r.nightly)} a night` : <Pending />}</dd>
                    </div>
                </dl>
                {priced.length > 0 && (
                    <ul className="hl-lines" aria-label="Charges">
                        {priced.map((line) => (
                            <li key={line.label}>
                                <span className="hl-line-label">
                                    {line.label}
                                    <span className="hl-line-detail">{line.detail}</span>
                                </span>
                                <span className="hl-amount">{money(line.amount)}</span>
                            </li>
                        ))}
                    </ul>
                )}
                <div className="hl-total" aria-live="polite">
                    <span>Total</span>
                    <span className="hl-amount">{money(sum)}</span>
                </div>
            </div>
        </section>
    )
}

function Pending() {
    return <span className="hl-pending">Not chosen yet</span>
}

function Conversation({ state }: { readonly state: SessionState }) {
    const messages: Message[] = state.turns.map((turn, i) => ({
        id: String(i),
        from: turn.who === 'guest' ? 'me' : 'desk',
        authorName: turn.who === 'guest' ? 'You' : 'Marina, front desk',
        // Cut off: an ellipsis, unless she was already trailing off with one.
        body: turn.cutOff && !turn.text.endsWith('…') ? `${turn.text} …` : turn.text,
    }))
    // Each in-progress message has the id it will keep once said, so the thread sees one message grow.
    const next = String(state.turns.length)
    if (state.partial) messages.push({ id: next, from: 'me', authorName: 'You', body: state.partial, state: 'sending' })
    if (state.writing) messages.push({ id: next, from: 'desk', authorName: 'Marina, front desk', body: state.writing })
    return (
        <Thread
            label="Conversation"
            messages={messages}
            typing={state.phase === 'thinking' && !state.writing && !state.checking && !state.processing}
            empty={<p className="hl-hint">Tap Talk and ask for a room.</p>}
        />
    )
}

const TALK: Record<Phase, { readonly label: string; readonly status: string }> = {
    idle: { label: 'Talk', status: 'Tap Talk to speak to the front desk' },
    listening: { label: 'Finish', status: 'Listening. Pause, or tap Finish when you’re done' },
    thinking: { label: 'Cut in', status: 'Marina is answering' },
    speaking: { label: 'Cut in', status: 'Marina is speaking. Tap Cut in to talk over her' },
    ended: { label: 'Talk', status: 'Call ended' },
}

function TalkBar({ session, state }: { readonly session: Session; readonly state: SessionState }) {
    const talk = TALK[state.phase]
    const [models] = useState(modelNames)
    useEffect(() => {
        // Space talks too, when nothing else has focus: handy at a desk, and the dry run's way to tap.
        const onKey = (event: KeyboardEvent) => {
            if (event.key !== ' ' || event.repeat) return
            const target = event.target as HTMLElement | null
            if (target && target !== document.body && target.closest('button, input, textarea, select, [contenteditable]')) return
            event.preventDefault()
            session.tap()
        }
        window.addEventListener('keydown', onKey)
        return () => window.removeEventListener('keydown', onKey)
    }, [session])
    return (
        <div className="hl-talkbar">
            {state.error && (
                <p className="hl-error" role="alert">
                    {state.error}
                </p>
            )}
            <div className="hl-talk-row">
                <p id="hl-talk-status" className="hl-talk-status" aria-live="polite">
                    {state.processing ? `${state.processing === 'charge' ? 'Putting it through.' : 'Adding it up.'} (The typing is a sound effect.)` : talk.status}
                </p>
                <Button
                    intent="default"
                    className="hl-talk"
                    data-phase={state.phase}
                    disabled={state.phase === 'ended'}
                    aria-describedby="hl-talk-status"
                    onClick={() => session.tap()}
                >
                    <MicIcon />
                    {talk.label}
                </Button>
            </div>
            <p className="hl-models">
                {/* Each name kept whole; the line breaks between them. */}
                {models.map((name, i) => (
                    <Fragment key={name}>
                        {i > 0 && ' · '}
                        <span className="hl-model">{name}</span>
                    </Fragment>
                ))}
                , all on your machine
            </p>
        </div>
    )
}

function MicIcon() {
    return (
        <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round">
            <rect x="9" y="3" width="6" height="11" rx="3" />
            <path d="M5 11a7 7 0 0 0 14 0M12 18v3" />
        </svg>
    )
}
