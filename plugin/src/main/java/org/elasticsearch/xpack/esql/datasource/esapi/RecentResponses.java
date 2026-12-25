/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Response bodies kept for a short time, never more than a fixed number of bytes in total. An entry goes when its time
 * is up: on the next call here and, so that the last response doesn't stay on the heap of an idle node, through the
 * timer it was handed to when it was put. Oldest entries make room for a new one.
 */
final class RecentResponses {

    private record Entry(byte[] body, long expiresAt) {}

    private final long maxBytes;
    private final long ttlMillis;
    /** Runs a task once after a delay in milliseconds. */
    private final BiConsumer<Runnable, Long> timer;
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private long bytes;

    RecentResponses(long maxBytes, long ttlMillis, BiConsumer<Runnable, Long> timer) {
        this.maxBytes = maxBytes;
        this.ttlMillis = ttlMillis;
        this.timer = timer;
    }

    synchronized byte[] get(String key, long now) {
        expire(now);
        Entry e = entries.get(key);
        return e == null ? null : e.body();
    }

    void put(String key, byte[] body, long now) {
        Entry entry = new Entry(body, now + ttlMillis);
        synchronized (this) {
            expire(now);
            remove(key, entries.get(key));
            if (body.length > maxBytes) {
                return;
            }
            Iterator<Entry> oldest = entries.values().iterator();
            while (bytes + body.length > maxBytes && oldest.hasNext()) {
                bytes -= oldest.next().body().length;
                oldest.remove();
            }
            entries.put(key, entry);
            bytes += body.length;
        }
        timer.accept(() -> remove(key, entry), ttlMillis);
    }

    /** The bytes held right now. */
    synchronized long bytes() {
        return bytes;
    }

    private void expire(long now) {
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (e.expiresAt() <= now) {
                bytes -= e.body().length;
                it.remove();
            }
        }
    }

    /** Drops this very entry, if it is still the one under the key. */
    private synchronized void remove(String key, Entry entry) {
        if (entry != null && entries.get(key) == entry) {
            entries.remove(key);
            bytes -= entry.body().length;
        }
    }
}
