/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.action.ActionListener;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.BytesReference;
import org.elasticsearch.common.bytes.ReleasableBytesReference;
import org.elasticsearch.common.util.concurrent.ThreadContext;
import org.elasticsearch.http.HttpBody;
import org.elasticsearch.http.HttpChannel;
import org.elasticsearch.http.HttpRequest;
import org.elasticsearch.http.HttpResponse;
import org.elasticsearch.rest.AbstractRestChannel;
import org.elasticsearch.rest.ChunkedRestResponseBodyPart;
import org.elasticsearch.rest.RestController;
import org.elasticsearch.rest.RestRequest;
import org.elasticsearch.rest.RestResponse;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.transport.BytesRefRecycler;
import org.elasticsearch.xcontent.XContentParserConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs a REST request through this node's own {@link RestController}, in memory, on the current thread
 * context. That context already holds the querying user's authentication (ES|QL runs the query in it),
 * so the API is authorised exactly as if the user had called it: no network hop, no credentials.
 */
final class InternalRest {

    record Response(int status, byte[] body) {}

    /**
     * The largest response read. The whole body is held on the heap (and parsed there), outside any circuit breaker, so
     * an API that answers more than this is refused rather than risk the node.
     */
    static final int MAX_RESPONSE_BYTES = 100 * 1024 * 1024;

    /** The API answered more than is read. */
    static final class TooLarge extends RuntimeException {
        TooLarge(long maxBytes) {
            super("the response is larger than the " + (maxBytes >= 1 << 20 ? (maxBytes >> 20) + " MB" : maxBytes + " bytes")
                + " an es_api dataset may return; narrow the call (a more specific path, params such as filter_path, a smaller size)");
        }
    }

    private InternalRest() {}

    static Response get(RestController controller, ThreadContext threadContext, String uri, String body, Duration timeout) {
        // before anything is dispatched
        String authentication = callerAuthentication(threadContext, EsApiNode.securityEnabled());
        MemRequest http = new MemRequest(uri, body);
        MemChannel httpChannel = new MemChannel();
        RestRequest request = RestRequest.request(XContentParserConfiguration.EMPTY.withRegistry(EsApiNode.xContentRegistry()), http, httpChannel);
        CompletableFuture<RestResponse> done = new CompletableFuture<>();
        AbstractRestChannel channel = new AbstractRestChannel(request, true) {
            @Override
            public void sendResponse(RestResponse response) {
                done.complete(response);
            }
        };
        // A fresh context, as on an HTTP worker thread, that carries over only who the caller is:
        // dispatch sets its own per-request headers and refuses ones that are already there.
        try {
            try (ThreadContext.StoredContext ignore = threadContext.stashContext()) {
                if (authentication != null) {
                    threadContext.putHeader(EsApiNode.AUTHENTICATION_HEADER, authentication);
                }
                controller.dispatchRequest(request, channel, threadContext);
            }
            return read(await(done, uri, timeout), timeout, MAX_RESPONSE_BYTES);
        } finally {
            // As when an HTTP client hangs up. Handlers that can be cancelled (_search, _nodes/stats, _tasks, ...) register
            // here: after a timeout this cancels what is still running, and after an answer it lets them forget the channel.
            httpChannel.close();
        }
    }

    /**
     * Who is calling: the authentication Elasticsearch security put in the thread context. With security on there always
     * is one; should it ever be missing, the call is refused rather than dispatched with no identity (which
     * Elasticsearch could take for one of its own internal requests).
     */
    static String callerAuthentication(ThreadContext threadContext, boolean securityEnabled) {
        String authentication = threadContext.getHeader(EsApiNode.AUTHENTICATION_HEADER);
        if (authentication == null && securityEnabled) {
            throw new IllegalStateException("es_api: no authenticated user in this context; refusing to call the API without one");
        }
        return authentication;
    }

    /** Waits for the response. One that arrives after the wait was given up is released then: nobody else will. */
    static RestResponse await(CompletableFuture<RestResponse> done, String uri, Duration timeout) {
        try {
            return done.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            done.thenAccept(RestResponse::close);
            throw new IllegalStateException("GET " + uri + " didn't answer within " + timeout.toSeconds() + "s");
        } catch (ExecutionException e) {
            throw new IllegalStateException("GET " + uri + " failed: " + e.getCause(), e.getCause());
        } catch (InterruptedException e) {
            done.thenAccept(RestResponse::close);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted calling " + uri, e);
        }
    }

    /**
     * Status and body, then releases the response, as the HTTP layer does once it has written one: a _search response,
     * for one, holds ref-counted hits until then.
     */
    static Response read(RestResponse response, Duration timeout, int maxBytes) {
        try (response) {
            return new Response(response.status().getStatus(), bodyOf(response, timeout, maxBytes));
        }
    }

    /** The body, copied (the response's own bytes go when it is released); {@link TooLarge} once it passes maxBytes. */
    private static byte[] bodyOf(RestResponse response, Duration timeout, int maxBytes) {
        try {
            if (response.isChunked() == false) {
                BytesReference content = response.content();
                if (content == null) {
                    return new byte[0];
                }
                if (content.length() > maxBytes) {
                    throw new TooLarge(maxBytes);
                }
                return BytesReference.toBytes(content);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ChunkedRestResponseBodyPart part = response.chunkedContent();
            while (true) {
                while (part.isPartComplete() == false) {
                    try (ReleasableBytesReference chunk = part.encodeChunk(1 << 16, BytesRefRecycler.NON_RECYCLING_INSTANCE)) {
                        if (out.size() + chunk.length() > maxBytes) {
                            throw new TooLarge(maxBytes);
                        }
                        chunk.writeTo(out);
                    }
                }
                if (part.isLastPart()) {
                    break;
                }
                CompletableFuture<ChunkedRestResponseBodyPart> next = new CompletableFuture<>();
                part.getNextPart(ActionListener.wrap(next::complete, next::completeExceptionally));
                part = next.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            }
            return out.toByteArray();
        } catch (IOException | ExecutionException | TimeoutException e) {
            throw new IllegalStateException("reading the API response failed: " + e, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading the API response", e);
        }
    }

    /** A GET as it would arrive over HTTP, minus the network. */
    private static final class MemRequest implements CompatHttpRequest {
        private final String uri;
        private final Map<String, List<String>> headers = new HashMap<>();
        private HttpBody body;

        MemRequest(String uri, String body) {
            this.uri = uri;
            this.headers.put("Accept", List.of("application/json"));
            if (body != null) {
                this.headers.put("Content-Type", List.of("application/json"));
                this.body = HttpBody.fromBytesReference(new BytesArray(body.getBytes(StandardCharsets.UTF_8)));
            } else {
                this.body = HttpBody.empty();
            }
        }

        @Override
        public RestRequest.Method method() {
            return RestRequest.Method.GET;
        }

        @Override
        public String uri() {
            return uri;
        }

        @Override
        public Map<String, List<String>> getHeaders() {
            return headers;
        }

        @Override
        public HttpBody body() {
            return body;
        }

        @Override
        public void setBody(HttpBody body) {
            this.body = body;
        }

        @Override
        public List<String> strictCookies() {
            return List.of();
        }

        @Override
        public HttpVersion protocolVersion() {
            return HttpVersion.HTTP_1_1;
        }

        @Override
        public HttpRequest removeHeader(String header) {
            headers.remove(header);
            return this;
        }

        @Override
        public boolean hasContent() {
            return body instanceof HttpBody.Full full && full.bytes().length() > 0;
        }

        @Override
        public HttpResponse createResponse(RestStatus status, BytesReference content) {
            return new MemResponse();
        }

        @Override
        public HttpResponse createResponse(RestStatus status, ChunkedRestResponseBodyPart firstBodyPart) {
            return new MemResponse();
        }

        @Override
        public Exception getInboundException() {
            return null;
        }

        @Override
        public void release() {}
    }

    private static final class MemResponse implements HttpResponse {
        @Override
        public void addHeader(String name, String value) {}

        @Override
        public boolean containsHeader(String name) {
            return false;
        }
    }

    /** No connection behind it; closing it tells whoever listens (request cancellation) that the caller is gone. */
    static final class MemChannel implements HttpChannel {
        private static final InetSocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        private List<ActionListener<Void>> closeListeners = new ArrayList<>();

        @Override
        public void sendResponse(HttpResponse response, ActionListener<Void> listener) {
            listener.onResponse(null);
        }

        @Override
        public InetSocketAddress getLocalAddress() {
            return LOOPBACK;
        }

        @Override
        public InetSocketAddress getRemoteAddress() {
            return LOOPBACK;
        }

        @Override
        public void close() {
            List<ActionListener<Void>> listeners;
            synchronized (this) {
                listeners = closeListeners;
                closeListeners = null;
            }
            if (listeners != null) {
                for (ActionListener<Void> listener : listeners) {
                    try {
                        listener.onResponse(null);
                    } catch (RuntimeException e) {
                        // one listener's failure is not the caller's, nor the next listener's
                    }
                }
            }
        }

        @Override
        public void addCloseListener(ActionListener<Void> listener) {
            synchronized (this) {
                if (closeListeners != null) {
                    closeListeners.add(listener);
                    return;
                }
            }
            // already closed
            listener.onResponse(null);
        }

        @Override
        public synchronized boolean isOpen() {
            return closeListeners != null;
        }
    }
}
