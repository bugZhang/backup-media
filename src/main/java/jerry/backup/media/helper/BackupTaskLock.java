package jerry.backup.media.helper;

import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
public class BackupTaskLock {

    private static final String LOCK_NAME = "CONCAT('backup-media:', MD5(DATABASE()))";
    private final DataSource dataSource;

    public BackupTaskLock(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public Handle acquire() throws SQLException {
        Connection connection = dataSource.getConnection();
        try (Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(10);
            statement.execute("SET SESSION wait_timeout = 120");
            try (ResultSet result = statement.executeQuery("SELECT GET_LOCK(" + LOCK_NAME + ", 0)")) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new SQLException("Another backup or backfill task is running for this database");
                }
            }
            return new Handle(connection);
        } catch (SQLException | RuntimeException exception) {
            connection.close();
            throw exception;
        }
    }

    public static class Handle implements AutoCloseable {

        private final Connection connection;
        private final Thread owner = Thread.currentThread();
        private final ScheduledExecutorService heartbeat;
        private volatile SQLException failure;

        private Handle(Connection connection) {
            this.connection = connection;
            heartbeat = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "backup-lock-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
            heartbeat.scheduleWithFixedDelay(this::checkLock, 30, 30, TimeUnit.SECONDS);
        }

        private synchronized void checkLock() {
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(10);
                try (ResultSet result = statement.executeQuery("SELECT IS_USED_LOCK(" + LOCK_NAME + ") = CONNECTION_ID()")) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new SQLException("Backup task database lock was lost");
                    }
                }
            } catch (SQLException | RuntimeException exception) {
                failure = exception instanceof SQLException ? (SQLException) exception
                        : new SQLException("Backup lock heartbeat execution failed", exception);
                heartbeat.shutdown();
                owner.interrupt();
            }
        }

        @Override
        public void close() throws SQLException {
            heartbeat.shutdownNow();
            synchronized (this) {
                try (Connection acquired = connection;
                     Statement statement = acquired.createStatement()) {
                    statement.executeQuery("SELECT RELEASE_LOCK(" + LOCK_NAME + ")").close();
                }
                if (failure != null) {
                    throw new SQLException("Backup task database lock heartbeat failed", failure);
                }
            }
        }
    }
}
