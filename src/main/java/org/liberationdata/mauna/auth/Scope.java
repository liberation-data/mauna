package org.liberationdata.mauna.auth;

/** What a caller may do. */
public enum Scope {
    /** Transcribe: the listen socket and pre-recorded transcription. */
    LISTEN,
    /** Speak: the speak socket. */
    SPEAK,
    /** Mint short-lived tokens ({@code /v1/auth/grant}). */
    GRANT,
    /** See the server's own state, its stats, and manage its per-user keys. */
    ADMIN
}
