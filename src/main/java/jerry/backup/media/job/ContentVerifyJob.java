package jerry.backup.media.job;

import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.data.Media;
import jerry.backup.media.data.MediaContent;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.helper.FileFingerprintHelper;
import jerry.backup.media.repository.MediaContentRepository;
import jerry.backup.media.repository.MediaRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@Slf4j
public class ContentVerifyJob {

    private static final int BATCH_SIZE = 100;

    private final MediaRepository mediaRepository;
    private final MediaContentRepository contentRepository;
    private final FileFingerprintHelper fingerprintHelper;

    public ContentVerifyJob(MediaRepository mediaRepository, MediaContentRepository contentRepository,
                            FileFingerprintHelper fingerprintHelper) {
        this.mediaRepository = mediaRepository;
        this.contentRepository = contentRepository;
        this.fingerprintHelper = fingerprintHelper;
    }

    public void start() throws IOException {
        Summary summary = new Summary();
        verifyContents(summary);
        verifySources(summary);
        log.info("content verification finished, contents:{}, sources:{}, missing:{}, failed:{}",
                summary.contents, summary.sources, summary.missing, summary.failed);
        if (summary.failed > 0) {
            throw new IOException("Content verification finished with " + summary.failed + " failed checks");
        }
    }

    private void verifyContents(Summary summary) throws IOException {
        long cursor = 0;
        while (true) {
            checkInterrupted();
            List<MediaContent> batch = contentRepository.findByIdGreaterThanOrderByIdAsc(cursor, PageRequest.of(0, BATCH_SIZE));
            if (batch.isEmpty()) {
                return;
            }
            for (MediaContent content : batch) {
                checkInterrupted();
                cursor = content.getId();
                summary.contents++;
                if (content.getFileSize() == null || content.getContentSha256() == null) {
                    summary.failed++;
                    log.error("content verification invalid index, contentId:{}", content.getId());
                    continue;
                }
                FileFingerprint expected = new FileFingerprint(content.getContentSha256(), content.getFileSize());
                verifyFile("target", content.getId(), content.getTargetFilePath(), expected, summary);
            }
        }
    }

    private void verifySources(Summary summary) throws IOException {
        List<SyncStatusEnum> statuses = Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME);
        long cursor = 0;
        while (true) {
            checkInterrupted();
            List<Media> batch = mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                    cursor, statuses, PageRequest.of(0, BATCH_SIZE));
            if (batch.isEmpty()) {
                return;
            }
            Map<Long, FileFingerprint> fingerprints = loadFingerprints(batch);
            for (Media media : batch) {
                checkInterrupted();
                cursor = media.getId();
                summary.sources++;
                FileFingerprint expected = fingerprints.get(media.getContentId());
                if (expected == null) {
                    summary.failed++;
                    log.error("content verification broken link, mediaId:{}, contentId:{}", media.getId(), media.getContentId());
                    continue;
                }
                verifyFile("source", media.getId(), media.getSourceDirPath(), expected, summary);
            }
        }
    }

    private Map<Long, FileFingerprint> loadFingerprints(List<Media> batch) {
        Set<Long> contentIds = new HashSet<>();
        for (Media media : batch) {
            contentIds.add(media.getContentId());
        }
        Map<Long, FileFingerprint> fingerprints = new HashMap<>();
        for (MediaContent content : contentRepository.findAllById(contentIds)) {
            if (content.getFileSize() != null && content.getContentSha256() != null) {
                fingerprints.put(content.getId(), new FileFingerprint(content.getContentSha256(), content.getFileSize()));
            }
        }
        return fingerprints;
    }

    private void verifyFile(String kind, Long id, String path, FileFingerprint expected, Summary summary) {
        try {
            FileFingerprint actual = fingerprintHelper.fingerprint(Paths.get(path));
            if (!expected.equals(actual)) {
                summary.failed++;
                log.error("content verification mismatch, kind:{}, id:{}, path:{}, expected:{}, actual:{}",
                        kind, id, path, expected, actual);
            }
        } catch (NoSuchFileException exception) {
            summary.missing++;
            log.warn("content verification missing file, kind:{}, id:{}, path:{}", kind, id, path);
        } catch (IOException | RuntimeException exception) {
            summary.failed++;
            log.error("content verification failed, kind:{}, id:{}, path:{}, message:{}",
                    kind, id, path, exception.getMessage());
        }
    }

    private void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new IOException("Content verification interrupted");
        }
    }

    private static class Summary {
        private long contents;
        private long sources;
        private long missing;
        private long failed;
    }
}
