package pbl6.daotao.sync;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Approved 27-resource CT-26 catalog and wire/binding value types. */
public final class CtCatalog {

    private static final Map<String, Resource> RESOURCES = loadResources();
    static final CtCatalog DEFAULT = new CtCatalog();

    public record Resource(
            String resource,
            String url,
            String table,
            String primaryKey,
            String sqlKeyType,
            Profile profile) {

        public record Profile(int defaultLimit, int maxLimit, long maxRows, long maxBytes, int deadlineSeconds) {
            public Profile {
                if (defaultLimit < 1
                        || maxLimit < defaultLimit
                        || maxRows < 1
                        || maxBytes < 1
                        || deadlineSeconds < 1) {
                    throw new IllegalArgumentException("Invalid export profile");
                }
            }
        }

        public Resource {
            if (resource == null
                    || !resource.matches("[a-z]+(?:-[a-z]+)*")
                    || table == null
                    || !table.matches("[A-Za-z][A-Za-z0-9_]*")
                    || primaryKey == null
                    || !primaryKey.matches("[A-Za-z][A-Za-z0-9_]*")
                    || url == null
                    || !url.startsWith("/api/dao-tao/")
                    || profile == null) {
                throw new IllegalArgumentException("Invalid approved resource");
            }
        }
    }

    /** Only a resource slice supplies a mapper. Catalog entries alone never activate APIs. */
    public record Binding(Resource resource, Mapper mapper) {
        @FunctionalInterface
        public interface Mapper {
            JsonNode data(ResultSet row) throws SQLException;
        }
    }

    public record Metadata(
            String mode,
            UUID epoch,
            UUID exportId,
            String fromVersion,
            String toVersion,
            String asOf) {

        public ObjectNode page(ArrayNode items, String cursor) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("mode", mode);
            node.put("source_epoch", epoch.toString());
            node.put("export_id", exportId.toString());
            if (fromVersion == null) {
                node.putNull("from_version");
            } else {
                node.put("from_version", fromVersion);
            }
            node.put("to_version", toVersion);
            node.put("as_of", asOf);
            node.set("items", items);
            if (cursor == null) {
                node.putNull("next_cursor");
            } else {
                node.put("next_cursor", cursor);
            }
            return node;
        }
    }

    public CtCatalog() {}

    public Collection<Resource> all() {
        return RESOURCES.values();
    }

    public Resource resource(String name) {
        Resource result = RESOURCES.get(name);
        if (result == null) {
            throw new IllegalArgumentException("Unknown SIS resource");
        }
        return result;
    }

    private static Map<String, Resource> loadResources() {
        try (var input = CtCatalog.class.getResourceAsStream("/contracts/ct26-resources.json")) {
            List<Resource> rows = new ObjectMapper().readValue(input, new TypeReference<>() {});
            var map = new LinkedHashMap<String, Resource>(rows.size());
            for (Resource row : rows) {
                if (map.put(row.resource(), row) != null) {
                    throw new IllegalStateException("Duplicate resource");
                }
            }
            return Collections.unmodifiableMap(map);
        } catch (IOException e) {
            throw new IllegalStateException("Approved catalog unavailable", e);
        }
    }
}
