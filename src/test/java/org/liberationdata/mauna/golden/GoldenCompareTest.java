package org.liberationdata.mauna.golden;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;

/** The comparison the golden tests rest on: it must find what's lacking and what's extra, and excuse only lists. */
class GoldenCompareTest {

    private static JsonNode json(String s) { return Reply.JSON.readTree(s); }

    private static Set<String> shape(String... messages) {
        return Golden.shapes(Arrays.stream(messages).map(GoldenCompareTest::json).toList()).get("T");
    }

    @Test
    void aListDeepgramSentEmptyMayBeEmptyHere() {
        Set<String> fields = shape("{\"type\":\"T\",\"a\":[]}", "{\"type\":\"T\",\"a\":[{\"b\":1}]}");
        assertEquals(Set.of(), Golden.differences(json("{\"type\":\"T\",\"a\":[]}"), fields));
        assertEquals(Set.of(), Golden.differences(json("{\"type\":\"T\",\"a\":[{\"b\":2}]}"), fields));
    }

    @Test
    void aListDeepgramNeverSentEmptyMayNotBe() {
        Set<String> fields = shape("{\"type\":\"T\",\"a\":[{\"b\":1}]}");
        assertEquals(Set.of("-a[].b"), Golden.differences(json("{\"type\":\"T\",\"a\":[]}"), fields));
    }

    @Test
    void anEmptyListExcusesOnlyItsOwnFields() {
        Set<String> fields = shape("{\"type\":\"T\",\"a\":[],\"c\":[{\"d\":1}]}",
                "{\"type\":\"T\",\"a\":[{\"b\":1}],\"c\":[{\"d\":1}]}");
        assertEquals(Set.of("-c[].d"), Golden.differences(json("{\"type\":\"T\",\"a\":[],\"c\":[]}"), fields));
        assertEquals(Set.of("-a", "-a[].b"), Golden.differences(json("{\"type\":\"T\",\"c\":[{\"d\":1}]}"), fields));
    }

    @Test
    void fieldsHereAndNotThereAreMarkedPlusAndTheOtherWayMinus() {
        Set<String> fields = shape("{\"type\":\"T\",\"a\":1,\"b\":2}");
        assertEquals(Set.of("-b", "+c"), Golden.differences(json("{\"type\":\"T\",\"a\":1,\"c\":3}"), fields));
    }

    @Test
    void anEmptyListInsideAnElementIsRecordedByItsPath() {
        assertEquals(Set.of("a", "a[].w", "a[].w[]", "type"), shape("{\"type\":\"T\",\"a\":[{\"w\":[]}]}"));
    }
}
