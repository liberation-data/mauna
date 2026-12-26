# Mauna in a Fornax4j server

Mauna runs inside a [Fornax4j](https://fornax4j.org) server as one of its
[plugins](https://fornax4j.org/docs/guides/server-plugins/). It then listens and speaks with the models the server has
loaded, so no model is loaded twice, and its work counts against the server's one memory budget, as a request's does.
It starts and stops with the server.

The `mauna` command runs Mauna this way too, in one process: a Fornax4j server of its own with Mauna as its plugin,
given to the server as code rather than from this jar, and set up from Mauna's environment variables (see the
[README](../README.md#build-and-run)). This page is about adding Mauna to a Fornax4j server you run.

Mauna keeps a listener of its own, beside the server's: its WebSockets need one the server's listener can't be. The
server says where it binds, and holds it to the server's own request checks.

## The plugin jar

Each release is on Maven Central as the `fornax-plugin` classifier of `org.fornax4j:mauna`:

```
https://repo1.maven.org/maven2/org/fornax4j/mauna/0.4.1/mauna-0.4.1-fornax-plugin.jar
```

Its entry point is `org.fornax4j.mauna.MaunaPlugin`, named in its
`META-INF/services/org.fornax4j.api.plugin.ServerPlugin`. It runs in a Fornax4j 0.4.8 server or later, which decodes
compressed uploads for it and says when it refuses a model call, and refuses to start in an older one; for a 0.4.4 to
0.4.7 server, use Mauna 0.3.0, for a 0.4.0 to 0.4.3 server, Mauna 0.2.0, and for a 0.3 server, Mauna 0.1.0
([CHANGELOG.md](../CHANGELOG.md)). To build one from source:

```
./gradlew pluginJar     # build/libs/mauna-<version>-fornax-plugin.jar; ./gradlew build makes it too
```

The build is reproducible: the same commit, built with JDK 25 (the build's toolchain), gives the same jar, byte for
byte, so its SHA-256 can be checked against the one on Central. Releases build with the Temurin build that
[`.github/jdk-pins.txt`](../.github/jdk-pins.txt) names.

It is one jar holding Mauna and the libraries it runs with (Jetty, Jackson, SLF4J and its binding to
`java.util.logging`), as the server gives a plugin's class loader nothing but the JDK and Fornax4j's API. It doesn't
carry Fornax4j's API itself: the server brings that. Redistributing it, keep its `META-INF/NOTICE` (which lists those
libraries and their licences), `META-INF/LICENSE` and the libraries' own licence and notice files under
`META-INF/licenses/`.

## Installing it

List the plugin in the server's plugins file, with the jar's SHA-256, and start the server with that file:

```sh
sha256sum mauna-0.4.1-fornax-plugin.jar      # 3f5a...  mauna-0.4.1-fornax-plugin.jar
fornax server -m whisper-base.en -m kokoro --plugins /etc/fornax/plugins.properties
```

```properties
plugin.mauna.jar = mauna-0.4.1-fornax-plugin.jar
plugin.mauna.sha256 = 3f5a...
# where Mauna listens (default 127.0.0.1:0: loopback, any free port)
plugin.mauna.listen = 127.0.0.1:54155
# Mauna's own settings, under its environment variables' names
plugin.mauna.MAUNA_LISTEN_MODEL = whisper-base.en
plugin.mauna.MAUNA_SPEAK_MODEL = kokoro
plugin.mauna.MAUNA_SPEAK_VOICE = af_heart
```

The server's `GET /health` lists Mauna once it runs, with where it listens:
`"plugins": [{"name": "mauna", "version": "0.4.1", "url": "http://127.0.0.1:54155/"}]`. Point a Deepgram client at
that URL. Mauna's own log lines go to the server's log, as `plugin mauna: ...`.

## Settings

A setting is `plugin.mauna.NAME = value`, where `NAME` is the environment variable that sets it when Mauna runs on its
own (see the [README](../README.md#build-and-run)), read the same way, with the same defaults:

| Setting | Means |
|---|---|
| `MAUNA_API_KEY` | A master key of Mauna's own, besides the server's keys (below). |
| `MAUNA_LISTEN_MODEL` | The server's model that transcribes for clients that name one of Deepgram's (`nova-3`). |
| `MAUNA_SPEAK_MODEL` | The server's model that speaks for clients that name no voice. |
| `MAUNA_SPEAK_VOICE` | The voice it speaks in. |
| `MAUNA_SPEAK_SPEED` | How fast speech is when a client asks no `speed` (0.7 to 1.5). The server's voices speak it: Kokoro paces itself, and any other voice is stretched to it, keeping its pitch. |
| `MAUNA_SPEAK_PRONOUNCE` | How to say words a voice would say wrong (`Mauna=Mau-na`, the default), or `none`. |
| `MAUNA_WORKING_SOUND`, `MAUNA_WORKING_LEVEL`, `MAUNA_WORKING_SOUNDS` | The working sounds a speak socket plays while a voice agent is busy: the default sound (or `off`), their level, and a folder of the server's own ([Working sounds](working-sounds.md)). |
| `MAUNA_DATA_DIR` | Where Mauna keeps per-user keys and usage. By default the same folder as on its own, found from the server's environment, so the keys made with `mauna keys` work in both. |
| `MAUNA_MAX_SOCKETS_PER_KEY`, `MAUNA_MAX_SOCKETS_MASTER` | The socket limits. |

Some of Mauna's variables aren't settings here, as the server decides them, and a plugins file that sets one is
refused, as is a name Mauna doesn't know, rather than ignored:

- **`MAUNA_HOST` and `MAUNA_PORT`:** where Mauna listens is `plugin.mauna.listen`, as for any plugin.
- **`MAUNA_ALLOWED_ORIGINS`:** the web origins the server allows (`--cors`) are the ones Mauna allows.
- **`MAUNA_PRELOAD`:** the models the server loads at start are the ones it is started with (`-m`).

The process's own `MAUNA_*` environment variables are not read: the plugins file is the one place Mauna's settings
are.

## Keys

- **A server with API keys** (`--api-key`, `--keys`): each of its keys opens Mauna as its master key does on its own,
  so one key opens both. A key added to or revoked from the server's keys file is seen within a second, as the
  server's own routes see it, and a revoked one's open sockets are shut then too (close code 1008), as a revoked
  per-user key's are. So are the short-lived tokens it minted (`/v1/auth/grant`): a revoked key's tokens stop
  working, and the sockets they opened are shut, in the same second. (Mauna holds each such token's tie to its key
  until the token expires, at most 100,000 at once; past that, `/v1/auth/grant` answers 429 until some expire.) Clients
  send it as they send a Deepgram key (`Authorization: Token <key>`, or a socket's subprotocol). As each is the master
  key, the server's keys and their tokens share one set of conversations, with `MAUNA_API_KEY`'s: one key's sockets can
  join another's by its `conversation` id, and end it
  ([Ending a call](ending-a-call.md#join-your-sockets-and-mauna-cancels-it)).
- **`MAUNA_API_KEY`**, if set, opens Mauna too, for as long as it runs: revoking the same key from the server's keys
  file shuts nothing it opened.
- **Per-user keys** in Mauna's data folder, and the short-lived tokens it mints (`/v1/auth/grant`), work as on its own.
  A server's key may make and revoke them, as the master key may; a key it made stays until revoked itself
  (`mauna keys revoke`), even once the server's key that made it is revoked.
- **A server without keys and no `MAUNA_API_KEY`:** Mauna lets in everyone the server's checks let in, as the server
  does. It is then on loopback, since the server refuses a plugin bound past loopback unless it has keys.

## Who may call it

- **Loopback by default.** Mauna binds to `127.0.0.1` on a free port unless `plugin.mauna.listen` says otherwise. The
  server refuses to start with Mauna set to any other address unless the server has an API key, which Mauna then
  requires.
- **The server's guard.** Each request to Mauna is held to the server's own checks, by the server's code: on
  loopback, its `Host` must be a loopback name or address with Mauna's port, which refuses DNS rebinding; a request
  from a web page (an `Origin`) only from an origin the server allows (`--cors`), which gets the server's CORS headers;
  and a CORS preflight is answered. The guard's key check is the one part Mauna leaves out and does itself, as its
  callers send their credential Deepgram's way.

## Not yet

- **A server with a usage recorder or an access policy** (`record`, `decision`). Such a server decides on and records
  each model call for the request behind it, and Fornax4j 0.4.8 has no way yet for a plugin's own listener to make
  its calls for the request that asked, so the server refuses them: Mauna answers each such request 503, "the server
  couldn't decide on this request just now". A server with an allowed-models file alone serves Mauna, but for the
  models the file leaves out, which the server doesn't list to Mauna: to Mauna they aren't there.
- **GGUF chat models beside Mauna, in a Fornax4j 0.4.7 or 0.4.8 server.** Mauna lists its models as it starts, and
  in those servers that listing, run from the plugin, leaves the server unable to load a llama (GGUF) model for the
  rest of its run. Until Fornax4j 0.4.9, which fixes it, start the server with `FORNAX_LIBRARY_PATH` (or
  `-Dfornax.library.path`, in `FORNAX_OPTS`) set to the full path of the folder its natives are extracted to: the one
  holding `libfornax_llama` for its backend, under `~/.cache/fornax` (on macOS, `~/Library/Caches/fornax`). Unset it
  when you upgrade: Fornax4j doesn't check that the libraries in a folder you name match it
  ([fornax4j#1259](https://github.com/liberation-data/fornax4j/issues/1259),
  [#79](https://github.com/liberation-data/mauna/issues/79)).
- **The server's own port.** Mauna serves on a listener of its own until Fornax4j lets a plugin add routes to the
  server's.
