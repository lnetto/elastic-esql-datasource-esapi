/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.common.util.concurrent.EsRejectedExecutionException;
import org.elasticsearch.common.util.concurrent.ThreadContext;
import org.elasticsearch.core.TimeValue;
import org.elasticsearch.rest.RestController;
import org.elasticsearch.threadpool.ThreadPool;
import org.elasticsearch.xcontent.NamedXContentRegistry;

/**
 * This node's thread context (where ES|QL keeps the querying user's authentication) and its REST
 * controller (where the API handlers are). Set when the plugin's components and REST handlers are created.
 */
final class EsApiNode {

    /** Where Elasticsearch security keeps the authenticated identity of the current request. */
    static final String AUTHENTICATION_HEADER = "_xpack_security_authentication";

    private static volatile ThreadPool threadPool;
    private static volatile ThreadContext threadContext;
    /** Until the node says otherwise, as Elasticsearch itself defaults. */
    private static volatile boolean securityEnabled = true;
    private static volatile RestController restController;
    private static volatile NamedXContentRegistry xContentRegistry = NamedXContentRegistry.EMPTY;

    private EsApiNode() {}

    static void init(ThreadPool tp, NamedXContentRegistry registry, boolean security) {
        threadPool = tp;
        threadContext = tp.getThreadContext();
        xContentRegistry = registry;
        securityEnabled = security;
    }

    /** Whether security is on ({@code xpack.security.enabled}): then every call must carry who is making it. */
    static boolean securityEnabled() {
        return securityEnabled;
    }

    /**
     * Runs the task once, after the delay, on the node's own scheduler and generic pool: no thread of this plugin's.
     * Does nothing before the node is set up or while it shuts down.
     */
    static void later(Runnable task, long delayMillis) {
        ThreadPool tp = threadPool;
        if (tp == null) {
            return;
        }
        try {
            tp.schedule(task, TimeValue.timeValueMillis(delayMillis), tp.generic());
        } catch (EsRejectedExecutionException e) {
            // shutting down
        }
    }

    /** Request bodies (e.g. a _search query) parse with the node's registry of query/aggregation types. */
    static NamedXContentRegistry xContentRegistry() {
        return xContentRegistry;
    }

    static void init(RestController rc) {
        restController = rc;
    }

    static ThreadContext threadContext() {
        ThreadContext tc = threadContext;
        if (tc == null) {
            throw new IllegalStateException("esql-datasource-esapi isn't initialised on this node");
        }
        return tc;
    }

    static RestController restController() {
        RestController rc = restController;
        if (rc == null) {
            throw new IllegalStateException("esql-datasource-esapi has no REST controller on this node");
        }
        return rc;
    }

    /** Who is calling (Elasticsearch's serialized authentication), or null (only ever with security off). */
    static String identity() {
        return threadContext().getHeader(AUTHENTICATION_HEADER);
    }
}
