package pbl6.daotao.sync;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DeployCtRetentionTest {
    @Test void expiredCheckpointStopsBeforePublishingAndRollsBack() throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var key = mock(PreparedStatement.class);
        var state = mock(PreparedStatement.class);
        var fields = mock(ResultSet.class);
        var versions = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(contains("sys.indexes"))).thenReturn(key);
        when(connection.prepareStatement(contains("CHANGE_TRACKING_MIN_VALID_VERSION"))).thenReturn(state);
        when(key.executeQuery()).thenReturn(fields);
        when(fields.next()).thenReturn(true);
        when(fields.getInt(1)).thenReturn(1);
        when(state.executeQuery()).thenReturn(versions);
        when(versions.next()).thenReturn(true);
        when(versions.getInt(1)).thenReturn(1);
        when(versions.getInt(4)).thenReturn(1);
        when(versions.getObject(2)).thenReturn(9L);
        when(versions.getObject(3)).thenReturn(5L);
        when(versions.getLong(2)).thenReturn(9L);
        when(versions.getLong(3)).thenReturn(5L);
        var epoch = UUID.randomUUID();
        var reader = new CtSnapshotReader(source, epoch, Clock.systemUTC());
        var ex = assertThrows(CtApiException.class, () -> reader.read(SisResourceMapper.binding("nationalities"),
                new CtRequest(4L, epoch, 10, null), ignored -> fail("metadata"), ignored -> fail("row")));
        assertEquals(409, ex.status);
        assertEquals("FULL_SYNC_REQUIRED", ex.code);
        verify(connection).rollback();
        verify(connection, never()).commit();
    }
}
