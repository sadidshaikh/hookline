package dev.hookline.worker.delivery;

/**
 * What one POST produced: either a response ({@code statusCode} set) or a failure ({@code failure} set).
 *
 * @param retryAfter   the raw {@code Retry-After} header, or {@code null}
 * @param bodyPrefix   at most the first 1 KB of the response body
 * @param deadlineHit  true if the 15 s total deadline cancelled the call
 */
public record HttpResult(Integer statusCode, String retryAfter, byte[] bodyPrefix, Exception failure,
                         boolean deadlineHit, int latencyMs) {

    static HttpResult response(int statusCode, String retryAfter, byte[] bodyPrefix, int latencyMs) {
        return new HttpResult(statusCode, retryAfter, bodyPrefix, null, false, latencyMs);
    }

    static HttpResult failure(Exception failure, boolean deadlineHit, int latencyMs) {
        return new HttpResult(null, null, null, failure, deadlineHit, latencyMs);
    }
}
