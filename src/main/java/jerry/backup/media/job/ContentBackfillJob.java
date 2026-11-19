package jerry.backup.media.job;

import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.data.Media;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.helper.FileFingerprintHelper;
import jerry.backup.media.repository.MediaRepository;
import jerry.backup.media.service.MediaContentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

@Component
@Slf4j
public class ContentBackfillJob {

    private final MediaRepository mediaRepository;
    private final MediaContentService contentService;
    private final FileFingerprintHelper fingerprintHelper;

    public ContentBackfillJob(MediaRepository mediaRepository, MediaContentService contentService,
                              FileFingerprintHelper fingerprintHelper) {
        this.mediaRepository = mediaRepository;
        this.contentService = contentService;
        this.fingerprintHelper = fingerprintHelper;
    }

    public void start(long afterId, int batchSize) throws IOException {
        if (afterId < 0 || batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("backfill-after-id must be >= 0 and backfill-batch-size must be between 1 and 1000");
        }

        List<SyncStatusEnum> statuses = Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME);
        long cursor = afterId;
        long linked = 0;
        long failed = 0;
        long missing = 0;
        log.info("content backfill started, afterId:{}, batchSize:{}", afterId, batchSize);

        while (true) {
            if (Thread.currentThread().isInterrupted()) {
                throw new IOException("Content backfill interrupted; rerun from after-id=0");
            }
            List<Media> batch = mediaRepository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(
                    cursor, statuses, PageRequest.of(0, batchSize));
            if (batch.isEmpty()) {
                break;
            }

            for (Media media : batch) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new IOException("Content backfill interrupted; rerun from after-id=0");
                }
                cursor = media.getId();
                try {
                    FileFingerprint fingerprint = fingerprintHelper.fingerprint(Paths.get(media.getTargetFilePath()));
                    if (Thread.currentThread().isInterrupted()) {
                        throw new IOException("Content backfill interrupted while reading file");
                    }
                    contentService.registerAndLink(media, fingerprint, media.getTargetFilePath());
                    linked++;
                } catch (NoSuchFileException e) {
                    missing++;
                    log.warn("content backfill target missing, mediaId:{}, target:{}", media.getId(), media.getTargetFilePath());
                } catch (IOException | RuntimeException e) {
                    failed++;
                    log.error("content backfill failed, mediaId:{}, target:{}, message:{}",
                            media.getId(), media.getTargetFilePath(), e.getMessage());
                }
            }

            log.info("content backfill progress, lastId:{}, linked:{}, missing:{}, failed:{}", cursor, linked, missing, failed);
        }

        long pending = mediaRepository.countByContentIdIsNullAndStatusIn(statuses);
        log.info("content backfill finished, lastId:{}, linked:{}, missing:{}, failed:{}, totalPending:{}",
                cursor, linked, missing, failed, pending);
        if (failed > 0) {
            throw new IOException("Content backfill finished with " + failed + " failed records; fix errors and rerun from after-id=0");
        }
    }
}
