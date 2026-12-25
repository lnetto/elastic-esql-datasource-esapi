/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */

package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.xpack.esql.datasources.spi.ExternalClientException;
import org.elasticsearch.xpack.esql.datasources.spi.ExternalException;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;

/**
 * The error an API refusal becomes. Elasticsearch passes an {@link ExternalClientException} on to the user with its
 * message, where other failures lose their cause; 9.6.0 builds that message from a condition and a detail code.
 * Build.gradle picks the compat source set by esVersion.
 */
final class CompatErrors {

    private CompatErrors() {}

    static RuntimeException refused(StoragePath path, int status, String reason) {
        ExternalException.Condition condition = switch (status) {
            case 401, 403 -> ExternalException.Condition.ACCESS_DENIED;
            case 404 -> ExternalException.Condition.OBJECT_NOT_FOUND;
            default -> ExternalException.Condition.METADATA_UNAVAILABLE;
        };
        return new ExternalClientException(condition, path, "HTTP " + status + ": " + reason, "");
    }

    /** The call couldn't be served for a reason of this plugin's own (e.g. the response is over the size limit). */
    static RuntimeException failed(StoragePath path, String reason) {
        return new ExternalClientException(ExternalException.Condition.METADATA_UNAVAILABLE, path, reason, "");
    }
}
