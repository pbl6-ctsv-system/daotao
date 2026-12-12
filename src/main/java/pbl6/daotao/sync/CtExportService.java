package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

public final class CtExportService {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$");

    private final Map<String, CtBinding> bindings;
    private final CtSnapshotReader reader;
    private final DiskExportStore store;
    private final UUID epoch;

    public CtExportService(List<CtBinding> bindings, CtSnapshotReader reader, DiskExportStore store, UUID epoch) {
        var map = new LinkedHashMap<String, CtBinding>();
        for (var b : bindings) {
            if (map.put(b.resource().url(), b) != null) {
                throw new IllegalArgumentException("Duplicate active URL");
            }
        }
        this.bindings = Map.copyOf(map);
        this.reader = reader;
        this.store = store;
        this.epoch = epoch;
    }

    public CtBinding binding(String path) {
        return bindings.get(path);
    }

    public ObjectNode export(String path, Map<String, String[]> query, boolean body, String caller) {
        var b = bindings.get(path);
        if (b == null) {
            throw new IllegalArgumentException("No implemented resource binding");
        }
        var request = CtRequest.parse(query, body, b.resource().profile());
        if (request.cursor() != null) {
            return store.next(request.cursor(), caller, b.resource().resource(), epoch);
        }
        return store.create(b.resource(), caller, request, (meta, sink) -> reader.read(b, request, meta, sink));
    }

    public ObjectNode complete(
            String basePath,
            String exportIdRaw,
            Map<String, String[]> query,
            boolean hasBody,
            String caller) {
        if (caller == null || caller.isBlank()) {
            throw new CtApiException(401, "INVALID_SERVICE_KEY");
        }
        var b = bindings.get(basePath);
        if (b == null) {
            throw new IllegalArgumentException("No implemented resource binding");
        }
        if (hasBody) {
            throw CtApiException.invalidParameter("body");
        }
        UUID exportId = parseStrictUuid(exportIdRaw, "export_id");
        UUID sourceEpoch = parseCompletionEpoch(query);
        var result = store.complete(caller, b.resource().resource(), exportId, sourceEpoch);
        return JSON.createObjectNode()
                .put("export_id", result.exportId().toString())
                .put("status", result.status())
                .put("released", result.released());
    }

    private static UUID parseCompletionEpoch(Map<String, String[]> query) {
        if (query == null || query.isEmpty()) {
            throw CtApiException.invalidParameter("source_epoch");
        }
        for (var entry : query.entrySet()) {
            if (!"source_epoch".equals(entry.getKey())) {
                throw CtApiException.invalidParameter(entry.getKey());
            }
        }
        String[] values = query.get("source_epoch");
        if (values == null || values.length != 1) {
            throw CtApiException.invalidParameter("source_epoch");
        }
        return parseStrictUuid(values[0], "source_epoch");
    }

    private static UUID parseStrictUuid(String raw, String field) {
        if (raw == null || !UUID_PATTERN.matcher(raw).matches()) {
            throw CtApiException.invalidParameter(field);
        }
        return UUID.fromString(raw);
    }
}
