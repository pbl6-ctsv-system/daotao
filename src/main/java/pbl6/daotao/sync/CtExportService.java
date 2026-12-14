package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class CtExportService {

    private final Map<String, CtCatalog.Binding> bindings;
    private final CtSnapshotReader reader;
    private final DiskExportStore store;
    private final UUID epoch;

    public CtExportService(
            List<CtCatalog.Binding> bindings,
            CtSnapshotReader reader,
            DiskExportStore store,
            UUID epoch) {
        var map = new LinkedHashMap<String, CtCatalog.Binding>();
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

    public Collection<CtCatalog.Binding> bindings() {
        return bindings.values();
    }

    public CtCatalog.Binding binding(String path) {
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
            String caller) {
        if (caller == null || caller.isBlank()) {
            throw new CtApiException(401, "INVALID_SERVICE_KEY");
        }
        var b = bindings.get(basePath);
        if (b == null) {
            throw new IllegalArgumentException("No implemented resource binding");
        }
        UUID exportId = CtRequest.parseStrictUuid(exportIdRaw, "export_id", true);
        UUID sourceEpoch = parseCompletionEpoch(query);
        var result = store.complete(caller, b.resource().resource(), exportId, sourceEpoch);
        return JsonNodeFactory.instance.objectNode()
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
        return CtRequest.parseStrictUuid(values[0], "source_epoch", true);
    }
}
