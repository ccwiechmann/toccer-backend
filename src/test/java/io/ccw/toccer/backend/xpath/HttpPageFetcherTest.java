package io.ccw.toccer.backend.xpath;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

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

    @Test
    void cookiesFromRedirectResponsesAreReplayedOnTheFollowingRequest() throws Exception {
        // Mirrors the Springer Nature challenge: the first request sets a
        // cookie and redirects; the redirect target only serves the real
        // page if the cookie is sent back. Without cookie persistence the
        // target answers with the challenge body.
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/start", exchange -> {
            exchange.getResponseHeaders().add("Set-Cookie", "session=abc; Path=/");
            exchange.getResponseHeaders().add("Location", "/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/target", exchange -> {
            final String cookie = exchange.getRequestHeaders().getFirst("Cookie");
            final byte[] body = ("session=abc".equals(cookie)
                    ? "PAGE_OK" : "CHALLENGE").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            final String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/start";
            final String result = new HttpPageFetcher().fetch(new PageRequest(url, false, null, null));
            assertEquals("PAGE_OK", result,
                    "the cookie set on the redirect response must be replayed on the redirect target");
        } finally {
            server.stop(0);
        }
    }

}