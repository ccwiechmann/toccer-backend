package io.ccw.toccer.backend.xpath;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Timing behaviour of the optional request pacing in {@link HttpPageFetcher}.
 * The tests drive {@link HttpPageFetcher#awaitRequestSlot()} directly, so no
 * network access is needed.
 */
class HttpPageFetcherTest {

    @AfterEach
    void tearDown() {
        HttpPageFetcher.setRequestIntervalMs(0);
    }

    @Test
    void pacingDisabledGrantsSlotsImmediately() throws InterruptedException {
        final long startNanos = System.nanoTime();
        HttpPageFetcher.awaitRequestSlot();
        HttpPageFetcher.awaitRequestSlot();
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsedMs < 50, "two slots must be granted immediately while pacing is disabled");
    }

    @Test
    void pacingKeepsAtLeastTheConfiguredIntervalBetweenRequests() throws InterruptedException {
        HttpPageFetcher.setRequestIntervalMs(200);
        final long startNanos = System.nanoTime();
        HttpPageFetcher.awaitRequestSlot();
        HttpPageFetcher.awaitRequestSlot();
        final long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsedMs >= 200,
                "the second slot must wait at least the configured interval (plus jitter)");
    }

}