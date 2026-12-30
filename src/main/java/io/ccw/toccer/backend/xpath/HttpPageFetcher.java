package io.ccw.toccer.backend.xpath;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link PageFetcher} implementation built on the JDK
 * {@link HttpClient} (replaces Apache HttpClient 4.x, which reached end of
 * life).
 *
 * <p>
 * The {@link HttpClient} is created once and reused across all requests; the JDK
 * client is thread-safe and pooling its connections is far cheaper than
 * re-handshaking for every page. A 10 minute timeout is applied so a hanging
 * host cannot block the whole run.
 * </p>
 *
 * <p>
 * When the input XML sets {@code requestIntervalMs}, consecutive requests are
 * paced: each request waits at least that many milliseconds (plus a random
 * jitter of up to 25 % of the interval) since the previous one started. This
 * keeps bursts of fast requests away from publishers with bot protection,
 * such as Springer Nature.
 * </p>
 */
public final class HttpPageFetcher implements PageFetcher {

    private static final Logger LOG = LoggerFactory.getLogger(HttpPageFetcher.class);
    private static final Duration TIMEOUT = Duration.ofMinutes(10);
    // Optional request pacing, configured per input XML via the optional
    // <requestIntervalMs> element. Publishers with bot protection answer
    // bursts of fast requests with challenge pages or blocks. Keeping at
    // least this many milliseconds between the starts of consecutive
    // requests (plus a random jitter of up to 25 % of the interval, so the
    // pattern does not look machine-made) avoids tripping that protection.
    // 0 (the default, and the value when the element is absent) disables
    // pacing entirely.
    private static volatile int requestIntervalMs = 0;
    private static final int JITTER_DIVISOR = 4;
    private static long lastRequestStartedAtNanos = 0L;
    // Follow HTTP redirects: the JDK default (newHttpClient) does not, and
    // journals such as De Gruyter now redirect www.degruyter.com to
    // www.degruyterbrill.com. NORMAL is used so a redirect that would
    // downgrade HTTPS to HTTP is not followed.
    // Cookies: Springer Nature answers requests that do not persist cookies
    // across its redirect chain (link.springer.com -> idp.springer.com ->
    // back) with a "cookies_not_supported" challenge page instead of the
    // journal page. A CookieManager makes the client store Set-Cookie values
    // from every hop and replay them on the following requests, which is
    // what a browser does and what the challenge expects. ACCEPT_ALL is used
    // because the default policy (ACCEPT_ORIGINAL_SERVER) would discard the
    // cookies set by the intermediate idp.springer.com host.
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
            .build();

    @Override
    public String fetch(PageRequest request) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(java.net.URI.create(request.getUrl()))
                .timeout(TIMEOUT);

        addHeaders(builder, request.getHeaders());

        if (request.isPost()) {
            final byte[] body = request.getContent() == null
                    ? new byte[0]
                    : request.getContent().getBytes(StandardCharsets.UTF_8);
            builder.POST(BodyPublishers.ofByteArray(body));
        } else {
            builder.GET();
        }

        awaitRequestSlot();
        LOG.debug("Fetching {} -> {}", (request.isPost() ? "POST" : "GET"), request.getUrl());
        final HttpResponse<byte[]> response = CLIENT.send(builder.build(), BodyHandlers.ofByteArray());
        return new String(response.body(), StandardCharsets.UTF_8);
    }

    /**
     * Configures the minimum interval between the starts of consecutive HTTP
     * requests. Every request additionally waits a random jitter of up to
     * 25 % of this interval, so the request pattern does not look
     * machine-made. Values below 1 disable pacing (the default for
     * publications without a {@code requestIntervalMs} element in their
     * input XML).
     *
     * @param intervalMs the minimum milliseconds between requests; negative
     *        values are treated as 0 (pacing disabled)
     */
    public static void setRequestIntervalMs(final int intervalMs) {
        requestIntervalMs = Math.max(0, intervalMs);
    }

    /**
     * @return the configured minimum interval between requests in
     *         milliseconds; 0 means pacing is disabled
     */
    public static int getRequestIntervalMs() {
        return requestIntervalMs;
    }

    /**
     * Blocks until the next request slot is free: at least
     * {@code requestIntervalMs} milliseconds (plus a random jitter of up to
     * 25 % of the interval) must have passed since the previous request
     * started. Does nothing while pacing is disabled or before the first
     * request of the run.
     */
    static void awaitRequestSlot() throws InterruptedException {
        synchronized (HttpPageFetcher.class) {
            final int intervalMs = requestIntervalMs;
            if (intervalMs < 1 || lastRequestStartedAtNanos == 0L) {
                lastRequestStartedAtNanos = System.nanoTime();
                return;
            }
            final long intervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMs);
            final long jitterNanos = ThreadLocalRandom.current().nextLong(intervalNanos / JITTER_DIVISOR + 1);
            final long nextSlotNanos = lastRequestStartedAtNanos + intervalNanos + jitterNanos;
            final long waitNanos = nextSlotNanos - System.nanoTime();
            if (waitNanos > 0L) {
                LOG.debug("Request pacing: waiting {} ms before the next request",
                        TimeUnit.NANOSECONDS.toMillis(waitNanos));
                Thread.sleep(TimeUnit.NANOSECONDS.toMillis(waitNanos));
            }
            lastRequestStartedAtNanos = System.nanoTime();
        }
    }

    /**
     * Copies the raw {@code "Name: value"} header strings onto the request
     * builder.
     *
     * @param builder the request builder
     * @param headers the raw header strings
     */
    private static void addHeaders(HttpRequest.Builder builder, java.util.List<String> headers) {
        for (final String header : headers) {
            final int sep = header.indexOf(':');
            final String name = header.substring(0, sep).trim();
            final String value = header.substring(sep + 1).trim();
            builder.header(name, value);
        }
    }
}
