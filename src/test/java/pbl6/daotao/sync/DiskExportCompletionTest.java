package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DiskExportCompletionTest {

    @TempDir
    Path temporary;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("11111111-aaaa-4444-bbbb-111111111111");
    private static final UUID OTHER_EPOCH = UUID.fromString("22222222-bbbb-4444-cccc-222222222222");

    static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-11T00:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private static CtResource resource(String name, String url) {
        return new CtResource(name, url, "DanToc", "DanTocID", "bigint",
                new CtResource.Profile(3, 500, 10_000, 8_388_608L, 30));
    }

    private static JsonNode row(long id) {
        var n = JSON.createObjectNode().put("source_id", Long.toString(id)).put("operation", "upsert");
        n.putNull("change_version");
        n.set("data", JSON.createObjectNode().put("code", "DT" + id).put("name", "Dân tộc " + id));
        return n;
    }

    private static DiskExportStore.Producer producer(UUID epoch, long... ids) {
        return (meta, sink) -> {
            meta.accept(new CtMetadata("full", epoch, UUID.randomUUID(), null, "55", "2026-12-11T00:00:00Z"));
            for (long id : ids) {
                sink.accept(row(id));
            }
        };
    }

    @Test
    void singlePageExportReleasesImmediatelyAndRecordsIdempotentReceipt() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("single-page");
        try (var store = new DiskExportStore(root, clock)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            var page = store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(page.path("export_id").asText());

            assertThat(page.path("items")).hasSize(2);
            assertThat(page.path("next_cursor").isNull()).isTrue();
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
            try (var files = Files.list(root)) {
                assertThat(files.filter(p -> p.getFileName().toString().startsWith("ct-")).count()).isZero();
            }

            // Calling complete() on an already-released single-page export returns idempotent already_completed
            var replay = store.complete("ctsv", "ethnicities", exportId, EPOCH);
            assertThat(replay).isEqualTo(new DiskExportStore.CompletionResult(exportId, "already_completed", false));

            // Epoch mismatch on recorded receipt -> 409 SOURCE_EPOCH_CHANGED
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", exportId, OTHER_EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(409);
                        assertThat(ex.code).isEqualTo("SOURCE_EPOCH_CHANGED");
                    });

            // Wrong caller on recorded receipt -> 404 EXPORT_NOT_FOUND (no existence oracle)
            assertThatThrownBy(() -> store.complete("other", "ethnicities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });

            // Same caller but wrong resource on recorded receipt -> 404 EXPORT_NOT_FOUND
            assertThatThrownBy(() -> store.complete("ctsv", "nationalities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });
        }
    }

    @Test
    void exactLimitSinglePageReleasesImmediatelyAndRecordsReceipt() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("exact-limit");
        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            // Exact boundary rows == limit (2 == 2): kills rows <= limit -> rows < limit mutation
            var page = store.create(r, "ctsv", new CtRequest(null, null, 2, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(page.path("export_id").asText());

            assertThat(page.path("items")).hasSize(2);
            assertThat(page.path("next_cursor").isNull()).isTrue();
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
            try (var files = Files.list(root)) {
                assertThat(files.filter(p -> p.getFileName().toString().startsWith("ct-")).count()).isZero();
            }
            assertThat(store.complete("ctsv", "ethnicities", exportId, EPOCH))
                    .isEqualTo(new DiskExportStore.CompletionResult(exportId, "already_completed", false));
        }
    }

    @Test
    void multiPageRetainsLastPageForReplayUntilCompleteThenReleasesIdempotently() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("multi-page");
        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 2, null), producer(EPOCH, 1, 2, 3));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String lastCursor = p1.path("next_cursor").asText();

            // Reading final page must NOT delete batch so lost-response retries can replay lastCursor
            var last1 = store.next(lastCursor, "ctsv", "ethnicities", EPOCH);
            assertThat(last1.path("next_cursor").isNull()).isTrue();
            assertThat(last1.path("items")).hasSize(1);
            assertThat(store.active()).isEqualTo(1);
            assertThat(store.bytes()).isGreaterThan(0L);

            var last2 = store.next(lastCursor, "ctsv", "ethnicities", EPOCH);
            assertThat(last2).isEqualTo(last1);

            // First complete() releases slot/bytes/files
            var completed = store.complete("ctsv", "ethnicities", exportId, EPOCH);
            assertThat(completed).isEqualTo(new DiskExportStore.CompletionResult(exportId, "completed", true));
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
            try (var files = Files.list(root)) {
                assertThat(files.filter(p -> p.getFileName().toString().startsWith("ct-")).count()).isZero();
            }

            // Old cursor is now expired
            assertThatThrownBy(() -> store.next(lastCursor, "ctsv", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(409);
                        assertThat(ex.code).isEqualTo("EXPORT_EXPIRED");
                    });

            // Repeat complete() is idempotent
            var repeat = store.complete("ctsv", "ethnicities", exportId, EPOCH);
            assertThat(repeat).isEqualTo(new DiskExportStore.CompletionResult(exportId, "already_completed", false));
        }
    }

    @Test
    void abandonedMultiPageExportRemainsReadableUntilTtlThenExpiresAndReturns404OnComplete() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("abandoned-ttl");
        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 1, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String lastCursor = p1.path("next_cursor").asText();

            // Consumer reads last page then crashes/restarts without calling complete()
            assertThat(store.next(lastCursor, "ctsv", "ethnicities", EPOCH).path("next_cursor").isNull()).isTrue();
            assertThat(store.active()).isEqualTo(1);

            // At ttl - 1s, last page is STILL readable
            clock.now = clock.now.plus(Duration.ofMinutes(14)).plusSeconds(59);
            assertThat(store.next(lastCursor, "ctsv", "ethnicities", EPOCH).path("items")).hasSize(1);
            assertThat(store.active()).isEqualTo(1);

            // At exact ttl boundary, batch is pruned, files/slot/bytes are freed, and complete() returns 404 (not already_completed)
            clock.now = clock.now.plusSeconds(1);
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
            try (var files = Files.list(root)) {
                assertThat(files.filter(p -> p.getFileName().toString().startsWith("ct-")).count()).isZero();
            }
            assertThatThrownBy(() -> store.next(lastCursor, "ctsv", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(409);
                        assertThat(ex.code).isEqualTo("EXPORT_EXPIRED");
                    });
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });
        }
    }

    @Test
    void completeEnforcesAntiOracleAndEpochChecksWithoutMutatingActiveBatch() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("anti-oracle");
        try (var store = new DiskExportStore(root, clock, 4, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 1, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String cursor = p1.path("next_cursor").asText();

            // Wrong caller -> 404 EXPORT_NOT_FOUND, active batch untouched
            assertThatThrownBy(() -> store.complete("other-caller", "ethnicities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });

            // Wrong resource -> 404 EXPORT_NOT_FOUND, active batch untouched
            assertThatThrownBy(() -> store.complete("ctsv", "nationalities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });

            // Unknown exportId -> identical 404 EXPORT_NOT_FOUND
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", UUID.randomUUID(), EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });

            // Right owner & resource but wrong epoch -> 409 SOURCE_EPOCH_CHANGED, batch STILL alive
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", exportId, OTHER_EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(409);
                        assertThat(ex.code).isEqualTo("SOURCE_EPOCH_CHANGED");
                    });

            assertThat(store.active()).isEqualTo(1);
            assertThat(store.next(cursor, "ctsv", "ethnicities", EPOCH).path("items")).hasSize(1);
            assertThat(store.complete("ctsv", "ethnicities", exportId, EPOCH).released()).isTrue();
            assertThat(store.active()).isZero();
        }
    }

    @Test
    void transientWindowsFileLockDetachesBatchDeletesOtherFileAndRefundsAfterUnlock() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("locked-delete");
        AtomicBoolean lockDataFile = new AtomicBoolean(true);

        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024) {
            @Override
            protected void deleteFile(Path file) throws IOException {
                if (lockDataFile.get() && file.getFileName().toString().endsWith(".data")) {
                    throw new IOException("Simulated Windows sharing violation on .data");
                }
                super.deleteFile(file);
            }
        }) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 1, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String cursor = p1.path("next_cursor").asText();

            // Complete detaches batch immediately, deletes .index, keeps slot/bytes charged in pendingCleanup
            var res = store.complete("ctsv", "ethnicities", exportId, EPOCH);
            assertThat(res).isEqualTo(new DiskExportStore.CompletionResult(exportId, "completed", true));
            assertThat(store.active()).isEqualTo(1);
            assertThat(store.bytes()).isGreaterThan(0L);
            assertThat(store.pendingCleanupCount()).isEqualTo(1);
            assertThat(Files.exists(root.resolve("ct-" + exportId + ".index"))).isFalse();
            assertThat(Files.exists(root.resolve("ct-" + exportId + ".data"))).isTrue();

            // Detached batch can no longer be served via cursor
            assertThatThrownBy(() -> store.next(cursor, "ctsv", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(409);
                        assertThat(ex.code).isEqualTo("EXPORT_EXPIRED");
                    });

            // Once unlocked, janitor / prune finishes deleting .data and refunds slot/bytes to zero
            lockDataFile.set(false);
            assertThat(store.pendingCleanupCount()).isZero();
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
            assertThat(Files.exists(root.resolve("ct-" + exportId + ".data"))).isFalse();
        }
    }

    @Test
    void completedReceiptsRespectMaxTtlOr30MinuteFloorAndCapacityEviction() throws Exception {
        var clock = new MutableClock();
        Path shortRoot = temporary.resolve("receipts-short");
        // Short spool TTL (5m) -> receipt TTL must still be max(5m, 30m) = 30m; capacity = 2
        try (var store = new DiskExportStore(shortRoot, clock, 4, 1_048_576L, Duration.ofMinutes(5), 2)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            UUID id1 = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 1)).path("export_id").asText());
            UUID id2 = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 2)).path("export_id").asText());

            // At 29m59s (> 5m spool TTL, < 30m receipt TTL), receipt is still recognized
            clock.now = clock.now.plus(Duration.ofMinutes(29)).plusSeconds(59);
            assertThat(store.complete("ctsv", "ethnicities", id1, EPOCH).status()).isEqualTo("already_completed");

            // At 30m00s, receipts expire -> 404 EXPORT_NOT_FOUND
            clock.now = clock.now.plusSeconds(1);
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", id1, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", id2, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));

            // Capacity eviction (maxCompletedReceipts = 2): 3rd evicts 1st
            UUID a = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 10)).path("export_id").asText());
            UUID b = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 11)).path("export_id").asText());
            UUID c = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 12)).path("export_id").asText());

            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", a, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));
            assertThat(store.complete("ctsv", "ethnicities", b, EPOCH).status()).isEqualTo("already_completed");
            assertThat(store.complete("ctsv", "ethnicities", c, EPOCH).status()).isEqualTo("already_completed");
        }

        // Long spool TTL (45m > 30m) -> receipt TTL must be max(45m, 30m) = 45m
        var longClock = new MutableClock();
        Path longRoot = temporary.resolve("receipts-long");
        try (var store = new DiskExportStore(longRoot, longClock, 4, 1_048_576L, Duration.ofMinutes(45), 64)) {
            var r = resource("ethnicities", "/api/dao-tao/dan-toc");
            UUID id = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 1)).path("export_id").asText());
            longClock.now = longClock.now.plus(Duration.ofMinutes(44)).plusSeconds(59);
            assertThat(store.complete("ctsv", "ethnicities", id, EPOCH).status()).isEqualTo("already_completed");
            longClock.now = longClock.now.plusSeconds(1);
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", id, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));
        }
    }

    @Test
    void ctProviderPropertiesSpoolUsesContractDefaultsAndRejectsInvalidBounds() {
        var props = new CtProviderProperties(EPOCH, temporary, Map.of("ctsv", "k1"), Map.of("ctsv", Set.of("ethnicities")), null);
        assertThat(props.spool().maxSlots()).isEqualTo(8);
        assertThat(props.spool().maxBytes()).isEqualTo(536_870_912L);
        assertThat(props.spool().ttl()).isEqualTo(Duration.ofMinutes(15));
        assertThat(props.spool().maxCompletedReceipts()).isEqualTo(1024);

        var partial = new CtProviderProperties.Spool(4, null, null, null);
        assertThat(partial.maxSlots()).isEqualTo(4);
        assertThat(partial.maxBytes()).isEqualTo(536_870_912L);
        assertThat(partial.ttl()).isEqualTo(Duration.ofMinutes(15));
        assertThat(partial.maxCompletedReceipts()).isEqualTo(1024);

        assertThatThrownBy(() -> new CtProviderProperties.Spool(0, null, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CtProviderProperties.Spool(null, 1_048_575L, null, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CtProviderProperties.Spool(null, null, Duration.ZERO, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CtProviderProperties.Spool(null, null, Duration.ofSeconds(-1), null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CtProviderProperties.Spool(null, null, null, 63)).isInstanceOf(IllegalArgumentException.class);
    }
}
