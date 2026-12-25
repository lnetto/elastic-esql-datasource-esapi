/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import org.apache.lucene.util.BytesRef;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.common.bytes.BytesArray;
import org.elasticsearch.common.bytes.ReleasableBytesReference;
import org.elasticsearch.common.recycler.Recycler;
import org.elasticsearch.common.settings.Settings;
import org.elasticsearch.common.util.concurrent.ThreadContext;
import org.elasticsearch.rest.ChunkedRestResponseBodyPart;
import org.elasticsearch.rest.RestResponse;
import org.elasticsearch.rest.RestStatus;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InternalRestTests {

    static final Duration TIMEOUT = Duration.ofSeconds(5);

    /** A chunked body of so many 4-byte chunks, counting how many were asked for. */
    static final class Chunks implements ChunkedRestResponseBodyPart {
        final int total;
        final AtomicInteger encoded = new AtomicInteger();

        Chunks(int total) {
            this.total = total;
        }

        @Override
        public boolean isPartComplete() {
            return encoded.get() >= total;
        }

        @Override
        public boolean isLastPart() {
            return true;
        }

        @Override
        public void getNextPart(ActionListener<ChunkedRestResponseBodyPart> listener) {
            throw new AssertionError("no next part");
        }

        @Override
        public ReleasableBytesReference encodeChunk(int sizeHint, Recycler<BytesRef> recycler) {
            encoded.incrementAndGet();
            return new ReleasableBytesReference(new BytesArray("abcd".getBytes(StandardCharsets.UTF_8)), () -> {});
        }

        @Override
        public String getResponseContentTypeString() {
            return "application/json";
        }
    }

    static RestResponse plain(int bytes) {
        return new RestResponse(RestStatus.OK, "application/json", new BytesArray(new byte[bytes]));
    }

    @Test
    void readsABodyUpToTheMaximum() {
        InternalRest.Response r = InternalRest.read(plain(10), TIMEOUT, 10);
        assertEquals(200, r.status());
        assertEquals(10, r.body().length);
    }

    @Test
    void refusesABodyOverTheMaximum() {
        InternalRest.TooLarge e = assertThrows(InternalRest.TooLarge.class, () -> InternalRest.read(plain(11), TIMEOUT, 10));
        assertTrue(e.getMessage().contains("larger than the 10 bytes"), e.getMessage());
    }

    @Test
    void theMessageNamesTheRealLimit() {
        assertTrue(new InternalRest.TooLarge(InternalRest.MAX_RESPONSE_BYTES).getMessage().contains("larger than the 100 MB"));
    }

    @Test
    void readsAChunkedBodyUpToTheMaximum() {
        AtomicBoolean released = new AtomicBoolean();
        InternalRest.Response r = InternalRest.read(RestResponse.chunked(RestStatus.OK, new Chunks(3), () -> released.set(true)), TIMEOUT, 12);
        assertArrayEquals("abcdabcdabcd".getBytes(StandardCharsets.UTF_8), r.body());
        assertTrue(released.get(), "the response is released once read");
    }

    @Test
    void stopsReadingAChunkedBodyAtTheMaximum() {
        Chunks chunks = new Chunks(1_000_000);
        AtomicBoolean released = new AtomicBoolean();
        RestResponse response = RestResponse.chunked(RestStatus.OK, chunks, () -> released.set(true));
        assertThrows(InternalRest.TooLarge.class, () -> InternalRest.read(response, TIMEOUT, 10));
        assertEquals(3, chunks.encoded.get(), "nothing is buffered past the limit");
        assertTrue(released.get(), "the response is released when reading it fails, too");
    }

    @Test
    void aResponseThatComesAfterTheTimeoutIsReleased() {
        CompletableFuture<RestResponse> done = new CompletableFuture<>();
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> InternalRest.await(done, "/_slow", Duration.ofMillis(20)));
        assertTrue(e.getMessage().contains("didn't answer"), e.getMessage());
        AtomicBoolean released = new AtomicBoolean();
        done.complete(RestResponse.chunked(RestStatus.OK, new Chunks(1), () -> released.set(true)));
        assertTrue(released.get());
    }

    @Test
    void withSecurityOnACallWithoutAnAuthenticatedUserIsRefused() {
        ThreadContext context = new ThreadContext(Settings.EMPTY);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> InternalRest.callerAuthentication(context, true));
        assertTrue(e.getMessage().contains("no authenticated user"), e.getMessage());
        // and nothing is dispatched: there is no controller here to dispatch to
        assertTrue(EsApiNode.securityEnabled(), "on unless the node says otherwise");
        assertThrows(IllegalStateException.class, () -> InternalRest.get(null, context, "/_cluster/health", null, TIMEOUT));
    }

    @Test
    void withSecurityOffThereIsNoUserToCarry() {
        assertNull(InternalRest.callerAuthentication(new ThreadContext(Settings.EMPTY), false));
    }

    @Test
    void theCallersAuthenticationIsCarried() {
        ThreadContext context = new ThreadContext(Settings.EMPTY);
        context.putHeader(EsApiNode.AUTHENTICATION_HEADER, "who");
        assertEquals("who", InternalRest.callerAuthentication(context, true));
        assertEquals("who", InternalRest.callerAuthentication(context, false));
    }

    @Test
    void closingTheChannelTellsItsListenersOnce() {
        InternalRest.MemChannel channel = new InternalRest.MemChannel();
        AtomicInteger told = new AtomicInteger();
        channel.addCloseListener(ActionListener.running(told::incrementAndGet));
        assertTrue(channel.isOpen());
        assertEquals(0, told.get());
        channel.close();
        assertFalse(channel.isOpen());
        assertEquals(1, told.get());
        channel.close();
        assertEquals(1, told.get());
    }

    @Test
    void aListenerAddedToAClosedChannelIsToldAtOnce() {
        InternalRest.MemChannel channel = new InternalRest.MemChannel();
        channel.close();
        AtomicInteger told = new AtomicInteger();
        channel.addCloseListener(ActionListener.running(told::incrementAndGet));
        assertEquals(1, told.get());
    }
}
