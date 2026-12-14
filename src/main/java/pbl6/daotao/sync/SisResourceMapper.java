package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Whitelisted SQL columns and wire representations pinned by the SIS contracts and DDL. */
public final class SisResourceMapper {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, JsonNode> SPECS = loadSpecs();

    private SisResourceMapper() {}

    private static Map<String, JsonNode> loadSpecs() {
        try (var in = SisResourceMapper.class.getResourceAsStream("/contracts/foundation-resources.json")) {
            var result = new LinkedHashMap<String, JsonNode>();
            for (var row : JSON.readTree(in)) {
                if (result.put(row.path("resource").asText(), row) != null) {
                    throw new IllegalStateException("Duplicate resource");
                }
            }
            return Collections.unmodifiableMap(result);
        } catch (IOException e) {
            throw new IllegalStateException("Pinned mappings unavailable", e);
        }
    }

    public static List<CtCatalog.Binding> allBindings() {
        return CtCatalog.DEFAULT.all().stream()
                .map(resource -> binding(resource.resource()))
                .toList();
    }

    public static CtCatalog.Binding binding(String resource) {
        JsonNode spec = Objects.requireNonNull(SPECS.get(resource), "Unknown CT-26 resource");
        return new CtCatalog.Binding(CtCatalog.DEFAULT.resource(resource), row -> mapRow(resource, spec, row));
    }

    private static JsonNode mapRow(String resource, JsonNode spec, ResultSet row) throws SQLException {
        var data = JsonNodeFactory.instance.objectNode();
        for (var field : spec.path("fields")) {
            String name = field.path("json").asText();
            if ("source_id".equals(name)) {
                continue;
            }
            String column = field.path("sql").asText();
            String type = field.path("sqlType").asText();
            if (row.getObject(column) == null) {
                data.putNull(name);
                continue;
            }
            if ("bit".equals(type)) {
                data.put(name, row.getBoolean(column));
            } else if ("bigint".equals(type)) {
                data.put(name, Long.toString(row.getLong(column)));
            } else if ("int".equals(type) || "smallint".equals(type)) {
                data.put(name, row.getInt(column));
            } else if (type.startsWith("decimal")) {
                var value = row.getBigDecimal(column);
                String text = "academic-results".equals(resource) && "credit_ratio".equals(name)
                        ? CreditRatioNormalizer.toWireString(value)
                        : value.toPlainString();
                data.put(name, text);
            } else if ("date".equals(type)) {
                data.put(name, row.getDate(column).toLocalDate().toString());
            } else if (type.startsWith("datetimeoffset")) {
                data.put(name, row.getObject(column, OffsetDateTime.class).toInstant().toString());
            } else {
                data.put(name, row.getString(column));
            }
        }
        return data;
    }
}
