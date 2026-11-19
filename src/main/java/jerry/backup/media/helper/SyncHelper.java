package jerry.backup.media.helper;

import jerry.backup.media.data.Media;
import jerry.backup.media.data.MediaContent;
import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.enums.MediaTypeEnum;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.service.IMediaService;
import jerry.backup.media.service.MediaContentService;
import jerry.xtool.utils.FileUtils;
import jerry.xtool.utils.StringUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.Path;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@Slf4j
public class SyncHelper {

    private final IMediaService mediaService;
    private final MediaInfoHelper mediaInfoHelper;
    private final ToolExecutor executor;
    private final MediaContentService contentService;
    private final FileFingerprintHelper fingerprintHelper;

    public SyncHelper(
            IMediaService mediaService,
            MediaInfoHelper mediaInfoHelper,
            ToolExecutor executor,
            MediaContentService contentService,
            FileFingerprintHelper fingerprintHelper
    ) {
        this.mediaService = mediaService;
        this.mediaInfoHelper = mediaInfoHelper;
        this.executor = executor;
        this.contentService = contentService;
        this.fingerprintHelper = fingerprintHelper;
    }

    public void start(
            String sourcePath,
            String targetSource,
            String uncategorizedPath,   // 解析失败时存放的文件夹
            ArrayList<String> excludeFolders,
            ArrayList<String> excludeFileNames,
            MediaTypeEnum mediaType
    ) {
        start(sourcePath, targetSource, uncategorizedPath, excludeFolders, excludeFileNames, mediaType, false);
    }

    public void start(String sourcePath, String targetSource, String uncategorizedPath, ArrayList<String> excludeFolders,
                      ArrayList<String> excludeFileNames, MediaTypeEnum mediaType, boolean forceHash) {

        if (StringUtils.isEmpty(sourcePath) || StringUtils.isEmpty(targetSource) || StringUtils.isEmpty(uncategorizedPath)) {
            throw new IllegalArgumentException("sourcePath, targetSource, uncategorizedPath 不能为空");
        }

        Instant startAt = Instant.now();
        log.info("start task:{}, at:{}", sourcePath, startAt.toString());

        ArrayList<String> allFolders = findAllFolders(sourcePath, excludeFolders);
        allFolders.add(sourcePath);

        CountDownLatch latch = new CountDownLatch(allFolders.size());
        AtomicInteger failures = new AtomicInteger();
        AtomicBoolean cancelled = new AtomicBoolean();

        for (String tPath : allFolders) {
            executor.execute(() -> {
                try {
                    failures.addAndGet(this.syncDir(
                            tPath, targetSource, uncategorizedPath, excludeFileNames, mediaType, cancelled, forceHash));
                } catch (RuntimeException exception) {
                    failures.incrementAndGet();
                    log.error("sync directory failed, path:{}", tPath, exception);
                } finally {
                    latch.countDown();
                }
            });
        }

        boolean interrupted = false;
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException e) {
                cancelled.set(true);
                interrupted = true;
            }
        }
        if (interrupted || cancelled.get() || Thread.currentThread().isInterrupted()) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Sync interrupted; all submitted workers have stopped");
        }

        if (failures.get() > 0) {
            throw new IllegalStateException("Sync failed; failed files or directories: " + failures.get());
        }
        log.info("all sync tasks completed, use:{} seconds", Instant.now().getEpochSecond() - startAt.getEpochSecond());
    }

    private int syncDir(
            String sourcePath,
            String targetSource,
            String uncategorizedPath,
            ArrayList<String> excludeFileNames,
            MediaTypeEnum mediaType,
            AtomicBoolean cancelled,
            boolean forceHash
    ) {

        Instant startAt = Instant.now();
        log.info("start sync directory, path:{}, at:{}", sourcePath, startAt.toString());

        ArrayList<String> allMedia = findMedias(sourcePath, excludeFileNames, mediaType);
        int failures = 0;

        for (String mediaFilePath: allMedia){
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                cancelled.set(true);
                break;
            }
            try {
                sync(mediaFilePath, targetSource, uncategorizedPath, cancelled, forceHash);
            } catch (IOException | RuntimeException e) {
                failures++;
                log.error("sync file failed, exception:{}, mediaFilePath:{}, targetSource:{}, uncategorizedPath:{}",
                        e.getMessage(), mediaFilePath, targetSource, uncategorizedPath);
            }
        }

        String threadName = Thread.currentThread().getName();
        log.info("end sync directory, use:{} seconds, thread:{}, path:{}", Instant.now().getEpochSecond() - startAt.getEpochSecond(), threadName, sourcePath);
        return failures;
    }

    private synchronized void sync(String sourceFilePath, String targetDirPath, String uncategorizedPath,
                                   AtomicBoolean cancelled, boolean forceHash) throws IOException {
        if (cancelled.get()) {
            return;
        }
        File sourceFile = new File(sourceFilePath);
        Media media = mediaService.findBySourceDirAndFilename(sourceFilePath, sourceFile.getName()).orElseGet(Media::new);
        BasicFileAttributes sourceAttributes = Files.readAttributes(sourceFile.toPath(), BasicFileAttributes.class);
        if (!forceHash && canSkip(media, sourceAttributes)) {
            return;
        }
        FileFingerprint fingerprint = fingerprintHelper.fingerprint(sourceFile.toPath());
        verifySourceAttributes(sourceFile.toPath(), sourceAttributes, fingerprint);
        if (cancelled.get() || Thread.currentThread().isInterrupted()) {
            cancelled.set(true);
            return;
        }

        Optional<MediaContent> existing = contentService.findUsable(fingerprint);
        if (existing.isPresent() && existing.get().getId().equals(media.getContentId()) && isSuccessful(media)) {
            cacheSourceAttributes(media, sourceAttributes);
            mediaService.save(media);
            return;
        }
        if (!existing.isPresent() && restoreHistoricalBackup(media, fingerprint, sourceAttributes)) {
            return;
        }

        media.setSourceDirPath(sourceFilePath);
        media.setFilename(sourceFile.getName());
        media.setType(getMediaTypeByFilePath(sourceFilePath));
        cacheSourceAttributes(media, sourceAttributes);

        int[] date = null;
        try {
            date = mediaInfoHelper.getCreateDate(sourceFilePath);
        }catch (Exception exception){
            log.error(exception.getMessage());
        }
        String targetFilePath;
        SyncStatusEnum status = SyncStatusEnum.SUCCESS;

        if(date == null || date[0] == 0){
            log.error("文件日期解析失败, file:{}", sourceFilePath);
            targetDirPath = getUncategorizedParentPath(sourceFile, uncategorizedPath);
            targetFilePath = targetDirPath + File.separator + sourceFile.getName();
            status = SyncStatusEnum.FAILED_PARSE_FILENAME;
        }else {
            targetDirPath = StringUtils.rtrim(targetDirPath.trim(), File.separator) + File.separator + date[0];

            if(date[1] != 0){
                String month = date[1] < 10 ? "0" + date[1] : String.valueOf(date[1]);
                targetDirPath = targetDirPath + File.separator + month;
            }

            // 不需要精确到日期
//        if(date[2] != 0){
//            targetDirPath = targetDirPath + File.separator + date[2];
//        }

            targetFilePath = targetDirPath + File.separator + sourceFile.getName();
        }

        media.setStatus(status);
        if (existing.isPresent()) {
            media.setTargetFilePath(existing.get().getTargetFilePath());
            contentService.registerAndLink(media, fingerprint, media.getTargetFilePath());
            log.info("duplicate content, source:{}, target:{}", sourceFilePath, media.getTargetFilePath());
            return;
        }

        int collision = 0;
        while (Files.exists(Paths.get(targetFilePath))) {
            if (fingerprintHelper.matches(Paths.get(targetFilePath), fingerprint)) {
                media.setTargetFilePath(targetFilePath);
                contentService.registerAndLink(media, fingerprint, targetFilePath);
                return;
            }
            targetFilePath = targetDirPath + File.separator + getDuplicateFileName(sourceFile, fingerprint, collision++);
        }
        media.setTargetFilePath(targetFilePath);
        if (cancelled.get()) {
            return;
        }
        try {
            Files.createDirectories(Paths.get(targetDirPath));
            fingerprintHelper.copyVerified(sourceFile.toPath(), Paths.get(targetFilePath), fingerprint);
        } catch (IOException exception) {
            media.setStatus(SyncStatusEnum.FAILED_COPY_FAILED);
            media.setContentId(null);
            mediaService.save(media);
            throw exception;
        }
        if (cancelled.get()) {
            throw new IOException("Sync cancelled after copy; retry to register completed target: " + targetFilePath);
        }
        contentService.registerAndLink(media, fingerprint, targetFilePath);
    }

    private boolean canSkip(Media media, BasicFileAttributes sourceAttributes) throws IOException {
        if (!sourceAttributes.isRegularFile() || !isSuccessful(media) || media.getContentId() == null
                || !Long.valueOf(sourceAttributes.size()).equals(media.getSourceFileSize())
                || !Long.valueOf(sourceAttributes.lastModifiedTime().toMillis()).equals(media.getSourceLastModified())) {
            return false;
        }
        Optional<MediaContent> content = contentService.findById(media.getContentId());
        if (!content.isPresent() || !Long.valueOf(sourceAttributes.size()).equals(content.get().getFileSize())) {
            return false;
        }
        try {
            BasicFileAttributes targetAttributes = Files.readAttributes(
                    Paths.get(content.get().getTargetFilePath()), BasicFileAttributes.class);
            return targetAttributes.isRegularFile() && targetAttributes.size() == content.get().getFileSize();
        } catch (NoSuchFileException exception) {
            log.warn("registered backup target missing, mediaId:{}, target:{}", media.getId(), content.get().getTargetFilePath());
            return false;
        }
    }

    private boolean restoreHistoricalBackup(Media media, FileFingerprint fingerprint,
                                            BasicFileAttributes sourceAttributes) throws IOException {
        if (!isSuccessful(media) || media.getContentId() == null || media.getTargetFilePath() == null) {
            return false;
        }
        Optional<MediaContent> content = contentService.findById(media.getContentId());
        if (!content.isPresent() || !fingerprint.getSha256().equals(content.get().getContentSha256())
                || !Long.valueOf(fingerprint.getFileSize()).equals(content.get().getFileSize())
                || !fingerprintHelper.matches(Paths.get(media.getTargetFilePath()), fingerprint)) {
            return false;
        }
        cacheSourceAttributes(media, sourceAttributes);
        contentService.registerAndLink(media, fingerprint, media.getTargetFilePath());
        return true;
    }

    private boolean isSuccessful(Media media) {
        return media.getStatus() == SyncStatusEnum.SUCCESS || media.getStatus() == SyncStatusEnum.FAILED_PARSE_FILENAME;
    }

    private void cacheSourceAttributes(Media media, BasicFileAttributes attributes) {
        media.setSourceFileSize(attributes.size());
        media.setSourceLastModified(attributes.lastModifiedTime().toMillis());
    }

    private void verifySourceAttributes(Path source, BasicFileAttributes before, FileFingerprint fingerprint) throws IOException {
        BasicFileAttributes after = Files.readAttributes(source, BasicFileAttributes.class);
        if (before.size() != fingerprint.getFileSize() || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("Source file changed before fingerprinting: " + source);
        }
    }

    private ArrayList<String> findMedias(String sourcePath,
                                         ArrayList<String> excludeFileNames,
                                         MediaTypeEnum mediaType
    ){
        File folder = new File(sourcePath);
        if(!folder.exists() || !folder.isDirectory()){
            throw new RuntimeException("文件夹不存在或者不是文件夹, path:" + sourcePath);
        }

        File[] files = folder.listFiles();
        ArrayList<String> medias = new ArrayList<>();
        if(null == files){
            return medias;
        }

        for (File file: files){
            if(file.isFile()){

                if(file.isHidden()){
                    continue;
                }

                String filename = file.getName();
                boolean checkType;

                if(MediaTypeEnum.IMAGE == mediaType){
                    checkType = FileUtils.isImage(filename);
                }else if (MediaTypeEnum.VIDEO == mediaType){
                    checkType = FileUtils.isVideo(filename);
                }else {
                    checkType = FileUtils.isImage(filename) ||  FileUtils.isVideo(filename);
                }

                if(isExcludeFile(filename, excludeFileNames)){
                    continue;
                }

                if(checkType){
                    medias.add(file.getAbsolutePath());
                }else {
                    log.warn("found not media file: {}", file.getAbsolutePath());
                }
            }
        }

        return medias;
    }


    private ArrayList<String> findAllFolders(String sourcePath, ArrayList<String> excludeFolders){

        ArrayList<String> allFolders = new ArrayList<>();

        loadFolders(sourcePath, excludeFolders, allFolders);

        return allFolders;
    }

    private void loadFolders(String sourcePath, ArrayList<String> excludeFolders, ArrayList<String> folders){
        File folder = new File(sourcePath);

        if(!folder.exists() || !folder.isDirectory()){
            throw new RuntimeException("文件夹不存在或者不是文件夹, path:" + sourcePath);
        }

        File[] files = folder.listFiles();

        if(null == files){
            return ;
        }

        for (File file: files){
            if(file.isDirectory() && !file.isHidden() && !isExcludeFolder(file.getName(), excludeFolders)){
                folders.add(file.getAbsolutePath());
                loadFolders(file.getAbsolutePath(), excludeFolders, folders);
            }
        }
    }

    private boolean isExcludeFolder(String folderName, ArrayList<String> excludeFolders){
        if(null == excludeFolders){
            return false;
        }

        for (String exclude: excludeFolders){
            if(folderName.contains(exclude)){
                return true;
            }
//            if(folderName.toLowerCase().contains(exclude.toLowerCase())){
//                return true;
//            }
        }

        return false;
    }

    private boolean isExcludeFile(String filename, ArrayList<String> excludeFileNames){

        if(null == excludeFileNames || excludeFileNames.isEmpty()){
            return false;
        }
        for (String exclude: excludeFileNames){
            if(filename.toLowerCase().contains(exclude.toLowerCase())){
                return true;
            }
        }

        return false;

    }

    private MediaTypeEnum getMediaTypeByFilePath(String filePath){
        MediaTypeEnum mediaType = MediaTypeEnum.UNKNOWN;

        if(FileUtils.isImage(filePath)){
            mediaType = MediaTypeEnum.IMAGE;
        } else if (FileUtils.isVideo(filePath)) {
            mediaType = MediaTypeEnum.VIDEO;
        }

        return mediaType;
    }

    private String getDuplicateFileName(File sourceFile, FileFingerprint fingerprint, int collision){
        String filename = sourceFile.getName();
        int dot = filename.lastIndexOf('.');
        String base = dot > 0 ? filename.substring(0, dot) : filename;
        String extension = dot > 0 ? filename.substring(dot) : "";
        base = base.substring(0, Math.min(100, base.length()));
        String suffix = collision == 0 ? "" : "-" + collision;
        return base + "_" + fingerprint.getSha256() + suffix + extension;
    }

    private String getUncategorizedParentPath(File sourceFile, String uncategorizedPath){

        File father = sourceFile.getParentFile();
        File grandFather = null;
        File grandGrandFather = null;
        if(null != father){
            grandFather = father.getParentFile();
            if(null != grandFather){
                grandGrandFather = grandFather.getParentFile();
            }
        }

        uncategorizedPath = StringUtils.rtrim(uncategorizedPath, File.separator);

        if(null != grandGrandFather){
            uncategorizedPath = uncategorizedPath + File.separator + grandGrandFather.getName();
        }

        if(null != grandFather){
            uncategorizedPath = uncategorizedPath + File.separator + grandFather.getName();
        }

        if(null != father){
            uncategorizedPath = uncategorizedPath + File.separator + father.getName();
        }

        return uncategorizedPath;
    }

}
