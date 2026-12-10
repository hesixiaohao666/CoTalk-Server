package ai;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ThreadLocalRandom;

/**
 * HTTP 请求的指数退避重试。仅重试网络异常、408/425/429/5xx。
 */
public final class HttpRetry {

    private HttpRetry() {
    }

    public static HttpResponse<String> send(HttpClient client,
                                           HttpRequest request,
                                           int retryMax,
                                           long baseBackoffMs,
                                           long maxBackoffMs,
                                           long totalTimeoutMs)
            throws IOException, InterruptedException {
        int retries = Math.max(0, Math.min(5, retryMax));
        long base = Math.max(100L, baseBackoffMs);
        long cap = Math.max(base, maxBackoffMs);
        long deadline = System.currentTimeMillis()
                + Math.max(1000L, totalTimeoutMs);
        int attempt = 0;
        while (true) {
            try {
                HttpResponse<String> response = client.send(request,
                        HttpResponse.BodyHandlers.ofString(
                                StandardCharsets.UTF_8));
                if (response.statusCode() >= 200
                        && response.statusCode() < 300) {
                    return response;
                }
                if (!retryable(response.statusCode())
                        || attempt >= retries
                        || System.currentTimeMillis() >= deadline) {
                    return response;
                }
                sleep(delayMillis(response, attempt, base, cap, deadline));
                attempt++;
            } catch (IOException e) {
                if (attempt >= retries
                        || System.currentTimeMillis() >= deadline) {
                    throw e;
                }
                sleep(delayMillis(null, attempt, base, cap, deadline));
                attempt++;
            }
        }
    }

    private static boolean retryable(int status) {
        return status == 408 || status == 425 || status == 429
                || status == 500 || status == 502 || status == 503
                || status == 504;
    }

    private static long delayMillis(HttpResponse<String> response,
                                    int attempt,
                                    long base,
                                    long cap,
                                    long deadline) {
        long delay = Math.min(cap, base * (1L << Math.min(10, attempt)));
        if (response != null) {
            String retryAfter = response.headers()
                    .firstValue("Retry-After").orElse("");
            long seconds = parseRetryAfter(retryAfter);
            if (seconds > 0) {
                delay = Math.max(delay, seconds * 1000L);
            }
        }
        long jitter = ThreadLocalRandom.current().nextLong(
                Math.max(1L, delay / 4L));
        delay = Math.min(cap, delay + jitter);
        long remaining = deadline - System.currentTimeMillis();
        return Math.max(0L, Math.min(delay, remaining));
    }

    private static long parseRetryAfter(String value) {
        if (value == null || value.trim().isEmpty()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(value.trim()));
        } catch (NumberFormatException ignored) {
            try {
                ZonedDateTime date = ZonedDateTime.parse(value.trim(),
                        DateTimeFormatter.RFC_1123_DATE_TIME);
                long millis = date.toInstant().toEpochMilli()
                        - System.currentTimeMillis();
                return Math.max(0L, millis / 1000L);
            } catch (Exception ignoredDate) {
                return 0L;
            }
        }
    }

    private static void sleep(long millis)
            throws InterruptedException {
        if (millis > 0L) {
            Thread.sleep(millis);
        }
    }
}
