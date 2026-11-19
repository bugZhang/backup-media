package jerry.backup.media.service;

import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.data.Media;
import jerry.backup.media.data.MediaContent;
import jerry.backup.media.helper.FileFingerprintHelper;
import jerry.backup.media.repository.MediaContentRepository;
import jerry.backup.media.repository.MediaRepository;
import jerry.xtool.utils.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Paths;
import java.util.Optional;

@Service
public class MediaContentService {

    private final MediaContentRepository contentRepository;
    private final MediaRepository mediaRepository;
    private final FileFingerprintHelper fingerprintHelper;

    public MediaContentService(MediaContentRepository contentRepository, MediaRepository mediaRepository,
                               FileFingerprintHelper fingerprintHelper) {
        this.contentRepository = contentRepository;
        this.mediaRepository = mediaRepository;
        this.fingerprintHelper = fingerprintHelper;
    }

    public Optional<MediaContent> findUsable(FileFingerprint fingerprint) throws IOException {
        Optional<MediaContent> content = contentRepository.findByContentSha256(fingerprint.getSha256());
        if (content.isPresent() && isUsable(content.get(), fingerprint)) {
            return content;
        }
        return Optional.empty();
    }

    public Optional<MediaContent> findById(Long contentId) {
        return contentRepository.findById(contentId);
    }

    @Transactional(rollbackFor = IOException.class)
    public MediaContent registerAndLink(Media media, FileFingerprint fingerprint, String verifiedTargetPath) throws IOException {
        MediaContent content = contentRepository.findByContentSha256(fingerprint.getSha256()).orElseGet(MediaContent::new);
        if (content.getId() == null || !verifiedTargetPath.equals(content.getTargetFilePath())
                && !isUsable(content, fingerprint)) {
            content.setContentSha256(fingerprint.getSha256());
            content.setFileSize(fingerprint.getFileSize());
            content.setTargetFilePath(verifiedTargetPath);
            content = contentRepository.saveAndFlush(content);
        }
        if (!Long.valueOf(fingerprint.getFileSize()).equals(content.getFileSize())) {
            throw new IOException("Content hash has conflicting file size: " + fingerprint.getSha256());
        }
        media.setContentId(content.getId());
        media.setSourceDirMd5(StringUtils.toMD5(media.getSourceDirPath()));
        mediaRepository.save(media);
        return content;
    }

    private boolean isUsable(MediaContent content, FileFingerprint fingerprint) throws IOException {
        return Long.valueOf(fingerprint.getFileSize()).equals(content.getFileSize())
                && fingerprintHelper.matches(Paths.get(content.getTargetFilePath()), fingerprint);
    }
}
