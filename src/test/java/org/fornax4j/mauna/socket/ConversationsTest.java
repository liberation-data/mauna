package org.fornax4j.mauna.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.fornax4j.mauna.auth.Principal;
import org.fornax4j.mauna.auth.Scope;
import org.junit.jupiter.api.Test;

/** Sockets joined in a conversation (mauna#56). */
class ConversationsTest {

    private final Conversations conversations = new Conversations();
    private static final Principal KEY = new Principal("k1", Set.of(Scope.LISTEN, Scope.SPEAK), "k1");
    /** A token the same key minted: the same owner. */
    private static final Principal TOKEN = new Principal("alice", Set.of(Scope.LISTEN), "k1");

    @Test
    void anIdIsAWordAnAppMakesUp() {
        assertNull(Conversations.id(Map.of()));
        assertNull(Conversations.id(Map.of("conversation", List.of(""))), "empty, as any parameter, is not asked");
        assertEquals("call-42:a_b.c", Conversations.id(Map.of("conversation", List.of("call-42:a_b.c"))));
        for (String bad : List.of("a b", "x".repeat(129), "caf\u00e9", "a/b"))
            assertThrows(IllegalArgumentException.class, () -> Conversations.id(Map.of("conversation", List.of(bad))),
                    bad);
    }

    @Test
    void theCallerHeardReachesEverySpeakSocketOfTheConversationAndNoOther() {
        AtomicInteger first = new AtomicInteger();
        AtomicInteger second = new AtomicInteger();
        AtomicInteger elsewhere = new AtomicInteger();
        conversations.speaker(KEY, "c1", first::incrementAndGet);
        conversations.speaker(TOKEN, "c1", second::incrementAndGet);   // its key's token: the same conversation
        conversations.speaker(KEY, "c2", elsewhere::incrementAndGet);
        conversations.speaker(Principal.MASTER, "c1", elsewhere::incrementAndGet);   // another owner
        Conversations.Seat listen = conversations.listener(KEY, "c1", r -> {});
        listen.heardCaller();
        assertEquals(1, first.get());
        assertEquals(1, second.get());
        assertEquals(0, elsewhere.get());
    }

    @Test
    void theEndReachesEveryListenSocketAndAListenSocketEndsNothing() {
        List<String> ended = new ArrayList<>();
        AtomicInteger spoke = new AtomicInteger();
        Conversations.Seat speak = conversations.speaker(KEY, "c1", spoke::incrementAndGet);
        Conversations.Seat listen = conversations.listener(KEY, "c1", ended::add);
        conversations.listener(KEY, "c1", r -> ended.add("again: " + r));   // a reconnect, before the old one went
        listen.ended("bye");   // a listen socket can't end the conversation
        speak.heardCaller();   // nor a speak socket hear the caller
        assertEquals(List.of(), ended);
        assertEquals(0, spoke.get());
        speak.ended("bye");
        assertEquals(List.of("bye", "again: bye"), ended);
    }

    @Test
    void aSeatThatLeftIsToldNothingAndAnEmptyConversationIsForgotten() {
        AtomicInteger spoke = new AtomicInteger();
        Conversations.Seat speak = conversations.speaker(KEY, "c1", spoke::incrementAndGet);
        Conversations.Seat listen = conversations.listener(KEY, "c1", r -> {});
        speak.leave();
        listen.heardCaller();
        assertEquals(0, spoke.get());
        assertEquals(1, conversations.size());
        listen.leave();
        listen.leave();   // once is enough
        assertEquals(0, conversations.size());
        listen.heardCaller();   // a seat that left tells no one, even a newcomer to its conversation
        conversations.speaker(KEY, "c1", spoke::incrementAndGet);
        listen.heardCaller();
        assertEquals(0, spoke.get());
    }
}
