package org.liberationdata.mauna.auth;

import java.util.Map;

/**
 * Who may call by where the request comes from, before any credential: its {@code Host} and {@code Origin}. Inside a
 * Fornax4j server this is the server's own guard; on its own, {@link LocalOriginGuard}.
 */
public interface OriginGuard {

    /**
     * What to do with a request.
     *
     * @param refusal     null to go on, else why not
     * @param cors        headers to add to the answer, so an allowed page can read it, and why a credential was
     *                    refused; none when the guard itself refuses
     * @param preflight   a CORS preflight: answer it with {@code cors} and nothing else
     */
    record Admission(Refusal refusal, Map<String, String> cors, boolean preflight) {
        public Admission {
            cors = Map.copyOf(cors);
        }
    }

    /** A refusal: its status and a generic reason that repeats nothing the request sent. */
    record Refusal(int status, String code, String message) {}

    /**
     * @param method        the request's method
     * @param host          its {@code Host} header, or null
     * @param origin        its {@code Origin} header, or null (not from a web page)
     * @param askedHeaders  a preflight's {@code Access-Control-Request-Headers}, or null
     */
    Admission admitOrigin(String method, String host, String origin, String askedHeaders);
}
