/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */

package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.xpack.esql.datasources.StorageIterator;
import org.elasticsearch.xpack.esql.datasources.spi.Configured;
import org.elasticsearch.xpack.esql.datasources.spi.StorageObject;
import org.elasticsearch.xpack.esql.datasources.spi.StoragePath;
import org.elasticsearch.xpack.esql.datasources.spi.StorageProvider;
import org.elasticsearch.xpack.esql.datasources.spi.StorageProviderFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@link StorageProvider} for {@code esapi://}: an object is the JSON an API answers, fetched as the user running the
 * query when it is first read. {@link EsApiFormatReader} turns it into rows.
 */
public final class EsApiStorageProvider implements CompatStorageProvider {

    /** The settings that shape the call; {@code path} belongs to the format reader. */
    static final Set<String> CONFIG_KEYS = Set.of("params", "body", "timeout");

    static StorageProviderFactory factory() {
        return StorageProviderFactory.of(
            () -> new EsApiStorageProvider(Map.of()),
            config -> Configured.fromKnownSubset(config, config, CONFIG_KEYS),
            EsApiStorageProvider::new
        );
    }

    private final Map<String, Object> config;

    EsApiStorageProvider(Map<String, Object> config) {
        this.config = config == null ? Map.of() : config;
    }

    @Override
    public StorageObject newObject(StoragePath path) {
        validateScheme(path);
        return new ApiObject(path, EsApiConfig.parse(path.toString(), config));
    }

    @Override
    public StorageObject newObject(StoragePath path, long length) {
        return newObject(path);
    }

    @Override
    public StorageObject newObject(StoragePath path, long length, Instant lastModified) {
        return newObject(path);
    }

    @Override
    public StorageIterator listObjects(StoragePath prefix, boolean recursive) {
        throw new UnsupportedOperationException("an esapi:// resource is one API call, not a directory");
    }

    @Override
    public boolean exists(StoragePath path) {
        validateScheme(path);
        // reachability and privileges are checked by the call itself
        return true;
    }

    @Override
    public List<String> supportedSchemes() {
        return List.of(EsApiConfig.SCHEME);
    }

    @Override
    public boolean supportsStableMetadata() {
        // API responses change on every call; never cache under a stale identity.
        return false;
    }

    @Override
    public void close() {}

    private static void validateScheme(StoragePath path) {
        String scheme = path.scheme().toLowerCase(Locale.ROOT);
        if (EsApiConfig.SCHEME.equals(scheme) == false) {
            throw new IllegalArgumentException("EsApiStorageProvider only supports esapi://, got: " + scheme);
        }
    }

    /** One API response. The call is made on first read, in the reading thread's (the user's) context, and kept. */
    private static final class ApiObject implements CompatStorageObject {
        private final StoragePath path;
        private final EsApiConfig config;
        private final Instant created = Instant.now();
        private byte[] bytes;

        ApiObject(StoragePath path, EsApiConfig config) {
            this.path = path;
            this.config = config;
        }

        private synchronized byte[] bytes() {
            if (bytes == null) {
                try {
                    bytes = EsApiClient.call(config);
                } catch (EsApiClient.Refused e) {
                    // an error type Elasticsearch passes on with its message, so the user sees the API's own reason
                    throw CompatErrors.refused(path, e.status, e.reason);
                } catch (InternalRest.TooLarge e) {
                    throw CompatErrors.failed(path, e.getMessage());
                }
            }
            return bytes;
        }

        @Override
        public InputStream newStream(long position, long length) throws IOException {
            // The whole response, whatever length is asked for: the file source may ask for the length it saw while
            // planning, and an API's answer (_nodes/stats, _tasks) is a different size on every call. It is one JSON
            // document, read whole, never split.
            byte[] b = bytes();
            int from = (int) Math.min(Math.max(0, position), b.length);
            return new ByteArrayInputStream(b, from, b.length - from);
        }

        @Override
        public long length() {
            return bytes().length;
        }

        @Override
        public Instant lastModified() {
            return created;
        }

        @Override
        public boolean exists() {
            return true;
        }

        @Override
        public StoragePath path() {
            return path;
        }
    }
}
