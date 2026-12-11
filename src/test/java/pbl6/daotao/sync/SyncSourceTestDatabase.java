package pbl6.daotao.sync;

import com.microsoft.sqlserver.jdbc.SQLServerDriver;
import com.microsoft.sqlserver.jdbc.SQLServerException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import javax.sql.DataSource;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Guarded access to the dedicated SYNC SQL Server test database ({@code sis_sync_test}).
 * Never falls back to {@code sis_dev} or {@code ctsv_dev}.
 */
public final class SyncSourceTestDatabase {

    public static final String DATABASE_NAME = "sis_sync_test";
    private static final String EXPECTED_INSTANCE = "DEV2022";
    private static final String OWNER_MARKER = "ctsv-sync-test-v1";

    private static final List<String> CLEAR_ORDER = List.of(
            "DiemMien",
            "DiemKyHoc",
            "KhungCT",
            "HocPhan",
            "TienDoSinhVien",
            "GhepLopSinhHoat",
            "PhanLopRenLuyen",
            "HocVu",
            "CVHT_GV",
            "HoSoSV",
            "HoSoCanBo",
            "Lop",
            "Nganh",
            "NganhTQ",
            "NganhQG",
            "KhoaHoc",
            "KeHoach",
            "DiaPhuong",
            "QuocTich",
            "DanToc",
            "DonVi");

    private SyncSourceTestDatabase() {}

    public static DataSource dataSource() throws SQLException {
        var ds = createDriverDataSource();
        try (var connection = ds.getConnection()) {
            guard(connection);
        }
        return ds;
    }

    public static Connection open() throws SQLException {
        var connection = createDriverDataSource().getConnection();
        try {
            guard(connection);
            return connection;
        } catch (Exception ex) {
            connection.close();
            throw ex;
        }
    }

    public static void guard(Connection connection) throws SQLException {
        if (!Boolean.getBoolean("sync.test.enabled")) {
            throw new IllegalStateException("SYNC SQL IT requires explicit -Dsync.test.enabled=true");
        }
        String sql = """
                SELECT DB_NAME(),
                       CONVERT(nvarchar(128), SERVERPROPERTY('InstanceName')),
                       IIF(owner_sid = SUSER_SID(), 1, 0),
                       IS_MEMBER('db_owner'),
                       compatibility_level,
                       collation_name,
                       (SELECT CONVERT(nvarchar(128), value)
                        FROM sys.extended_properties
                        WHERE class = 0 AND name = N'sync_test_owner')
                FROM sys.databases
                WHERE database_id = DB_ID()
                """;
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            boolean ok = rows.next()
                    && DATABASE_NAME.equals(rows.getString(1))
                    && EXPECTED_INSTANCE.equalsIgnoreCase(rows.getString(2))
                    && rows.getInt(3) == 1
                    && rows.getInt(4) == 1
                    && rows.getInt(5) == 160
                    && "Vietnamese_100_CI_AS_SC".equals(rows.getString(6))
                    && OWNER_MARKER.equals(rows.getString(7));
            if (!ok) {
                throw new IllegalStateException("SYNC SQL test target/owner/collation/marker mismatch");
            }
        }
    }

    /** Drops all user tables and Flyway history inside guarded {@code sis_sync_test}, then migrates to {@code target}. */
    public static Flyway resetAndMigrate(String targetVersion) throws SQLException {
        var ds = dataSource();
        try (var connection = ds.getConnection()) {
            guard(connection);
            dropAllUserObjects(connection);
        }
        return migrateToInternal(ds, targetVersion);
    }

    /** Migrates guarded {@code sis_sync_test} to {@code targetVersion} (or latest when {@code null}). */
    public static Flyway migrateTo(String targetVersion) throws SQLException {
        return migrateToInternal(dataSource(), targetVersion);
    }

    /** Ensures {@code sis_sync_test} is migrated to latest and empties fixture tables so every IT runs in isolation. */
    public static void prepareCleanLatestSchema() throws SQLException {
        var ds = dataSource();
        var flyway = configureFlyway(ds, null);
        boolean upToDateAndValid = flyway.validateWithResult().validationSuccessful
                && flyway.info().current() != null
                && flyway.info().pending().length == 0;
        if (!upToDateAndValid) {
            try (var connection = ds.getConnection()) {
                guard(connection);
                dropAllUserObjects(connection);
            }
            flyway.migrate();
            flyway.validate();
        }
        try (var connection = ds.getConnection()) {
            guard(connection);
            for (String table : CLEAR_ORDER) {
                try (var statement = connection.createStatement()) {
                    statement.execute("DELETE FROM dbo.[" + table + "]");
                }
            }
        }
    }

    public static long scalarLong(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(sql)) {
            if (!rows.next()) {
                throw new IllegalStateException("Expected scalar result");
            }
            return rows.getLong(1);
        }
    }

    public static void assertRootSqlError(ThrowingCallable action, int expectedErrorCode) {
        assertThatThrownBy(action)
                .satisfies(failure -> {
                    Throwable current = failure;
                    SQLServerException sqlFailure = null;
                    while (current != null) {
                        if (current instanceof SQLServerException ex) {
                            sqlFailure = ex;
                        }
                        current = current.getCause();
                    }
                    assertThat((Object) sqlFailure)
                            .as("Expected root SQLServerException with error %d", expectedErrorCode)
                            .isNotNull();
                    assertThat(sqlFailure.getErrorCode()).isEqualTo(expectedErrorCode);
                });
    }

    static String resolvePort(String propertyPort, String envPort) {
        String port = (propertyPort != null && !propertyPort.isBlank()) ? propertyPort : envPort;
        if (port == null || !port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535) {
            throw new IllegalStateException("Verified SQL TCP port required via -Dsync.sql.port or P00_SQL_PORT");
        }
        return port;
    }

    private static SimpleDriverDataSource createDriverDataSource() {
        if (!Boolean.getBoolean("sync.test.enabled")) {
            throw new IllegalStateException("SYNC SQL IT requires explicit -Dsync.test.enabled=true");
        }
        String port = resolvePort(System.getProperty("sync.sql.port"), System.getenv("P00_SQL_PORT"));
        var options = new Properties();
        options.setProperty("integratedSecurity", "true");
        options.setProperty("encrypt", "true");
        options.setProperty("trustServerCertificate", "true");
        options.setProperty("connectRetryCount", "0");
        options.setProperty("loginTimeout", "15");
        options.setProperty("socketTimeout", "45000");

        return new SimpleDriverDataSource(
                new SQLServerDriver(),
                "jdbc:sqlserver://localhost:" + port + ";databaseName=" + DATABASE_NAME + ";",
                options);
    }

    private static Flyway configureFlyway(DataSource ds, String targetVersion) {
        var config = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(false)
                .cleanDisabled(true)
                .validateOnMigrate(true);
        if (targetVersion != null && !targetVersion.isBlank()) {
            config.target(targetVersion);
        }
        return config.load();
    }

    private static Flyway migrateToInternal(DataSource ds, String targetVersion) {
        var flyway = configureFlyway(ds, targetVersion);
        flyway.migrate();
        flyway.validate();
        return flyway;
    }

    private static void dropAllUserObjects(Connection connection) throws SQLException {
        var dropStatements = new ArrayList<String>();
        String fkQuery = """
                SELECT N'ALTER TABLE ' + QUOTENAME(OBJECT_SCHEMA_NAME(parent_object_id))
                     + N'.' + QUOTENAME(OBJECT_NAME(parent_object_id))
                     + N' DROP CONSTRAINT ' + QUOTENAME(name)
                FROM sys.foreign_keys
                """;
        try (var st = connection.createStatement();
             var rows = st.executeQuery(fkQuery)) {
            while (rows.next()) {
                dropStatements.add(rows.getString(1));
            }
        }
        String tableQuery = """
                SELECT N'DROP TABLE ' + QUOTENAME(OBJECT_SCHEMA_NAME(object_id))
                     + N'.' + QUOTENAME(name)
                FROM sys.tables
                WHERE is_ms_shipped = 0
                """;
        try (var st = connection.createStatement();
             var rows = st.executeQuery(tableQuery)) {
            while (rows.next()) {
                dropStatements.add(rows.getString(1));
            }
        }
        for (String ddl : dropStatements) {
            try (var st = connection.createStatement()) {
                st.execute(ddl);
            }
        }
    }
}
