package org.liberationdata.mauna.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

// A call() waiting for itself ignores interrupts: only a timeout on another thread ends it.
@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SerialTest {

    @Test
    void eventsPostedFromAnEventRunAfterItInOrder() {
        Serial serial = new Serial(Runnable::run);
        List<String> ran = new ArrayList<>();
        serial.post(() -> {
            ran.add("a");
            serial.post(() -> ran.add("c"));
            ran.add("b");
        });
        serial.post(() -> ran.add("d"));
        assertEquals(List.of("a", "b", "c", "d"), ran);
    }

    @Test
    void anEventThatThrowsDoesNotStopTheDrain() {
        Serial serial = new Serial(Runnable::run);
        List<String> ran = new ArrayList<>();
        serial.post(() -> {
            serial.post(() -> ran.add("after"));
            throw new IllegalStateException("a bug");
        });
        serial.post(() -> ran.add("later"));
        assertEquals(List.of("after", "later"), ran);
    }

    @Test
    void aPostedEventThatThrowsGoesToTheFailureHandlerBeforeTheNextEventButACalledOneToItsCaller() {
        List<String> ran = new ArrayList<>();
        Serial serial = new Serial(Runnable::run, t -> ran.add("failed: " + t.getMessage()));
        serial.post(() -> {
            serial.post(() -> ran.add("next"));
            throw new IllegalStateException("a bug");
        });
        assertEquals(List.of("failed: a bug", "next"), ran);
        assertThrows(IllegalStateException.class, () -> serial.call(() -> {
            throw new IllegalStateException("the client's");
        }));
        assertEquals(2, ran.size());
    }

    @Test
    void aFailureHandlerThatThrowsDoesNotStopTheDrain() {
        List<String> ran = new ArrayList<>();
        Serial serial = new Serial(Runnable::run, t -> {
            throw new IllegalStateException("the handler's bug");
        });
        serial.post(() -> {
            throw new IllegalStateException("a bug");
        });
        serial.post(() -> ran.add("later"));
        assertEquals(List.of("later"), ran);
    }

    @Test
    void callWaitsForItsEventAndThrowsWhatItThrew() throws Exception {
        Serial serial = new Serial(Thread::startVirtualThread);
        CountDownLatch blocking = new CountDownLatch(1);
        AtomicInteger ran = new AtomicInteger();
        serial.post(() -> {
            try {
                blocking.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread caller = Thread.startVirtualThread(() -> serial.call(ran::incrementAndGet));
        Thread.sleep(100);
        assertEquals(0, ran.get());   // behind the blocked event
        blocking.countDown();
        assertTrue(caller.join(Duration.ofSeconds(5)));
        assertEquals(1, ran.get());
        IllegalArgumentException thrown = new IllegalArgumentException("bad");
        assertSame(thrown, assertThrows(IllegalArgumentException.class, () -> serial.call(() -> {
            throw thrown;
        })));
        AssertionError error = new AssertionError("an error");
        assertSame(error, assertThrows(AssertionError.class, () -> serial.call(() -> {
            throw error;
        })));
        serial.call(ran::incrementAndGet);   // still draining after both
        assertEquals(2, ran.get());
    }

    @Test
    void callFromAnEventFailsRatherThanWaitForItself() throws Exception {
        for (Serial serial : List.of(new Serial(Runnable::run), new Serial(Thread::startVirtualThread))) {
            CountDownLatch done = new CountDownLatch(1);
            List<Throwable> thrown = new ArrayList<>();
            serial.post(() -> {
                try {
                    serial.call(() -> {});
                } catch (Throwable t) {
                    thrown.add(t);
                }
                done.countDown();
            });
            assertTrue(done.await(5, TimeUnit.SECONDS), "call() from an event waited for itself");
            assertEquals(IllegalStateException.class, thrown.getFirst().getClass());
            AtomicInteger ran = new AtomicInteger();
            serial.call(ran::incrementAndGet);
            assertEquals(1, ran.get());
        }
    }
}
