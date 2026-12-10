package org.liberationdata.mauna.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class NumbersTest {

    @Test
    void readsAWholeNumberHoweverItIsWritten() {
        for (String text : List.of("16000", "+16000", "16000.0", "1.6E4", "016000", "١٦٠٠٠"))
            assertEquals(16000, Numbers.whole(text), text);
        assertEquals(0, Numbers.whole("-0.0"));
        assertEquals(-1, Numbers.whole("-1.0"));
        assertEquals(Integer.MAX_VALUE, Numbers.whole("2147483647.0"));
    }

    @Test
    void everythingElseIsANumberFormatException() {
        // Not an ArithmeticException, which the callers don't catch; and an exponent far out of range is refused at
        // once, never expanded.
        for (String text : List.of("16000.5", "2147483648", "1e99", "1e-99", "1e999999999", "1e-999999999",
                "1e9999999999", "1e-9999999999", " 16000", "16_000", "0x10", "NaN", "Infinity", "", "."))
            assertThrows(NumberFormatException.class, () -> Numbers.whole(text), text);
    }
}
