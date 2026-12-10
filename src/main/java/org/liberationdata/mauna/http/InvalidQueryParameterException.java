package org.liberationdata.mauna.http;

/**
 * A query parameter that isn't of its type at all, such as a speed that isn't a number: answered with a 400 under
 * Deepgram's own code for it, {@code INVALID_QUERY_PARAMETER}, rather than the {@code Bad Request} of a value that is
 * of its type but out of range, as Deepgram tells the two apart.
 */
public final class InvalidQueryParameterException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public InvalidQueryParameterException(String message) { super(message); }
}
