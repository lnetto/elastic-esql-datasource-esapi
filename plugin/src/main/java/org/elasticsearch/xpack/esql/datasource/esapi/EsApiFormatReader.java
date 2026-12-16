/*
 * Elasticsearch API connector for ES|QL Data Federation.
 */

package org.elasticsearch.xpack.esql.datasource.esapi;

import org.elasticsearch.compute.data.BlockFactory;
import org.elasticsearch.compute.data.Page;
import org.elasticsearch.compute.operator.CloseableIterator;
import org.elasticsearch.xpack.esql.core.expression.Attribute;
import org.elasticsearch.xpack.esql.core.expression.Nullability;
import org.elasticsearch.xpack.esql.core.expression.ReferenceAttribute;
import org.elasticsearch.xpack.esql.core.tree.Source;
import org.elasticsearch.xpack.esql.core.type.DataType;
import org.elasticsearch.xpack.esql.datasources.spi.Configured;
import org.elasticsearch.xpack.esql.datasources.spi.FormatReadContext;
import org.elasticsearch.xpack.esql.datasources.spi.FormatReader;
import org.elasticsearch.xpack.esql.datasources.spi.PassThroughRowPositionStrategy;
import org.elasticsearch.xpack.esql.datasources.spi.RowPositionStrategy;
import org.elasticsearch.xpack.esql.datasources.spi.SimpleSourceMetadata;
import org.elasticsearch.xpack.esql.datasources.spi.SourceMetadata;
import org.elasticsearch.xpack.esql.datasources.spi.StorageObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Reads an {@code esapi://} object, the JSON an API answered, as rows. Elasticsearch 9.5.6 and later read a registered
 * dataset only through its file source (a storage provider plus a format reader), so this is how datasets are served;
 * the validator stores {@code format: esapi} on every dataset so the file source picks this reader.
 */
final class EsApiFormatReader implements CompatFormatReader {

    static final String FORMAT = "esapi";
    static final Set<String> CONFIG_KEYS = Set.of("path");

    private final BlockFactory blockFactory;
    private final String path;

    EsApiFormatReader(BlockFactory blockFactory, String path) {
        this.blockFactory = blockFactory;
        this.path = path;
    }

    @Override
    public SourceMetadata metadata(StorageObject object) throws IOException {
        JsonRows.Table table = table(object);
        List<Attribute> attributes = new ArrayList<>(table.columns().size());
        for (JsonRows.Column c : table.columns()) {
            attributes.add(attribute(c.name(), c.type()));
        }
        return new SimpleSourceMetadata(attributes, FORMAT, object.path().toString());
    }

    @Override
    public CloseableIterator<Page> read(StorageObject object, FormatReadContext context) throws IOException {
        JsonRows.Table table = table(object);
        // the planned types win: the response may have changed since planning
        Map<String, DataType> types = new HashMap<>();
        if (context.readSchema() != null) {
            context.readSchema().forEach(a -> types.put(a.name(), a.dataType()));
        }
        table.columns().forEach(c -> types.putIfAbsent(c.name(), c.type()));
        List<String> names = context.projectedColumns() != null
            ? context.projectedColumns()
            : table.columns().stream().map(JsonRows.Column::name).toList();
        List<Attribute> attributes = new ArrayList<>(names.size());
        for (String name : names) {
            attributes.add(attribute(name, types.getOrDefault(name, DataType.KEYWORD)));
        }
        int limit = context.rowLimit();
        EsApiResultCursor cursor = new EsApiResultCursor(table.rows(), attributes, blockFactory, context.batchSize(),
            limit == FormatReader.NO_LIMIT || limit < 0 ? -1 : limit);
        return new CloseableIterator<>() {
            @Override
            public boolean hasNext() {
                return cursor.hasNext();
            }

            @Override
            public Page next() {
                return cursor.next();
            }

            @Override
            public void close() {
                cursor.close();
            }
        };
    }

    private JsonRows.Table table(StorageObject object) throws IOException {
        try (InputStream in = object.newStream()) {
            return JsonRows.toTable(Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8)), path);
        }
    }

    private static Attribute attribute(String name, DataType type) {
        return new ReferenceAttribute(Source.EMPTY, null, name, type, Nullability.TRUE, null, false);
    }

    @Override
    public String formatName() {
        return FORMAT;
    }

    @Override
    public List<String> fileExtensions() {
        return List.of();
    }

    @Override
    public Configured<FormatReader> withConfigTrackingConsumedKeys(Map<String, Object> config) {
        String p = Objects.toString(EsApiConfig.effective(config).get("path"), null);
        return Configured.fromKnownSubset(new EsApiFormatReader(blockFactory, p == null || p.isBlank() ? null : p), config, CONFIG_KEYS);
    }

    @Override
    public RowPositionStrategy rowPositionStrategy() {
        return PassThroughRowPositionStrategy.INSTANCE;
    }

    @Override
    public void close() {}
}
