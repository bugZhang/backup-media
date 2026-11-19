package jerry.backup.media.job;

import jerry.backup.media.config.BackupConfiguration;
import jerry.backup.media.data.Media;
import jerry.backup.media.enums.MediaTypeEnum;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.repository.MediaRepository;
import jerry.backup.media.helper.SyncHelper;
import jerry.backup.media.helper.ToolExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Component
@Slf4j
public class SyncJob {

    private final BackupConfiguration configuration;

    private final SyncHelper syncHelper;

    private final ToolExecutor executor;
    private final MediaRepository mediaRepository;

    public SyncJob(
            BackupConfiguration configuration,
            SyncHelper syncHelper,
            ToolExecutor executor,
            MediaRepository mediaRepository
    ) {
        this.configuration = configuration;
        this.syncHelper = syncHelper;
        this.executor = executor;
        this.mediaRepository = mediaRepository;
    }

    public void start(){
        checkPendingBackfill();
        log.info("Starting sync job");
        String sourcePath = configuration.getSourcePath();
        String targetPath = configuration.getTargetPath();

        ArrayList<String> excludeFolders = configuration.getExcludeFolderName();
        ArrayList<String> excludeFilenames = configuration.getExcludeFileName();
        MediaTypeEnum mediaType = MediaTypeEnum.ALL;

        syncHelper.start(sourcePath, targetPath, configuration.getUncategorizedPath(), excludeFolders,
                excludeFilenames, mediaType, configuration.isForceHash());
    }

    private void checkPendingBackfill() {
        List<SyncStatusEnum> statuses = Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME);
        long cursor = 0;
        long pending = 0;
        while (true) {
            List<Media> batch = mediaRepository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(
                    cursor, statuses, PageRequest.of(0, 100));
            if (batch.isEmpty()) {
                break;
            }
            for (Media media : batch) {
                cursor = media.getId();
                try {
                    Files.readAttributes(Paths.get(media.getTargetFilePath()), BasicFileAttributes.class);
                    pending++;
                } catch (NoSuchFileException e) {
                    log.warn("unlinked backup target missing, mediaId:{}, target:{}", media.getId(), media.getTargetFilePath());
                } catch (IOException | RuntimeException e) {
                    throw new IllegalStateException("Cannot inspect unlinked backup target for mediaId: " + media.getId(), e);
                }
            }
        }
        if (pending > 0) {
            throw new IllegalStateException("Run backfill before sync; existing unlinked successful records: " + pending);
        }
    }
}
