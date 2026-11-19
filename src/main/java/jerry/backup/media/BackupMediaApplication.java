package jerry.backup.media;

import jerry.backup.media.job.SyncJob;
import jerry.backup.media.job.ContentBackfillJob;
import jerry.backup.media.job.ContentVerifyJob;
import jerry.backup.media.helper.BackupTaskLock;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

@SpringBootApplication
public class BackupMediaApplication {

    public static void main(String[] args) throws Exception {
        try (ConfigurableApplicationContext context = SpringApplication.run(BackupMediaApplication.class, args)) {
            String mode = context.getEnvironment().getProperty("backup.media.mode", "sync");
            if ("schema".equals(mode)) {
                return;
            }
            if (!"sync".equals(mode) && !"backfill".equals(mode) && !"verify".equals(mode)) {
                throw new IllegalArgumentException("backup.media.mode must be schema, backfill, sync or verify");
            }
            try (BackupTaskLock.Handle ignored = context.getBean(BackupTaskLock.class).acquire()) {
                if ("backfill".equals(mode)) {
                    long afterId = context.getEnvironment().getProperty("backup.media.backfill-after-id", Long.class, 0L);
                    int batchSize = context.getEnvironment().getProperty("backup.media.backfill-batch-size", Integer.class, 100);
                    context.getBean(ContentBackfillJob.class).start(afterId, batchSize);
                } else if ("verify".equals(mode)) {
                    context.getBean(ContentVerifyJob.class).start();
                } else {
                    context.getBean(SyncJob.class).start();
                }
            }
        }
    }

}
