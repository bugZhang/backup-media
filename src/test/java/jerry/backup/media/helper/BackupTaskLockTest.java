package jerry.backup.media.helper;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class BackupTaskLockTest {

    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final ResultSet result = mock(ResultSet.class);
    private BackupTaskLock taskLock;

    @BeforeEach
    void setUp() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(result);
        when(result.next()).thenReturn(true);
        when(result.getInt(1)).thenReturn(1);
        taskLock = new BackupTaskLock(dataSource);
    }

    @Test
    void healthyHeartbeatKeepsOwnerRunningAndCloseReleasesConnection() throws Exception {
        try (BackupTaskLock.Handle handle = taskLock.acquire()) {
            ReflectionTestUtils.invokeMethod(handle, "checkLock");
            assertFalse(Thread.currentThread().isInterrupted());
            verify(statement).execute("SET SESSION wait_timeout = 120");
        }
        verify(connection).close();
        System.out.println("Healthy lock heartbeat preserves owner and releases dedicated connection");
    }

    @Test
    void unavailableLockClosesConnectionWithoutStartingTask() throws Exception {
        when(result.getInt(1)).thenReturn(0);
        assertThrows(SQLException.class, taskLock::acquire);
        verify(connection).close();
        System.out.println("Unavailable database lock rejects task and returns connection");
    }

    @Test
    void lostLockInterruptsOwnerAndCannotCloseSuccessfully() throws Exception {
        BackupTaskLock.Handle handle = taskLock.acquire();
        try {
            when(result.getInt(1)).thenReturn(0);
            ReflectionTestUtils.invokeMethod(handle, "checkLock");
            assertTrue(Thread.interrupted());
            assertThrows(SQLException.class, handle::close);
            verify(connection).close();
            System.out.println("Lost ownership interrupts task owner and fails completion");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void driverRuntimeFailureAlsoInterruptsOwner() throws Exception {
        BackupTaskLock.Handle handle = taskLock.acquire();
        try {
            when(statement.executeQuery(anyString())).thenThrow(new NullPointerException("Simulated driver timeout cleanup"));
            ReflectionTestUtils.invokeMethod(handle, "checkLock");
            assertTrue(Thread.interrupted());
            doReturn(result).when(statement).executeQuery(anyString());
            assertThrows(SQLException.class, handle::close);
            verify(connection).close();
            System.out.println("Driver runtime failure was treated as lost lock ownership");
        } finally {
            Thread.interrupted();
        }
    }
}
