package org.liberationdata.mauna.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class RefusalLogTest {

    private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
    /** Summaries due, run by hand as a minute passing. */
    private final List<Runnable> due = Collections.synchronizedList(new ArrayList<>());
    private final RefusalLog log = new RefusalLog(lines::add, (after, run) -> {
        assertEquals(RefusalLog.WINDOW, after);
        due.add(run);
    });

    /** A minute passes: the summaries due run, scheduling the next ones. */
    private void aMinutePasses() {
        List<Runnable> now = new ArrayList<>(due);
        due.clear();
        now.forEach(Runnable::run);
    }

    @Test
    void theFirstRefusalIsLoggedAtOnceAndABurstOnceAMinute() {
        log.refused("key k1", "key k1 holds its limit");
        for (int i = 0; i < 500; i++) log.refused("key k1", "key k1 holds its limit");
        assertEquals(List.of("key k1 holds its limit"), lines);
        aMinutePasses();
        assertEquals("key k1 refused 500 times in the last minute", lines.get(1));
        log.refused("key k1", "key k1 holds its limit");
        aMinutePasses();
        assertEquals(List.of("key k1 holds its limit", "key k1 refused 500 times in the last minute",
                "key k1 refused 1 time in the last minute"), lines);
    }

    @Test
    void aQuietMinuteLogsNothingAndTheNextRefusalIsLoggedAtOnceAgain() {
        log.refused("key k1", "first");
        aMinutePasses();
        assertEquals(List.of("first"), lines, "nothing to summarise");
        assertTrue(due.isEmpty(), "and nothing more scheduled");
        log.refused("key k1", "first again");
        assertEquals(List.of("first", "first again"), lines);
    }

    @Test
    void keysAreCountedApart() {
        log.refused("key k1", "k1 first");
        log.refused("key k2", "k2 first");
        log.refused("key k1", "k1 first");
        aMinutePasses();
        assertEquals(List.of("k1 first", "k2 first", "key k1 refused 1 time in the last minute"), lines);
    }

    @Test
    void manyThreadsRefusingAtOnceLogOneFirstLineAndAnExactCount() throws Exception {
        int threads = 16;
        int each = 1000;
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> done = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                done.add(pool.submit(() -> {
                    go.await();
                    for (int i = 0; i < each; i++) log.refused("key k1", "first");
                    return null;
                }));
            }
            go.countDown();
            for (Future<?> f : done) f.get();
        } finally {
            pool.shutdown();
        }
        assertEquals(List.of("first"), lines);
        assertEquals(1, due.size(), "one summary due, not one per thread");
        aMinutePasses();
        assertEquals(List.of("first", "key k1 refused " + (threads * each - 1) + " times in the last minute"), lines);
    }

    @Test
    void aLoggerThatThrowsOnTheFirstLineLeavesTheKeysSummariesRunning() {
        RefusalLog throwing = new RefusalLog(line -> {
            if (line.equals("first")) throw new IllegalStateException("log is full");
            lines.add(line);
        }, (after, run) -> due.add(run));
        assertThrows(IllegalStateException.class, () -> throwing.refused("key k1", "first"));
        throwing.refused("key k1", "first");
        aMinutePasses();
        assertEquals(List.of("key k1 refused 1 time in the last minute"), lines, "not silenced for good");
    }

    @Test
    void aLoggerThatThrowsOnASummaryLeavesTheNextOneDue() {
        boolean[] failed = {false};
        RefusalLog throwing = new RefusalLog(line -> {
            if (line.contains("refused") && !failed[0]) {
                failed[0] = true;
                throw new IllegalStateException("log is full");
            }
            lines.add(line);
        }, (after, run) -> due.add(run));
        throwing.refused("key k1", "first");
        throwing.refused("key k1", "first");
        assertThrows(IllegalStateException.class, this::aMinutePasses);
        throwing.refused("key k1", "first");
        aMinutePasses();
        assertEquals(List.of("first", "key k1 refused 1 time in the last minute"), lines, "not silenced for good");
    }
}
