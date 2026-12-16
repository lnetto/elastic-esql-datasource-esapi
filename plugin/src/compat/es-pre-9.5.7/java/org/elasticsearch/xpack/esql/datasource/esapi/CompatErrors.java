/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */

package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.xpack.esql.datasources.spi.ExternalClientException;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;

/**
 * The error an API refusal becomes. Elasticsearch passes an {@link ExternalClientException} on to the user with its
 * message, where other failures lose their cause. Build.gradle picks the compat source set by esVersion.
 */
final class CompatErrors {

    private CompatErrors() {}

    static RuntimeException refused(StoragePath path, int status, String reason) {
        return new ExternalClientException("{}", "GET " + path + " answered HTTP " + status + ": " + reason);
    }
}
