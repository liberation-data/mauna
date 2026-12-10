package org.liberationdata.mauna.socket;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class TimersTest {

    @Test
    void aBlockedLogWriteDoesntDelayAnIdleCheck() throws Exception {
        CountDownLatch release = new CountDownLatch(1), blocked = new CountDownLatch(1), checked = new CountDownLatch(1);
        Timers.LOGGING.execute(() -> {
            blocked.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS));
            Timers.IDLE.schedule(checked::countDown, 1, TimeUnit.MILLISECONDS);
            assertTrue(checked.await(2, TimeUnit.SECONDS), "the idle check waited on the log write");
        } finally {
            release.countDown();
        }
    }
}
