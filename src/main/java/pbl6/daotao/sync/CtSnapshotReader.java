package pbl6.daotao.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.sql.DataSource;

/** Captures upper Change Tracking version before streaming inside one SQL Server SNAPSHOT transaction. */
public class CtSnapshotReader {

    private static final int TRANSACTION_SNAPSHOT = 4096;
    private static final Set<Integer> SCHEMA_NOT_READY_ERRORS = Set.of(207, 208, 229, 3952, 22105);
    private static final ScheduledExecutorService DEADLINE_TIMER = createDeadlineTimer();

    private static ScheduledExecutorService createDeadlineTimer() {
        var nextId = new AtomicInteger(1);
        var executor = new ScheduledThreadPoolExecutor(2, runnable -> {
            Thread thread = new Thread(runnable, "ct26-read-deadline-" + nextId.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private final DataSource source;
    private final UUID epoch;
    private final Clock clock;

    public CtSnapshotReader(DataSource source, UUID epoch, Clock clock) {
        this.source = source;
        this.epoch = Objects.requireNonNull(epoch);
        this.clock = clock;
    }

    /** Verifies the pinned single-column primary key before export. Flyway owns Change Tracking setup. */
    public static void verifyKey(Connection connection, CtCatalog.Resource resource) throws SQLException {
        String sql = """
                SELECT COUNT(*)
                FROM sys.indexes i
                JOIN sys.index_columns ic ON ic.object_id = i.object_id AND ic.index_id = i.index_id
                JOIN sys.columns col ON col.object_id = ic.object_id AND col.column_id = ic.column_id
                WHERE i.is_primary_key = 1
                  AND i.object_id = OBJECT_ID(?)
                  AND col.name = ?
                  AND col.system_type_id = TYPE_ID(?)
                  AND ic.key_ordinal = 1
                  AND (SELECT COUNT(*)
                       FROM sys.index_columns x
                       WHERE x.object_id = i.object_id
                         AND x.index_id = i.index_id
                         AND x.key_ordinal > 0) = 1
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, "dbo." + resource.table());
            statement.setString(2, resource.primaryKey());
            statement.setString(3, resource.sqlKeyType());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next() || rows.getInt(1) != 1) {
                    throw new IllegalStateException("SIS key differs from implementation baseline");
                }
            }
        }
    }

    protected void afterUpperVersionCaptured(long upper) throws Exception {}

    protected void afterRowRead() throws Exception {}

    public void read(
            CtCatalog.Binding binding,
            CtRequest request,
            Consumer<CtCatalog.Metadata> metadata,
            Consumer<JsonNode> sink) {
        if (request.sourceEpoch() != null && !request.sourceEpoch().equals(epoch)) {
            throw new CtApiException(409, "SOURCE_EPOCH_CHANGED");
        }
        CtCatalog.Resource resource = binding.resource();
        int deadlineSeconds = resource.profile().deadlineSeconds();
        long deadline = System.nanoTime() + Duration.ofSeconds(deadlineSeconds).toNanos();
        AtomicReference<Statement> active = new AtomicReference<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        ScheduledFuture<?> cancelTask = DEADLINE_TIMER.schedule(() -> {
            cancelled.set(true);
            Statement current = active.get();
            if (current != null) {
                try {
                    current.cancel();
                } catch (SQLException ignored) {
                    // Best-effort cancellation of timed-out SQL statement.
                }
            }
        }, deadlineSeconds, TimeUnit.SECONDS);

        try (Connection connection = source.getConnection()) {
            try {
                verifyKey(connection, resource);
            } catch (IllegalStateException e) {
                throw new CtApiException(503, "SYNC_NOT_READY");
            }
            int originalIsolation = connection.getTransactionIsolation();
            try {
                connection.setTransactionIsolation(TRANSACTION_SNAPSHOT);
                connection.setAutoCommit(false);
                long upper;
                long minimum;
                String checkSql = """
                        SELECT snapshot_isolation_state,
                               CHANGE_TRACKING_CURRENT_VERSION(),
                               CHANGE_TRACKING_MIN_VALID_VERSION(OBJECT_ID(?)),
                               (SELECT COUNT(*) FROM sys.change_tracking_tables WHERE object_id = OBJECT_ID(?))
                        FROM sys.databases
                        WHERE database_id = DB_ID()
                        """;
                try (PreparedStatement query = connection.prepareStatement(checkSql)) {
                    active.set(query);
                    query.setString(1, "dbo." + resource.table());
                    query.setString(2, "dbo." + resource.table());
                    query.setQueryTimeout(deadlineSeconds);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()
                                || rows.getInt(1) != 1
                                || rows.getObject(2) == null
                                || rows.getObject(3) == null
                                || rows.getInt(4) != 1) {
                            throw new CtApiException(503, "SYNC_NOT_READY");
                        }
                        upper = rows.getLong(2);
                        minimum = rows.getLong(3);
                    }
                }
                if (request.sinceVersion() != null) {
                    if (request.sinceVersion() > upper) {
                        throw new CtApiException(409, "SOURCE_LINEAGE_INVALID");
                    }
                    if (request.sinceVersion() < minimum) {
                        throw new CtApiException(409, "FULL_SYNC_REQUIRED");
                    }
                }
                checkDeadline(deadline, cancelled);
                metadata.accept(new CtCatalog.Metadata(
                        request.sinceVersion() == null ? "full" : "incremental",
                        epoch,
                        UUID.randomUUID(),
                        request.sinceVersion() == null ? null : request.sinceVersion().toString(),
                        Long.toString(upper),
                        clock.instant().toString()));
                afterUpperVersionCaptured(upper);

                String table = "dbo.[" + resource.table() + "]";
                String pk = "[" + resource.primaryKey() + "]";
                String streamSql = request.sinceVersion() == null
                        ? "SELECT s.*, s." + pk + " AS ct_source_id, CAST(NULL AS bigint) AS ct_version, "
                                + "'I' AS ct_operation FROM " + table + " s ORDER BY s." + pk
                        : "SELECT s.*, ct." + pk + " AS ct_source_id, ct.SYS_CHANGE_VERSION AS ct_version, "
                                + "ct.SYS_CHANGE_OPERATION AS ct_operation "
                                + "FROM CHANGETABLE(CHANGES " + table + ", ?) ct "
                                + "LEFT JOIN " + table + " s ON s." + pk + " = ct." + pk + " "
                                + "WHERE ct.SYS_CHANGE_VERSION <= ? ORDER BY ct." + pk;
                try (PreparedStatement query = connection.prepareStatement(streamSql)) {
                    active.set(query);
                    query.setFetchSize(250);
                    int remainingSeconds = Math.max(1,
                            (int) TimeUnit.NANOSECONDS.toSeconds(Math.max(0L, deadline - System.nanoTime())));
                    query.setQueryTimeout(remainingSeconds);
                    if (request.sinceVersion() != null) {
                        query.setLong(1, request.sinceVersion());
                        query.setLong(2, upper);
                    }
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            checkDeadline(deadline, cancelled);
                            long id = rows.getLong("ct_source_id");
                            ObjectNode row = JsonNodeFactory.instance.objectNode();
                            row.put("source_id", Long.toString(id));
                            boolean deleted = "D".equals(rows.getString("ct_operation"));
                            row.put("operation", deleted ? "delete" : "upsert");
                            if (request.sinceVersion() == null) {
                                row.putNull("change_version");
                            } else {
                                row.put("change_version", Long.toString(rows.getLong("ct_version")));
                            }
                            if (deleted) {
                                row.putNull("data");
                            } else {
                                row.set("data", binding.mapper().data(rows));
                            }
                            afterRowRead();
                            checkDeadline(deadline, cancelled);
                            sink.accept(row);
                        }
                    }
                }
                checkDeadline(deadline, cancelled);
                connection.commit();
            } catch (Exception e) {
                if (!connection.getAutoCommit()) {
                    connection.rollback();
                }
                if (e instanceof CtApiException api) {
                    throw api;
                }
                if (e instanceof IllegalArgumentException
                        || e instanceof IllegalStateException
                        || (e instanceof SQLException sqlEx && SCHEMA_NOT_READY_ERRORS.contains(sqlEx.getErrorCode()))) {
                    throw new CtApiException(503, "SYNC_NOT_READY");
                }
                throw new CtApiException(503, "SOURCE_UNAVAILABLE");
            } finally {
                active.set(null);
                connection.setAutoCommit(true);
                connection.setTransactionIsolation(originalIsolation);
            }
        } catch (CtApiException e) {
            throw e;
        } catch (SQLException e) {
            throw new CtApiException(503, "SOURCE_UNAVAILABLE");
        } finally {
            cancelTask.cancel(false);
        }
    }

    private static void checkDeadline(long deadline, AtomicBoolean cancelled) {
        if (cancelled.get() || System.nanoTime() > deadline) {
            throw new CtApiException(503, "SOURCE_UNAVAILABLE");
        }
    }
}
