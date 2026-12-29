# Working sounds

A voice agent goes quiet while it calls a tool: it looks something up, charges a card or searches. On a call, a few
seconds of silence sounds as if the line dropped. Phone systems fill those gaps with a soft sound, and Mauna can play
one on the speak socket for you: keystrokes, a room's quiet tone, a low hum, or a sound of your own.

Working sounds are Mauna's own addition to the `/v1/speak` protocol. Deepgram's clients never send these messages, so
nothing changes for a client that doesn't use them.

## When to use one

- **Around a tool call:** start the sound as the tool starts, and send the reply when it ends. The sound stops by itself
  when the reply's speech begins.
- **For a slow model turn:** if your agent's language model takes more than a second or so to start answering, start
  the sound when the caller stops talking.
- **After a holding line:** "Let me check that for you" followed by `StartWorking` plays the line first, then the sound.

## On the speak socket

| Message | Does |
|---|---|
| `{"type":"StartWorking","sound":"typing"}` | Plays the sound, looped. `sound` is optional: leave it out for the server's default. `"none"` stops the sound, as `StopWorking` does. |
| `{"type":"StopWorking"}` | Fades the sound out. |
| `{"type":"AddWorkingSound","name":"cafe","audio":"<base64>"}` | Adds your own sound to this socket, under a name you choose. |

Mauna answers with `WorkingStarted` and `WorkingStopped` around the sound's own frames ([below](#where-it-starts-and-stops)).

A message Mauna can't act on is answered with a `Warning`, as a bad `Speak` is: an unknown sound, a sound that isn't
audio, or a server with working sounds off. Nothing else is sent in answer.

### When it plays and stops

- **It waits for speech already flushed.** Speech you flushed before `StartWorking` is spoken first, and the sound
  begins once that speech has played: Mauna sends its first frame 100 ms before that speech ends, taking the speech to
  play in real time from when it was sent, so the sound follows on with no gap and doesn't queue up behind it. If the
  sound is already playing, it fades out under that speech and plays on once that speech has played, in the same way.
- **The next reply ends it.** It plays until speech from a flush sent after `StartWorking` begins. Then it fades out
  over 120 ms under the start of that speech, so there is no gap between them. The speech can be heard up to about
  100 ms later than with no sound playing: that much sound has already been sent ahead when the reply begins, and your
  client plays it first.
- **`StopWorking`, `Clear` and `Close` end it too.** `StopWorking` and `Close` fade it out; `Clear` stops it at once,
  as it stops speech.
- **It stops 15 seconds after `StartWorking`,** fading out, so a lost `StopWorking` never loops forever. Time spent
  waiting for speech flushed before it to play counts. Send `StartWorking` again to keep it going: that renews the 15
  seconds.
- **Another sound can take over.** `StartWorking` with another name fades the playing sound out under the
  start of the new one, so the switch sends no more sound ahead than playing on would.

### Where it starts and stops

The sound comes as binary audio messages, as speech does, so Mauna tells you which frames are the sound with two text
messages. They arrive in order with the audio, as `Flushed` does:

| Message | Means |
|---|---|
| `{"type":"WorkingStarted","sound":"typing"}` | The frames from here are this working sound alone. |
| `{"type":"WorkingStopped"}` | The frames from here aren't the working sound alone: the reply's speech follows, with the sound's fade mixed under its start, or nothing more of the sound. |

`WorkingStarted` comes just before the sound's first frame. It comes again when the sound plays on after speech flushed
before it, and when another sound takes over, naming that sound. `WorkingStopped` comes just before the reply's first
frame; where that speech is shorter than the 120 ms fade, the rest of the fade follows it, before its `Flushed`, as part
of the reply's audio. After `StopWorking`, `Close`, `EndAfterSpeech` or the 15-second stop, it comes after the sound's
fade. On `Clear` it comes at once, before `Cleared`. If the socket closes or fails while the sound plays, no
`WorkingStopped` follows.

A sound that never got to play sends neither message: one stopped or cleared while it waited for speech before it,
overtaken by the next reply, or out of its 15 seconds. Nor is either sent on a socket that never sends `StartWorking`,
which is why Deepgram's clients see no change. A client that ties audio to the `Speak` it asked for treats the frames
between the two messages as the sound's, so a reply's audio starts after
`WorkingStopped`. A client that just plays what comes can ignore both.

### How it's sent

The sound is linear16 audio at the socket's `sample_rate`, in binary messages, as speech is. It is sent in real time:
a frame every 20 ms, 100 ms ahead of where it plays. It fades in over 20 ms where it starts, plays on after speech, or
takes over from another sound, so it never starts with a click. Your client plays it as it plays speech, and speech never waits
behind more than the sound sent ahead: 100 ms of it, or up to 120 ms just after a client that fell behind reading
catches up.

If your client stops reading, Mauna sends no more sound until it catches up, and then only what is due from then on.

### Your own sounds

`AddWorkingSound` takes an audio file in base64:

- **Formats:** WAV. Where the Fornax4j server Mauna runs in decodes compressed audio, also MP3, FLAC, and Opus or Vorbis
  in Ogg or WebM, as `POST /v1/listen` takes them.
- **Size:** at most 1 MB, from 0.5 to 30 seconds long, and not silent. An `AddWorkingSound` message over 1.5 MB, its
  base64 and the rest, closes the socket (1009, message too big) rather than getting a `Warning`.
- **How many:** up to 8 sounds on a socket, 60 seconds in all. Adding a sound under a name you've used replaces it.
- **Names:** 1 to 32 lower-case letters, digits, `-` or `_`. A name can't be one of the server's sounds, or `none`,
  which stops the sound.

Mauna makes the sound into a loop by blending its last quarter-second (a quarter of it, for one under a second) into
its start, and plays it at the server's level, the same as the built-in sounds. A sound added to one socket is only
for that socket, and goes when the socket closes.

```js
const file = await fs.promises.readFile("cafe.wav");
ws.send(JSON.stringify({ type: "AddWorkingSound", name: "cafe", audio: file.toString("base64") }));
ws.send(JSON.stringify({ type: "StartWorking", sound: "cafe" }));
```

## The built-in sounds

| Sound | Is |
|---|---|
| `typing` | Keystrokes on a quiet keyboard, in short runs with pauses. |
| `ambience` | A quiet room's tone. |
| `hum` | A soft, low two-note hum. |

They're generated by Mauna's code, not recorded, so there's nothing to license.

## On the server

| Variable | Default | Means |
|---|---|---|
| `MAUNA_WORKING_SOUND` | `typing` | The sound `StartWorking` plays when it names none, or `off` to refuse working sounds. |
| `MAUNA_WORKING_LEVEL` | `-30` | The level every working sound plays at, in dB (RMS, below full scale), from -50 to -12. Speech is usually 10 to 20 dB louder. |
| `MAUNA_WORKING_SOUNDS` | none | A folder of WAV files, each a sound named by its file name without `.wav`, in lower case (`Hold-Tune.wav` is `hold-tune`), and not a built-in sound's name or `none`. Each file is checked as Mauna starts: 0.5 to 30 seconds, not silent, and at most 16 MB; a file that fails stops Mauna starting, naming the file. |

In a Fornax4j server, set them as `plugin.mauna.MAUNA_WORKING_SOUND` and so on (see
[Mauna as a Fornax4j plugin](fornax4j-plugin.md)).

## Over HTTP

For a client that stitches its audio together itself, `GET /v1/speak/working` returns a clip of a working sound.

- **`seconds`:** the clip's length, 0.1 to 30. Required.
- **`sound`:** a built-in or server sound; the server's default if left out.
- **`encoding`, `sample_rate` and `container`:** as for `POST /v1/speak`. The default is a WAV file at 24 kHz.

The clip fades in over its first 20 ms and out over its last 120 ms (over its second half, for one under a
quarter-second), so it can go between pieces of speech as it is. It needs a key that may speak, and isn't counted as
usage: no model runs.

```sh
curl -H "Authorization: Token $MAUNA_API_KEY" -o typing.wav \
  "http://localhost:54155/v1/speak/working?sound=typing&seconds=3"
```

## Not on `/v1/realtime`

Mauna's `/v1/realtime` socket transcribes only, and sends no audio, so there is nothing to play a working sound on. It
will come to Realtime with spoken replies.
