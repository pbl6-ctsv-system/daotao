package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.List;
import java.util.UUID;

/** Pinned approved wire, plus SQL bigint/version/UTF-16 semantics. */
public final class CtSchema {
    private static final ObjectNode CONTRACT = loadContract();
    private final JsonSchema schema;
    private final JsonNode properties;

    public CtSchema(String resource) {
        var config = new SchemaValidatorsConfig();
        config.setFormatAssertionsEnabled(true);
        var root = responseSchema(resource);
        schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(root, config);
        schema.initializeValidators();
        properties = root.path("$defs").path(resource + "_ct_data").path("properties");
    }

    private static ObjectNode loadContract() {
        try (var input = CtSchema.class.getResourceAsStream("/contracts/sis-ct26.schema.json")) {
            return (ObjectNode) new ObjectMapper().readTree(input);
        } catch (IOException e) {
            throw new IllegalStateException("Pinned CT schema unavailable", e);
        }
    }

    // Compiling all 127 definitions for each cached resource exhausts the heap during an ALL run.
    // Follow every transitive reference, preserving the original constraints and format assertions.
    private static ObjectNode responseSchema(String resource) {
        String prefix = "#/$defs/";
        String response = resource + "_ct_response";
        var catalog = CONTRACT.path("$defs");
        if (!catalog.has(response)) throw new IllegalArgumentException("Unknown approved CT schema");
        ObjectNode root = CONTRACT.objectNode();
        root.set("$schema", CONTRACT.get("$schema"));
        root.set("$id", CONTRACT.get("$id"));
        root.put("$ref", prefix + response);
        ObjectNode definitions = root.putObject("$defs");
        var pending = new ArrayDeque<String>();
        pending.add(response);
        while (!pending.isEmpty()) {
            String name = pending.removeFirst();
            if (definitions.has(name)) continue;
            JsonNode definition = catalog.required(name);
            definitions.set(name, definition);
            for (JsonNode ref : definition.findValues("$ref")) {
                String path = ref.asText();
                if (!path.startsWith(prefix)) throw new IllegalStateException("Unexpected CT schema reference");
                pending.add(path.substring(prefix.length()));
            }
        }
        return root;
    }

    public void validate(JsonNode page) {
        if (!schema.validate(page).isEmpty()) throw new IllegalArgumentException("CT response schema mismatch");
        for (String key : List.of("source_epoch", "export_id")) {
            String value = page.path(key).asText();
            if (value.length() != 36 || !UUID.fromString(value).toString().equalsIgnoreCase(value)) {
                throw new IllegalArgumentException("Invalid CT UUID");
            }
        }
        if (!OffsetDateTime.parse(page.path("as_of").asText()).getOffset().equals(ZoneOffset.UTC)) {
            throw new IllegalArgumentException("UTC required");
        }
        long upper = number(page.path("to_version"));
        long lower = page.path("from_version").isNull() ? 0 : number(page.path("from_version"));
        if (lower > upper) throw new IllegalArgumentException("Invalid CT window");
        long previous = 0;
        for (var item : page.path("items")) {
            long id = number(item.path("source_id"));
            if (id <= previous) throw new IllegalArgumentException("IDs must be unique/numerically ordered");
            previous = id;
            if (page.path("mode").asText().equals("incremental")) {
                long version = number(item.path("change_version"));
                if (version <= lower || version > upper) {
                    throw new IllegalArgumentException("Change outside CT window");
                }
            }
            item.path("data").fields().forEachRemaining(field -> {
                int limit = sqlTextLimit(properties.path(field.getKey()));
                var value = field.getValue();
                if (value.isTextual() && limit >= 0 && value.textValue().length() > limit) {
                    throw new IllegalArgumentException("SQL UTF-16 length exceeded");
                }
            });
        }
    }

    private static int sqlTextLimit(JsonNode property) {
        if (property.path("maxLength").isInt()) return property.path("maxLength").asInt();
        for (var branch : property.path("anyOf")) {
            int value = sqlTextLimit(branch);
            if (value >= 0) return value;
        }
        return -1;
    }

    public static long number(JsonNode value) {
        if (!value.isTextual() || !value.textValue().matches("0|[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("Bigint string required");
        }
        return Long.parseLong(value.textValue());
    }
}
