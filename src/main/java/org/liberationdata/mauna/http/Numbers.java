package org.liberationdata.mauna.http;

import java.math.BigDecimal;

/** Numbers from a request's query, read as Deepgram's clients write them. */
public final class Numbers {

    private Numbers() {}

    /**
     * A whole number, however it is written: {@code 16000}, or {@code 16000.0} as Deepgram's Python SDK sends a
     * {@code sample_rate} it types as a float. A fraction ({@code 16000.5}) is not one.
     *
     * @throws NumberFormatException for text that isn't a whole number an {@code int} holds
     */
    public static int whole(String text) {
        try {
            return new BigDecimal(text).intValueExact();
        } catch (ArithmeticException e) {
            throw new NumberFormatException("not a whole number: " + text);
        }
    }

    /**
     * A decimal, as a query writes one: digits with a sign, a point and an exponent if any ({@code 0.7}, {@code +1},
     * {@code .9}, {@code 1e0}). Java's own float parser takes more ({@code 1.5f}, {@code 0x1p0}, {@code NaN}), none of
     * them a number a client means.
     *
     * @throws NumberFormatException for text that isn't one
     */
    public static double decimal(String text) { return new BigDecimal(text).doubleValue(); }
}
