/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class RecentResponsesTests {

    /** The timer's tasks, run by the test when it says the time is up. */
    private final List<Runnable> timers = new ArrayList<>();
    private final RecentResponses recent = new RecentResponses(10, 5_000, (task, delay) -> {
        assertEquals(5_000L, delay);
        timers.add(task);
    });

    @Test
    void sameBytesWhileRecent() {
        byte[] body = new byte[4];
        recent.put("a", body, 1_000);
        assertSame(body, recent.get("a", 5_999));
        assertNull(recent.get("b", 5_999));
    }

    @Test
    void goneWhenTheTimeIsUp() {
        recent.put("a", new byte[4], 1_000);
        assertNull(recent.get("a", 6_000));
        assertEquals(0, recent.bytes());
    }

    @Test
    void theLastResponseGoesWithoutAnotherCall() {
        recent.put("a", new byte[4], 1_000);
        assertEquals(4, recent.bytes());
        assertEquals(1, timers.size());
        timers.get(0).run();
        assertEquals(0, recent.bytes());
    }

    @Test
    void aTimerOnlyDropsItsOwnEntry() {
        recent.put("a", new byte[4], 1_000);
        byte[] newer = new byte[3];
        recent.put("a", newer, 4_000);
        assertEquals(3, recent.bytes());
        timers.get(0).run();
        assertSame(newer, recent.get("a", 6_000));
        timers.get(1).run();
        assertEquals(0, recent.bytes());
    }

    @Test
    void neverMoreThanTheMaximumInTotal() {
        byte[] a = new byte[4], b = new byte[4], c = new byte[4];
        recent.put("a", a, 1_000);
        recent.put("b", b, 1_001);
        assertEquals(8, recent.bytes());
        recent.put("c", c, 1_002);
        assertEquals(8, recent.bytes());
        assertNull(recent.get("a", 1_003), "the oldest made room");
        assertSame(b, recent.get("b", 1_003));
        assertSame(c, recent.get("c", 1_003));
        recent.put("d", new byte[10], 1_004);
        assertEquals(10, recent.bytes());
        assertNull(recent.get("b", 1_005));
    }

    @Test
    void aResponseOverTheMaximumIsNotKept() {
        recent.put("a", new byte[4], 1_000);
        recent.put("big", new byte[11], 1_001);
        assertNull(recent.get("big", 1_002));
        assertEquals(4, recent.bytes());
    }
}
