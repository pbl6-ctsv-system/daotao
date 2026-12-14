package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Unified SQL Server Change Tracking snapshot & delta reader ITs across bigint ({@code ethnicities},
 * {@code units}) and int ({@code room-usage}) primary-key tables on guarded {@code sis_sync_test}.
 */
class CtSnapshotAndDeltaReaderIT {

    @TempDir
    Path directory;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID EPOCH = UUID.fromString("22222222-aaaa-4444-bbbb-222222222222");

    private static CtCatalog.Binding ethnicitiesBinding() {
        return new CtCatalog.Binding(new CtCatalog().resource("ethnicities"),
                r -> JSON.createObjectNode().put("code", r.getString("MaDanToc")).put("name", r.getString("TenDanToc")));
    }

    @BeforeAll
    static void setup() throws Exception {
        SyncSourceTestDatabase.prepareCleanLatestSchema();
        try (var c = SyncSourceTestDatabase.open()) {
            CtSnapshotReader.verifyKey(c, ethnicitiesBinding().resource());
            assertThat(SyncSourceTestDatabase.scalarLong(c,
                    "SELECT COUNT(*) FROM sys.change_tracking_tables WHERE object_id=OBJECT_ID(N'dbo.DanToc')"))
                    .as("Change Tracking enabled on DanToc").isOne();
        }
    }

    @BeforeEach
    void reset() throws Exception {
        try (var c = SyncSourceTestDatabase.open(); var s = c.createStatement()) {
            SyncSourceTestDatabase.guard(c);
            s.execute("DELETE dbo.DanToc");
            s.execute("DELETE dbo.LichSuDungPhong");
        }
    }

    private static long insertEthnicity(Connection c, String suffix) throws Exception {
        try (var s = c.prepareStatement(
                "INSERT dbo.DanToc(MaDanToc,TenDanToc) VALUES(?,N'Dân tộc giả lập');SELECT CAST(SCOPE_IDENTITY() AS bigint)")) {
            s.setString(1, "P02-" + UUID.randomUUID() + "-" + suffix);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static long insertRoomUsage(Connection c) throws Exception {
        try (var s = c.prepareStatement(
                "INSERT dbo.LichSuDungPhong(MalopHP) VALUES(?);SELECT CONVERT(bigint,SCOPE_IDENTITY())")) {
            s.setString(1, "P02-LATE-" + UUID.randomUUID());
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static Set<String> collectIds(DiskExportStore store, JsonNode page, String resource, UUID epoch) {
        var ids = new HashSet<String>();
        while (true) {
            page.path("items").forEach(i -> ids.add(i.path("source_id").asText()));
            if (page.path("next_cursor").isNull()) {
                return ids;
            }
            page = store.next(page.path("next_cursor").asText(), "ctsv", resource, epoch);
        }
    }

    private static CtRequest full(int limit) {
        return new CtRequest(null, null, limit, null);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unitsSnapshotKeepsPreUpdateValuesUntilTheFollowingDelta(boolean incremental) throws Exception {
        var units = SisResourceMapper.binding("units");
        var ds = SyncSourceTestDatabase.dataSource();
        try (var writer = SyncSourceTestDatabase.open(); var sql = writer.createStatement()) {
            sql.executeUpdate("DELETE dbo.DonVi WHERE MaDV=N'SNAP'");
            sql.executeUpdate("INSERT dbo.DonVi(MaDV, LuuTru, dang_hoat_dong) VALUES (N'SNAP', N'initial', 1)");
            CtRequest req;
            if (incremental) {
                var baseUpper = new AtomicLong();
                new CtSnapshotReader(ds, EPOCH, Clock.systemUTC()).read(units, full(10),
                        meta -> baseUpper.set(Long.parseLong(meta.toVersion())), ignored -> {});
                sql.executeUpdate("UPDATE dbo.DonVi SET LuuTru=N'before', dang_hoat_dong=1 WHERE MaDV=N'SNAP'");
                req = new CtRequest(baseUpper.get(), EPOCH, 10, null);
            } else {
                sql.executeUpdate("UPDATE dbo.DonVi SET LuuTru=N'before', dang_hoat_dong=1 WHERE MaDV=N'SNAP'");
                req = full(10);
            }
            var reader = new CtSnapshotReader(ds, EPOCH, Clock.systemUTC()) {
                @Override
                protected void afterUpperVersionCaptured(long upper) throws SQLException {
                    sql.executeUpdate("UPDATE dbo.DonVi SET LuuTru=N'after', dang_hoat_dong=0 WHERE MaDV=N'SNAP'");
                }
            };
            var seen = new ArrayList<JsonNode>();
            var upper = new AtomicLong();
            reader.read(units, req, meta -> {
                assertThat(meta.mode()).isEqualTo(incremental ? "incremental" : "full");
                upper.set(Long.parseLong(meta.toVersion()));
            }, seen::add);
            assertThat(seen).hasSize(1);
            assertThat(seen.getFirst().at("/data/archive_status").textValue()).isEqualTo("before");
            assertThat(seen.getFirst().at("/data/is_active").booleanValue()).isTrue();
            seen.clear();
            new CtSnapshotReader(ds, EPOCH, Clock.systemUTC()).read(units, new CtRequest(upper.get(), EPOCH, 10, null),
                    meta -> assertThat(meta.mode()).isEqualTo("incremental"), seen::add);
            assertThat(seen).hasSize(1);
            assertThat(seen.getFirst().at("/data/archive_status").textValue()).isEqualTo("after");
            assertThat(seen.getFirst().at("/data/is_active").booleanValue()).isFalse();
        }
    }

    @Test
    void snapshotUpperCoversLateCommitForBigintAndIntKeyTablesWithoutLosingOrLeakingRow() throws Exception {
        // Bigint key (ethnicities)
        var upper = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var captured = new AtomicLong();
        var executor = Executors.newSingleThreadExecutor();
        try (var writer = SyncSourceTestDatabase.open();
                var store = new DiskExportStore(directory.resolve("late-bigint"), Clock.systemUTC())) {
            writer.setAutoCommit(false);
            long id = insertEthnicity(writer, "LATE");
            var reader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC()) {
                @Override
                protected void afterUpperVersionCaptured(long u) throws Exception {
                    captured.set(u);
                    upper.countDown();
                    if (!proceed.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Barrier expired");
                    }
                }
            };
            var result = executor.submit(() -> store.create(ethnicitiesBinding().resource(), "ctsv", full(500),
                    (m, s) -> reader.read(ethnicitiesBinding(), full(500), m, s)));
            assertThat(upper.await(10, TimeUnit.SECONDS)).isTrue();
            writer.commit();
            proceed.countDown();
            JsonNode first = result.get(15, TimeUnit.SECONDS);
            assertThat(first.path("items").size()).isZero();
            var delta = new CtRequest(captured.get(), EPOCH, 500, null);
            var normal = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC());
            JsonNode next = store.create(ethnicitiesBinding().resource(), "ctsv", delta,
                    (m, s) -> normal.read(ethnicitiesBinding(), delta, m, s));
            assertThat(next.path("items").size()).isEqualTo(1);
            assertThat(next.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(id));
            assertThat(CtSchema.number(next.path("items").get(0).path("change_version"))).isGreaterThan(captured.get());
        } finally {
            proceed.countDown();
            executor.shutdownNow();
        }

        // Int key (room-usage leaf table)
        var leafEpoch = UUID.randomUUID();
        var leafBinding = SisResourceMapper.binding("room-usage");
        var ready = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var leafUpper = new AtomicLong();
        var leafPool = Executors.newSingleThreadExecutor();
        try (var writer = SyncSourceTestDatabase.open();
                var spool = new DiskExportStore(directory.resolve("late-int"), Clock.systemUTC())) {
            writer.setAutoCommit(false);
            long id = insertRoomUsage(writer);
            var req = full(2000);
            var reader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), leafEpoch, Clock.systemUTC()) {
                @Override
                protected void afterUpperVersionCaptured(long u) throws Exception {
                    leafUpper.set(u);
                    ready.countDown();
                    if (!go.await(10, TimeUnit.SECONDS)) {
                        throw new SQLException("Barrier expired");
                    }
                }
            };
            var pending = leafPool.submit(() -> spool.create(leafBinding.resource(), "ctsv", req,
                    (m, sink) -> reader.read(leafBinding, req, m, sink)));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            writer.commit();
            go.countDown();
            var page = pending.get(20, TimeUnit.SECONDS);
            assertThat(collectIds(spool, page, "room-usage", leafEpoch)).doesNotContain(Long.toString(id));
            var delta = new CtRequest(leafUpper.get(), leafEpoch, 2000, null);
            var normal = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), leafEpoch, Clock.systemUTC());
            var changed = spool.create(leafBinding.resource(), "ctsv", delta,
                    (m, sink) -> normal.read(leafBinding, delta, m, sink));
            assertThat(collectIds(spool, changed, "room-usage", leafEpoch)).contains(Long.toString(id));
            assertThat(CtSchema.number(changed.path("to_version"))).isGreaterThan(leafUpper.get());
        } finally {
            go.countDown();
            leafPool.shutdownNow();
        }
    }

    @Test
    void materializedExportSurvivesSourceUpdateDeleteAndDeltaKeepsTombstone() throws Exception {
        long a;
        long b;
        try (var c = SyncSourceTestDatabase.open()) {
            a = insertEthnicity(c, "A");
            b = insertEthnicity(c, "B");
        }
        var reader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(directory.resolve("stable"), Clock.systemUTC())) {
            var page = store.create(ethnicitiesBinding().resource(), "ctsv", full(1),
                    (m, s) -> reader.read(ethnicitiesBinding(), full(1), m, s));
            long u = CtSchema.number(page.path("to_version"));
            try (var c = SyncSourceTestDatabase.open(); var s = c.createStatement()) {
                s.execute("UPDATE dbo.DanToc SET TenDanToc=N'Changed' WHERE DanTocID=" + a
                        + ";DELETE dbo.DanToc WHERE DanTocID=" + b);
            }
            var second = store.next(page.path("next_cursor").asText(), "ctsv", "ethnicities", EPOCH);
            assertThat(second.path("items").get(0).path("source_id").asText()).isEqualTo(Long.toString(b));
            assertThat(second.path("items").get(0).path("data").path("name").asText()).isEqualTo("Dân tộc giả lập");
            var request = new CtRequest(u, EPOCH, 500, null);
            var delta = store.create(ethnicitiesBinding().resource(), "ctsv", request,
                    (m, s) -> reader.read(ethnicitiesBinding(), request, m, s));
            assertThat(delta.path("items").size()).isEqualTo(2);
            assertThat(delta.path("items").get(1).path("operation").asText()).isEqualTo("delete");
            assertThat(delta.path("items").get(1).path("data").isNull()).isTrue();
        }
    }

    @Test
    void sourceRollbackAndReadFailureNeverCreateFalseRowsOrManifest() throws Exception {
        long rolledBackLeafId;
        try (var c = SyncSourceTestDatabase.open()) {
            c.setAutoCommit(false);
            insertEthnicity(c, "ROLLBACK");
            rolledBackLeafId = insertRoomUsage(c);
            c.rollback();
        }
        var normal = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC());
        try (var store = new DiskExportStore(directory.resolve("failure"), Clock.systemUTC())) {
            var empty = store.create(ethnicitiesBinding().resource(), "ctsv", full(500),
                    (m, s) -> normal.read(ethnicitiesBinding(), full(500), m, s));
            assertThat(empty.path("items").isEmpty()).isTrue();
            assertThat(CtSchema.number(empty.path("to_version"))).isGreaterThanOrEqualTo(0);
            assertThat(store.active()).isZero();

            var leafBinding = SisResourceMapper.binding("room-usage");
            var leafPage = store.create(leafBinding.resource(), "ctsv", full(2000),
                    (m, s) -> normal.read(leafBinding, full(2000), m, s));
            assertThat(collectIds(store, leafPage, "room-usage", EPOCH))
                    .doesNotContain(Long.toString(rolledBackLeafId));

            try (var c = SyncSourceTestDatabase.open()) {
                insertEthnicity(c, "KEEP-1");
                insertEthnicity(c, "KEEP-2");
            }
            store.create(ethnicitiesBinding().resource(), "ctsv", full(1),
                    (m, s) -> normal.read(ethnicitiesBinding(), full(1), m, s));
            var broken = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC()) {
                @Override
                protected void afterRowRead() throws Exception {
                    throw new SQLException("Injected reader failure");
                }
            };
            long before = store.bytes();
            assertThatThrownBy(() -> store.create(ethnicitiesBinding().resource(), "ctsv", full(500),
                    (m, s) -> broken.read(ethnicitiesBinding(), full(500), m, s)))
                    .isInstanceOfSatisfying(CtApiException.class, e -> assertThat(e.code).isEqualTo("SOURCE_UNAVAILABLE"));
            assertThat(store.active()).isEqualTo(1);
            assertThat(store.bytes()).isEqualTo(before);
        }
    }

    @Test
    void wrongKeyBindingIsSourceNotReadyInsteadOfAnEmptyExport() throws Exception {
        var normal = ethnicitiesBinding().resource();
        var wrong = new CtCatalog.Resource(normal.resource(), normal.url(), normal.table(), "ID", normal.sqlKeyType(), normal.profile());
        var b = new CtCatalog.Binding(wrong, ethnicitiesBinding().mapper());
        try (var store = new DiskExportStore(directory.resolve("bad-key"), Clock.systemUTC())) {
            var reader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC());
            assertThatThrownBy(() -> store.create(wrong, "ctsv", full(500), (m, out) -> reader.read(b, full(500), m, out)))
                    .isInstanceOfSatisfying(CtApiException.class, e -> assertThat(e.code).isEqualTo("SYNC_NOT_READY"));
            assertThat(store.active()).isZero();
        }
    }

    @Test
    void oneSecondTestDeadlineCancelsRealSqlReadAndRemovesPartialSpool() throws Exception {
        try (var c = SyncSourceTestDatabase.open()) {
            insertEthnicity(c, "TIMEOUT-1");
            insertEthnicity(c, "TIMEOUT-2");
            insertEthnicity(c, "TIMEOUT-3");
        }
        var normal = ethnicitiesBinding().resource();
        var r = new CtCatalog.Resource(normal.resource(), normal.url(), normal.table(), normal.primaryKey(),
                normal.sqlKeyType(), new CtCatalog.Resource.Profile(100, 500, 10_000, 8_388_608, 1));
        var b = new CtCatalog.Binding(r, ethnicitiesBinding().mapper());
        var rowsRead = new AtomicInteger();
        var reader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC()) {
            @Override
            protected void afterRowRead() throws Exception {
                rowsRead.incrementAndGet();
                Thread.sleep(450);
            }
        };
        try (var store = new DiskExportStore(directory.resolve("deadline"), Clock.systemUTC())) {
            long start = System.nanoTime();
            assertThatThrownBy(() -> store.create(r, "ctsv", full(500), (m, out) -> reader.read(b, full(500), m, out)))
                    .isInstanceOfSatisfying(CtApiException.class, e -> assertThat(e.code).isEqualTo("SOURCE_UNAVAILABLE"));
            assertThat(rowsRead.get()).isBetween(2, 3);
            assertThat(Duration.ofNanos(System.nanoTime() - start).toMillis()).isBetween(1000L, 10_000L);
            assertThat(store.active()).isZero();
            assertThat(store.bytes()).isZero();
        }
    }

    @Test
    void concurrentInFlightBuildersReserveSlotsAndRejectThirdWithCapacityExceeded() throws Exception {
        try (var c = SyncSourceTestDatabase.open()) {
            insertEthnicity(c, "SLOT-1");
            insertEthnicity(c, "SLOT-2");
        }
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try (var store = new DiskExportStore(directory.resolve("inflight"), Clock.systemUTC())) {
            var slowReader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC()) {
                @Override
                protected void afterUpperVersionCaptured(long upper) throws Exception {
                    entered.countDown();
                    if (!release.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Barrier expired");
                    }
                }
            };
            var f1 = pool.submit(() -> store.create(ethnicitiesBinding().resource(), "ctsv", full(1),
                    (m, out) -> slowReader.read(ethnicitiesBinding(), full(1), m, out)));
            var f2 = pool.submit(() -> store.create(ethnicitiesBinding().resource(), "ctsv", full(1),
                    (m, out) -> slowReader.read(ethnicitiesBinding(), full(1), m, out)));
            assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
            var fastReader = new CtSnapshotReader(SyncSourceTestDatabase.dataSource(), EPOCH, Clock.systemUTC());
            assertThatThrownBy(() -> store.create(ethnicitiesBinding().resource(), "ctsv", full(1),
                    (m, out) -> fastReader.read(ethnicitiesBinding(), full(1), m, out)))
                    .isInstanceOfSatisfying(CtApiException.class, e -> {
                        assertThat(e.status).isEqualTo(503);
                        assertThat(e.code).isEqualTo("EXPORT_CAPACITY_EXCEEDED");
                    });
            release.countDown();
            assertThat(f1.get(15, TimeUnit.SECONDS).path("next_cursor").isTextual()).isTrue();
            assertThat(f2.get(15, TimeUnit.SECONDS).path("next_cursor").isTextual()).isTrue();
            assertThat(store.active()).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
