/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */
package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.common.ValidationException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsApiConfigTests {

    static EsApiConfig parse(Object timeout) {
        return EsApiConfig.parse("esapi://_cluster/health", timeout == null ? Map.of() : Map.of("timeout", timeout));
    }

    @Test
    void timeoutDefaultsToAMinute() {
        assertEquals(Duration.ofSeconds(60), parse(null).timeout());
    }

    @Test
    void timeoutUpToTheMaximumIsKept() {
        assertEquals(Duration.ofSeconds(300), parse(300).timeout());
        assertEquals(Duration.ofSeconds(300), parse("300").timeout());
        assertEquals(Duration.ofSeconds(1), parse(0).timeout());
    }

    @Test
    void timeoutOverTheMaximumIsRefused() {
        for (Object tooLong : new Object[] { 301, "301", 86_400, Long.MAX_VALUE }) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> parse(tooLong));
            assertTrue(e.getMessage().contains("[timeout] must be at most 300 seconds"), e.getMessage());
        }
    }

    @Test
    void creatingADatasetWithTooLongATimeoutIsRefused() {
        ValidationException e = assertThrows(
            ValidationException.class,
            () -> new EsApiDataSourceValidator().validateDataset(Map.of(), "esapi://_cluster/health", Map.of("timeout", 3600))
        );
        assertTrue(e.getMessage().contains("[timeout] must be at most 300 seconds"), e.getMessage());
    }
}
