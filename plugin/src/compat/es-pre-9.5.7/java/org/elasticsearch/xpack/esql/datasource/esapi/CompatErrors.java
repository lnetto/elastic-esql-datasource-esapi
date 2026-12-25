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

    /** The call couldn't be served for a reason of this plugin's own (e.g. the response is over the size limit). */
    static RuntimeException failed(StoragePath path, String reason) {
        return new ExternalClientException("{}", "GET " + path + ": " + reason);
    }
}
