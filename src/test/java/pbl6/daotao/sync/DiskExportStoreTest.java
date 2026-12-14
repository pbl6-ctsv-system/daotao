package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unified unit tests for {@link DiskExportStore} spooling, quota/byte accounting,
 * lock/failure cleanup, TTL expiry, completion handshake, receipts, and {@link CtProviderProperties}.
 */
class DiskExportStoreTest {

    @TempDir
    Path temporary;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("11111111-aaaa-4444-bbbb-111111111111");
    private static final UUID OTHER_EPOCH = UUID.fromString("22222222-bbbb-4444-cccc-222222222222");

    static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-11T00:00:00Z");

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static CtCatalog.Resource resource(long bytes, long rows) {
        return new CtCatalog.Resource("ethnicities", "/api/dao-tao/dan-toc", "DanToc", "DanTocID", "bigint",
                new CtCatalog.Resource.Profile(3, 500, rows, bytes, 30));
    }

    private static CtCatalog.Resource defaultResource() {
        return resource(8_388_608L, 10_000L);
    }

    private static JsonNode row(long id) {
        var n = JSON.createObjectNode().put("source_id", Long.toString(id)).put("operation", "upsert");
        n.putNull("change_version");
        n.set("data", JSON.createObjectNode().put("code", "DT" + id).put("name", "Tiếng Việt 😀 " + id));
        return n;
    }

    private static DiskExportStore.Producer producer(UUID epoch, long... ids) {
        return (meta, sink) -> {
            meta.accept(new CtCatalog.Metadata("full", epoch, UUID.randomUUID(), null, "55", "2026-12-11T00:00:00Z"));
            for (long id : ids) {
                sink.accept(row(id));
            }
        };
    }

    private static DiskExportStore.Producer producer(long... ids) {
        return producer(EPOCH, ids);
    }

    @Test
    void unitsUseTheSameSpoolAndCallerScopedReplayAsOtherResources() throws Exception {
        var resource = new CtCatalog().resource("units");
        var data = SyncContractAndCatalogTest.fixture("units");
        try (var store = new DiskExportStore(temporary.resolve("units"), new MutableClock())) {
            var first = store.create(resource, "ctsv", new CtRequest(null, null, 1, null), (meta, sink) -> {
                meta.accept(new CtCatalog.Metadata("full", EPOCH, UUID.randomUUID(), null, "55", "2026-11-12T00:00:00Z"));
                for (long id : new long[]{1, 2}) {
                    var item = (ObjectNode) row(id);
                    item.set("data", data);
                    sink.accept(item);
                }
            });
            var cursor = first.path("next_cursor").asText();
            assertThat(store.active()).isOne();
            assertThatThrownBy(() -> store.next(cursor, "ctsv", "ethnicities", EPOCH)).isInstanceOf(CtApiException.class);
            assertThatThrownBy(() -> store.next(cursor, "other", "units", EPOCH)).isInstanceOf(CtApiException.class);
            var last = store.next(cursor, "ctsv", "units", EPOCH);
            assertThat(last.path("items").get(0).path("source_id").asText()).isEqualTo("2");
            assertThat(store.next(cursor, "ctsv", "units", EPOCH)).isEqualTo(last);
        }
    }

    @Test
    void indexedPagesReplayNumericallyAndExpireAtAbsoluteBoundary() throws Exception {
        var clock = new MutableClock();
        var r = defaultResource();
        var req = new CtRequest(null, null, 3, null);
        try (var store = new DiskExportStore(temporary.resolve("private"), clock)) {
            var p1 = store.create(r, "ctsv", req, producer(2, 10, 11, 20, 21, 30, 100));
            String cursor = p1.path("next_cursor").asText();
            assertThat(p1.path("items").size()).isEqualTo(3);
            assertThat(p1.path("items").get(1).path("source_id").asText()).isEqualTo("10");
            var p2 = store.next(cursor, "ctsv", "ethnicities", EPOCH);
            assertThat(store.next(cursor, "ctsv", "ethnicities", EPOCH)).isEqualTo(p2);
            assertThat(store.next(p2.path("next_cursor").asText(), "ctsv", "ethnicities", EPOCH).path("items").size()).isEqualTo(1);
            assertThatThrownBy(() -> store.next(cursor, "other", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.status).isEqualTo(400));
            clock.now = clock.now.plusSeconds(899);
            store.next(cursor, "ctsv", "ethnicities", EPOCH);
            clock.now = clock.now.plusSeconds(1);
            assertThatThrownBy(() -> store.next(cursor, "ctsv", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.code).isEqualTo("EXPORT_EXPIRED"));
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
        }
    }

    @Test
    void exactWireBytesIncludingEveryEnvelopeAndCursorAreCharged() throws Exception {
        var clock = new MutableClock();
        long exact;
        try (var s = new DiskExportStore(temporary.resolve("measure"), clock)) {
            var a = s.create(resource(100_000, 10), "ctsv", new CtRequest(null, null, 2, null), producer(2, 10, 11));
            var b = s.next(a.path("next_cursor").asText(), "ctsv", "ethnicities", EPOCH);
            exact = JSON.writeValueAsBytes(a).length + JSON.writeValueAsBytes(b).length;
            assertThat(s.bytes()).isEqualTo(exact);
        }
        try (var s = new DiskExportStore(temporary.resolve("exact"), clock)) {
            s.create(resource(exact, 10), "ctsv", new CtRequest(null, null, 2, null), producer(2, 10, 11));
            assertThat(s.bytes()).isEqualTo(exact);
        }
        try (var s = new DiskExportStore(temporary.resolve("one-less"), clock)) {
            assertThatThrownBy(() -> s.create(resource(exact - 1, 10), "ctsv", new CtRequest(null, null, 2, null), producer(2, 10, 11)))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.code).isEqualTo("EXPORT_LIMIT_EXCEEDED"));
            assertThat(s.active()).isZero();
            assertThat(s.bytes()).isZero();
        }
    }

    @Test
    void rowLimitAndGlobalBudgetFailuresNeverPublishPartialBatch() throws Exception {
        var clock = new MutableClock();
        try (var s = new DiskExportStore(temporary.resolve("rows"), clock)) {
            assertThatThrownBy(() -> s.create(resource(100_000, 1), "ctsv", new CtRequest(null, null, 3, null), producer(2, 10)))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.code).isEqualTo("EXPORT_LIMIT_EXCEEDED"));
            assertThat(s.active()).isZero();
        }
        try (var s = new DiskExportStore(temporary.resolve("budget"), clock, 2, 100, Duration.ofMinutes(15))) {
            assertThatThrownBy(() -> s.create(resource(100_000, 10), "ctsv", new CtRequest(null, null, 3, null), producer(2, 10)))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.code).isEqualTo("EXPORT_CAPACITY_EXCEEDED"));
            assertThat(s.bytes()).isZero();
            assertThat(s.active()).isZero();
        }
    }

    @Test
    void thirdExportIsRefusedWithoutEvictingLiveBatch() throws Exception {
        try (var s = new DiskExportStore(temporary.resolve("slots"), new MutableClock())) {
            var r = resource(100_000, 10);
            var q = new CtRequest(null, null, 1, null);
            var first = s.create(r, "ctsv", q, producer(2, 10));
            s.create(r, "ctsv", q, producer(2, 10));
            assertThatThrownBy(() -> s.create(r, "ctsv", q, producer(2, 10)))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.code).isEqualTo("EXPORT_CAPACITY_EXCEEDED"));
            assertThat(s.active()).isEqualTo(2);
            s.next(first.path("next_cursor").asText(), "ctsv", "ethnicities", EPOCH);
        }
    }

    @Test
    void failedReaderOrCommitLeavesNoManifestAndRestartExpiresOldCursor() throws Exception {
        Path root = temporary.resolve("restart");
        String token;
        try (var s = new DiskExportStore(root, new MutableClock())) {
            var r = resource(100_000, 10);
            var q = new CtRequest(null, null, 1, null);
            assertThatThrownBy(() -> s.create(r, "ctsv", q, (m, out) -> {
                producer(2).read(m, out);
                throw new CtApiException(503, "SOURCE_UNAVAILABLE");
            })).isInstanceOf(CtApiException.class);
            assertThat(s.active()).isZero();
            assertThat(s.bytes()).isZero();
            token = s.create(r, "ctsv", q, producer(2, 10)).path("next_cursor").asText();
        }
        try (var s = new DiskExportStore(root, new MutableClock())) {
            assertThatThrownBy(() -> s.next(token, "ctsv", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.status).isEqualTo(409));
        }
    }

    @Test
    void limitsAreResourceSpecificAndLegacyShapeIsRejected() throws Exception {
        var catalog = new CtCatalog();
        assertThat(CtRequest.parse(Map.of(), false, catalog.resource("students").profile()).limit()).isEqualTo(500);
        assertThat(CtRequest.parse(Map.of(), false, catalog.resource("academic-results").profile()).limit()).isEqualTo(1000);
        assertThatThrownBy(() -> CtRequest.parse(Map.of("limit", new String[]{"501"}), false, catalog.resource("ethnicities").profile()))
                .isInstanceOf(CtApiException.class);
        assertThatThrownBy(() -> CtRequest.parse(Map.of("cursor", new String[]{"x"}, "limit", new String[]{"1"}), false, catalog.resource("students").profile()))
                .isInstanceOf(CtApiException.class);
        var old = JSON.createObjectNode().put("mode", "full").put("source_epoch", EPOCH.toString())
                .put("export_id", UUID.randomUUID().toString()).put("as_of", "2026-11-12T00:00:00Z");
        old.set("items", JSON.createArrayNode());
        old.putNull("next_cursor");
        assertThatThrownBy(() -> new CtSchema("ethnicities").validate(old)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void secondStoreCannotOwnDirectoryOrLeaveAnOpenHandle() throws Exception {
        Path root = temporary.resolve("exclusive");
        try (var first = new DiskExportStore(root, new MutableClock())) {
            var opened = new AtomicReference<FileChannel>();
            assertThatThrownBy(() -> new DiskExportStore(root, new MutableClock()) {
                @Override
                protected FileChannel openLockChannel(Path path) throws IOException {
                    var channel = super.openLockChannel(path);
                    opened.set(channel);
                    return channel;
                }
            }).isInstanceOf(RuntimeException.class);
            assertThat(opened.get().isOpen()).as("Failed constructor must close its own channel").isFalse();
            first.create(resource(100_000, 10), "ctsv", new CtRequest(null, null, 1, null), producer(2, 10));
        }
        Files.delete(root.resolve(".lock"));
    }

    @Test
    void injectedDiskFailureCleansPartialFilesAndIdleTtlIsCleanedWithoutRequests() throws Exception {
        Path failed = temporary.resolve("io-fault");
        try (var s = new DiskExportStore(failed, new MutableClock()) {
            @Override
            protected void afterRecordStored() throws IOException {
                throw new FileSystemException("synthetic-spool", null, "injected disk quota fault");
            }
        }) {
            assertThatThrownBy(() -> s.create(resource(100_000, 10), "ctsv", new CtRequest(null, null, 1, null), producer(2, 10)))
                    .isInstanceOfSatisfying(CtApiException.class, x -> assertThat(x.code).isEqualTo("SOURCE_UNAVAILABLE"));
            assertThat(s.active()).isZero();
            assertThat(s.bytes()).isZero();
            try (var files = Files.list(failed)) {
                assertThat(files.filter(p -> p.getFileName().toString().startsWith("ct-")).count()).isZero();
            }
        }
        Path idle = temporary.resolve("idle");
        try (var s = new DiskExportStore(idle, Clock.systemUTC(), 2, 100_000, Duration.ofMillis(200))) {
            s.create(resource(100_000, 10), "ctsv", new CtRequest(null, null, 1, null), producer(2, 10));
            long deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos();
            boolean cleaned = false;
            while (System.nanoTime() < deadline) {
                try (var files = Files.list(idle)) {
                    cleaned = files.noneMatch(p -> p.getFileName().toString().startsWith("ct-"));
                }
                if (cleaned) {
                    break;
                }
                Thread.sleep(100);
            }
            assertThat(cleaned).as("janitor cleans idle TTL without HTTP/active()/bytes() polling").isTrue();
            assertThat(s.active()).isZero();
        }
    }

    @Test
    void singlePageAndExactLimitExportsReleaseImmediatelyAndRecordIdempotentReceipt() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("single-page");
        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = defaultResource();
            for (int limit : new int[]{3, 2}) {
                var page = store.create(r, "ctsv", new CtRequest(null, null, limit, null), producer(EPOCH, 1, 2));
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
                if (limit == 3) {
                    assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", exportId, OTHER_EPOCH))
                            .isInstanceOfSatisfying(CtApiException.class, ex -> {
                                assertThat(ex.status).isEqualTo(409);
                                assertThat(ex.code).isEqualTo("SOURCE_EPOCH_CHANGED");
                            });
                    assertThatThrownBy(() -> store.complete("other", "ethnicities", exportId, EPOCH))
                            .isInstanceOfSatisfying(CtApiException.class, ex -> {
                                assertThat(ex.status).isEqualTo(404);
                                assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                            });
                    assertThatThrownBy(() -> store.complete("ctsv", "nationalities", exportId, EPOCH))
                            .isInstanceOfSatisfying(CtApiException.class, ex -> {
                                assertThat(ex.status).isEqualTo(404);
                                assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                            });
                }
            }
        }
    }

    @Test
    void multiPageRetainsLastPageForReplayUntilCompleteThenReleasesIdempotently() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("multi-page");
        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = defaultResource();
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 2, null), producer(EPOCH, 1, 2, 3));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String lastCursor = p1.path("next_cursor").asText();

            var last1 = store.next(lastCursor, "ctsv", "ethnicities", EPOCH);
            assertThat(last1.path("next_cursor").isNull()).isTrue();
            assertThat(last1.path("items")).hasSize(1);
            assertThat(store.active()).isEqualTo(1);
            assertThat(store.bytes()).isGreaterThan(0L);
            assertThat(store.next(lastCursor, "ctsv", "ethnicities", EPOCH)).isEqualTo(last1);

            assertThat(store.complete("ctsv", "ethnicities", exportId, EPOCH))
                    .isEqualTo(new DiskExportStore.CompletionResult(exportId, "completed", true));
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
            assertThat(store.complete("ctsv", "ethnicities", exportId, EPOCH))
                    .isEqualTo(new DiskExportStore.CompletionResult(exportId, "already_completed", false));
        }
    }

    @Test
    void abandonedMultiPageExportRemainsReadableUntilTtlThenExpiresAndReturns404OnComplete() throws Exception {
        var clock = new MutableClock();
        Path root = temporary.resolve("abandoned-ttl");
        try (var store = new DiskExportStore(root, clock, 2, 1_048_576L, Duration.ofMinutes(15), 1024)) {
            var r = defaultResource();
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 1, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String lastCursor = p1.path("next_cursor").asText();

            assertThat(store.next(lastCursor, "ctsv", "ethnicities", EPOCH).path("next_cursor").isNull()).isTrue();
            assertThat(store.active()).isEqualTo(1);

            clock.now = clock.now.plus(Duration.ofMinutes(14)).plusSeconds(59);
            assertThat(store.next(lastCursor, "ctsv", "ethnicities", EPOCH).path("items")).hasSize(1);
            assertThat(store.active()).isEqualTo(1);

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
            var r = defaultResource();
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 1, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String cursor = p1.path("next_cursor").asText();

            assertThatThrownBy(() -> store.complete("other-caller", "ethnicities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });
            assertThatThrownBy(() -> store.complete("ctsv", "nationalities", exportId, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", UUID.randomUUID(), EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(404);
                        assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND");
                    });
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
            var r = defaultResource();
            var p1 = store.create(r, "ctsv", new CtRequest(null, null, 1, null), producer(EPOCH, 1, 2));
            UUID exportId = UUID.fromString(p1.path("export_id").asText());
            String cursor = p1.path("next_cursor").asText();

            var res = store.complete("ctsv", "ethnicities", exportId, EPOCH);
            assertThat(res).isEqualTo(new DiskExportStore.CompletionResult(exportId, "completed", true));
            assertThat(store.active()).isEqualTo(1);
            assertThat(store.bytes()).isGreaterThan(0L);
            assertThat(store.pendingCleanupCount()).isEqualTo(1);
            assertThat(Files.exists(root.resolve("ct-" + exportId + ".index"))).isFalse();
            assertThat(Files.exists(root.resolve("ct-" + exportId + ".data"))).isTrue();

            assertThatThrownBy(() -> store.next(cursor, "ctsv", "ethnicities", EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> {
                        assertThat(ex.status).isEqualTo(409);
                        assertThat(ex.code).isEqualTo("EXPORT_EXPIRED");
                    });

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
        try (var store = new DiskExportStore(shortRoot, clock, 4, 1_048_576L, Duration.ofMinutes(5), 2)) {
            var r = defaultResource();
            UUID id1 = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 1)).path("export_id").asText());
            UUID id2 = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 2)).path("export_id").asText());

            clock.now = clock.now.plus(Duration.ofMinutes(29)).plusSeconds(59);
            assertThat(store.complete("ctsv", "ethnicities", id1, EPOCH).status()).isEqualTo("already_completed");

            clock.now = clock.now.plusSeconds(1);
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", id1, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));
            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", id2, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));

            UUID a = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 10)).path("export_id").asText());
            UUID b = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 11)).path("export_id").asText());
            UUID c = UUID.fromString(store.create(r, "ctsv", new CtRequest(null, null, 3, null), producer(EPOCH, 12)).path("export_id").asText());

            assertThatThrownBy(() -> store.complete("ctsv", "ethnicities", a, EPOCH))
                    .isInstanceOfSatisfying(CtApiException.class, ex -> assertThat(ex.code).isEqualTo("EXPORT_NOT_FOUND"));
            assertThat(store.complete("ctsv", "ethnicities", b, EPOCH).status()).isEqualTo("already_completed");
            assertThat(store.complete("ctsv", "ethnicities", c, EPOCH).status()).isEqualTo("already_completed");
        }

        var longClock = new MutableClock();
        Path longRoot = temporary.resolve("receipts-long");
        try (var store = new DiskExportStore(longRoot, longClock, 4, 1_048_576L, Duration.ofMinutes(45), 64)) {
            var r = defaultResource();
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
