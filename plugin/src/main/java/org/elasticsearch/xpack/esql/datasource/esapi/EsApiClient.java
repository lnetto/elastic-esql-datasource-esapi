/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Map;

/**
 * Calls an Elasticsearch REST endpoint of this cluster as the user running the query: the request is
 * dispatched in memory through the node's REST controller, in the thread context that already carries
 * the user's authentication. Elasticsearch authorises it exactly as if they had made it with curl;
 * no credentials are stored or forwarded.
 */
final class EsApiClient {

    /** How long a response is reused for the same user and call: a query plans and runs well within it. */
    static final long RECENT_MILLIS = 5_000;

    /**
     * Responses, kept briefly so every read of one query sees the same bytes. Planning reads the object for its
     * columns (sometimes more than once) and execution for its rows; Elasticsearch 9.6.0 checks that execution reads
     * exactly as many bytes as planning saw, and an API's answer (_stats, _nodes/stats) changes size between calls.
     * Never more than one largest response's worth of bytes in total, and gone when the time is up.
     */
    private static final RecentResponses RECENT = new RecentResponses(InternalRest.MAX_RESPONSE_BYTES, RECENT_MILLIS, EsApiNode::later);

    private EsApiClient() {}

    /**
     * The response body. The same user making the same call within {@link #RECENT_MILLIS} gets the same body, so all
     * reads of one query agree. Throws {@link Refused} with Elasticsearch's own error (e.g. security_exception), and
     * {@link InternalRest.TooLarge} for a response over {@link InternalRest#MAX_RESPONSE_BYTES}.
     */
    static byte[] call(EsApiConfig config) {
        String identity = EsApiNode.identity();
        // per caller (a digest of who they are, so one user never gets another's response); no caller, no reuse
        String key = identity == null ? null : sha256(identity) + "|" + config.apiPath() + "|" + config.body();
        long now = System.currentTimeMillis();
        byte[] recent = key == null ? null : RECENT.get(key, now);
        if (recent != null) {
            return recent;
        }
        InternalRest.Response resp = InternalRest.get(EsApiNode.restController(), EsApiNode.threadContext(), config.apiPath(), config.body(),
            config.timeout());
        if (resp.status() / 100 != 2) {
            throw new Refused(config.apiPath(), resp.status(), reason(new String(resp.body(), StandardCharsets.UTF_8)));
        }
        if (key != null) {
            RECENT.put(key, resp.body(), now);
        }
        return resp.body();
    }

    /** The API answered an error: its HTTP status and Elasticsearch's own reason (e.g. security_exception: ...). */
    static final class Refused extends RuntimeException {
        final int status;
        final String reason;

        Refused(String apiPath, int status, String reason) {
            super("GET " + apiPath + " answered HTTP " + status + ": " + reason);
            this.status = status;
            this.reason = reason;
        }
    }

    private static String sha256(String s) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Elasticsearch's error: "type: reason" when the body is an error document. */
    static String reason(String body) {
        try {
            if (Json.parse(body) instanceof Map<?, ?> m && m.get("error") instanceof Map<?, ?> err) {
                return err.get("type") + ": " + err.get("reason");
            }
        } catch (IllegalArgumentException e) {
            // not JSON
        }
        return body.length() > 500 ? body.substring(0, 500) + "…" : body;
    }
}
