package pbl6.daotao.sync;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Unit tests for every refusal branch of {@link SyncSourceTestDatabase} protecting DEV databases. */
class SyncSourceTestDatabaseTest {

    @AfterEach
    void clearSystemFlag() {
        System.clearProperty("sync.test.enabled");
    }

    @Test
    void resolvePortAcceptsValidPortAndRejectsMissingOrInjectedValues() {
        assertThat(SyncSourceTestDatabase.resolvePort("61300", null)).isEqualTo("61300");
        assertThat(SyncSourceTestDatabase.resolvePort("", "61300")).isEqualTo("61300");

        assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort(null, null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort("0", null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort("65536", null))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SyncSourceTestDatabase.resolvePort("61300;databaseName=sis_dev", null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void guardRefusesWhenOptInFlagIsMissing() throws Exception {
        System.clearProperty("sync.test.enabled");
        var connection = mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1");
        assertThatThrownBy(() -> SyncSourceTestDatabase.guard(connection))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("-Dsync.test.enabled=true");
    }

    @Test
    void guardAcceptsExactVerifiedTargetAndRefusesEverySingleInvariantMismatch() throws Exception {
        System.setProperty("sync.test.enabled", "true");

        var valid = mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1");
        SyncSourceTestDatabase.guard(valid);

        // Empty row
        assertRefused(mockIdentityConnection(false, null, null, 0, 0, 0, null, null));
        // Wrong database name (DEV protection)
        assertRefused(mockIdentityConnection(
                true, "sis_dev", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
        assertRefused(mockIdentityConnection(
                true, "ctsv_dev", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
        // Wrong instance
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "MSSQLSERVER", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
        // Not DB owner
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 0, 1, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
        // Not db_owner role member
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 0, 160, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
        // Wrong compatibility level
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 1, 150, "Vietnamese_100_CI_AS_SC", "ctsv-sync-test-v1"));
        // Wrong collation
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 1, 160, "SQL_Latin1_General_CP1_CI_AS", "ctsv-sync-test-v1"));
        // Missing or wrong sync_test_owner marker (kills && -> || mutation)
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", null));
        assertRefused(mockIdentityConnection(
                true, "sis_sync_test", "DEV2022", 1, 1, 160, "Vietnamese_100_CI_AS_SC", "wrong-marker"));
    }

    private static void assertRefused(Connection connection) {
        assertThatThrownBy(() -> SyncSourceTestDatabase.guard(connection))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mismatch");
    }

    private static Connection mockIdentityConnection(
            boolean hasRow,
            String dbName,
            String instance,
            int isOwner,
            int isDbOwner,
            int compatLevel,
            String collation,
            String marker)
            throws Exception {
        var connection = mock(Connection.class);
        var statement = mock(Statement.class);
        var rows = mock(ResultSet.class);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(rows);
        when(rows.next()).thenReturn(hasRow);
        when(rows.getString(1)).thenReturn(dbName);
        when(rows.getString(2)).thenReturn(instance);
        when(rows.getInt(3)).thenReturn(isOwner);
        when(rows.getInt(4)).thenReturn(isDbOwner);
        when(rows.getInt(5)).thenReturn(compatLevel);
        when(rows.getString(6)).thenReturn(collation);
        when(rows.getString(7)).thenReturn(marker);
        return connection;
    }
}
