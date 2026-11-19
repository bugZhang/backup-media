package jerry.backup.media.helper;

import jerry.backup.media.data.Media;
import jerry.backup.media.data.MediaContent;
import jerry.backup.media.enums.MediaTypeEnum;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.repository.MediaContentRepository;
import jerry.backup.media.repository.MediaRepository;
import jerry.backup.media.service.IMediaService;
import jerry.backup.media.service.MediaContentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SyncContentDedupTest {

    @TempDir
    Path directory;

    private final Map<String, Media> sources = new ConcurrentHashMap<>();
    private final Map<String, MediaContent> contents = new ConcurrentHashMap<>();
    private final AtomicLong nextSourceId = new AtomicLong();
    private final AtomicLong nextContentId = new AtomicLong();
    private final FileFingerprintHelper fingerprints = spy(new FileFingerprintHelper());
    private IMediaService mediaService;
    private MediaRepository mediaRepository;
    private MediaContentRepository contentRepository;
    private MediaInfoHelper mediaInfo;
    private ToolExecutor executor;
    private SyncHelper sync;
    private Path target;

    @BeforeEach
    void setUp() throws Exception {
        mediaService = mock(IMediaService.class);
        mediaRepository = mock(MediaRepository.class);
        contentRepository = mock(MediaContentRepository.class);
        mediaInfo = mock(MediaInfoHelper.class);
        executor = mock(ToolExecutor.class);
        target = directory.resolve("target");

        when(mediaService.findBySourceDirAndFilename(anyString(), anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(sources.get(invocation.getArgument(0))));
        when(mediaRepository.save(any(Media.class))).thenAnswer(invocation -> saveSource(invocation.getArgument(0)));
        doAnswer(invocation -> saveSource(invocation.getArgument(0))).when(mediaService).save(any(Media.class));
        when(contentRepository.findByContentSha256(anyString()))
                .thenAnswer(invocation -> Optional.ofNullable(contents.get(invocation.getArgument(0))));
        when(contentRepository.findById(anyLong())).thenAnswer(invocation -> contents.values().stream()
                .filter(content -> content.getId().equals(invocation.getArgument(0))).findFirst());
        when(contentRepository.saveAndFlush(any(MediaContent.class))).thenAnswer(invocation -> {
            MediaContent content = invocation.getArgument(0);
            if (content.getId() == null) {
                content.setId(nextContentId.incrementAndGet());
            }
            contents.put(content.getContentSha256(), content);
            return content;
        });
        when(mediaInfo.getCreateDate(anyString())).thenReturn(new int[]{2026, 11, 19});
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        MediaContentService contentService = new MediaContentService(contentRepository, mediaRepository, fingerprints);
        sync = new SyncHelper(mediaService, mediaInfo, executor, contentService, fingerprints);
    }

    @Test
    void renamedFilesInDifferentDirectoriesShareOneBackupAndKeepBothSources() throws IOException {
        Path source = directory.resolve("source");
        Path first = write(source.resolve("phone-a/original.jpg"), new byte[]{1, 2, 3});
        Path second = write(source.resolve("phone-b/renamed.jpg"), new byte[]{1, 2, 3});

        runSync(source);

        assertEquals(1, backupFiles().size());
        assertEquals(1, contents.size());
        assertEquals(2, sources.size());
        assertNotEquals(record(first).getId(), record(second).getId());
        assertEquals(record(first).getContentId(), record(second).getContentId());
        assertEquals(record(first).getTargetFilePath(), record(second).getTargetFilePath());
        System.out.println("Renamed sources share content ID: " + record(first).getContentId());
    }

    @Test
    void filesWithSameNameAndDifferentContentAreBothPreserved() throws IOException {
        Path source = directory.resolve("source");
        Path first = write(source.resolve("phone-a/photo.jpg"), new byte[]{1, 2, 3});
        Path second = write(source.resolve("phone-b/photo.jpg"), new byte[]{4, 5, 6});

        runSync(source);

        assertEquals(2, backupFiles().size());
        assertEquals(2, contents.size());
        assertNotEquals(record(first).getTargetFilePath(), record(second).getTargetFilePath());
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(Paths.get(record(first).getTargetFilePath())));
        assertArrayEquals(Files.readAllBytes(second), Files.readAllBytes(Paths.get(record(second).getTargetFilePath())));
        System.out.println("Same-name distinct files preserved: " + backupFiles());
    }

    @Test
    void missingRegisteredTargetIsRebuiltWithoutCreatingAnotherSourceRecord() throws IOException {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Long sourceId = record(photo).getId();
        Long contentId = record(photo).getContentId();
        Files.delete(Paths.get(record(photo).getTargetFilePath()));

        runSync(source);

        assertEquals(1, backupFiles().size());
        assertEquals(1, contents.size());
        assertEquals(1, sources.size());
        assertEquals(sourceId, record(photo).getId());
        assertEquals(contentId, record(photo).getContentId());
        assertTrue(fingerprints.matches(Paths.get(record(photo).getTargetFilePath()), fingerprints.fingerprint(photo)));
        System.out.println("Missing backup rebuilt using source ID: " + sourceId);
    }

    @Test
    void changedContentAtSameSourcePathIsBackedUpAndKeepsSourceId() throws IOException {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Long sourceId = record(photo).getId();
        Long oldContentId = record(photo).getContentId();
        Path oldTarget = Paths.get(record(photo).getTargetFilePath());
        Files.write(photo, new byte[]{4, 5, 6});
        Files.setLastModifiedTime(photo, FileTime.fromMillis(record(photo).getSourceLastModified() + 2000));

        runSync(source);

        assertEquals(1, sources.size());
        assertEquals(sourceId, record(photo).getId());
        assertNotEquals(oldContentId, record(photo).getContentId());
        assertEquals(2, backupFiles().size());
        assertEquals(2, contents.size());
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(oldTarget));
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(Paths.get(record(photo).getTargetFilePath())));
        System.out.println("Changed source was reprocessed with source ID: " + sourceId);
    }

    @Test
    void failedSourceRecordIsUpdatedOnRetryRatherThanInsertedAgain() throws IOException {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        Media failed = new Media();
        failed.setId(99L);
        failed.setSourceDirPath(photo.toAbsolutePath().toString());
        failed.setFilename(photo.getFileName().toString());
        failed.setStatus(SyncStatusEnum.FAILED_COPY_FAILED);
        sources.put(failed.getSourceDirPath(), failed);

        runSync(source);

        assertEquals(1, sources.size());
        assertEquals(99L, record(photo).getId());
        assertEquals(SyncStatusEnum.SUCCESS, record(photo).getStatus());
        assertNotNull(record(photo).getContentId());
        assertEquals(0, nextSourceId.get());
        assertEquals(1, backupFiles().size());
        System.out.println("Failed source ID 99 was updated successfully");
    }

    @Test
    void sameSizeCorruptedTargetIsNotReused() throws IOException {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Path corrupted = Paths.get(record(photo).getTargetFilePath());
        Long contentId = record(photo).getContentId();
        Files.write(corrupted, new byte[]{4, 5, 6});

        runSync(source, true);

        Path repaired = Paths.get(record(photo).getTargetFilePath());
        assertNotEquals(corrupted, repaired);
        assertTrue(fingerprints.matches(repaired, fingerprints.fingerprint(photo)));
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(corrupted));
        assertEquals(contentId, record(photo).getContentId());
        assertEquals(1, contents.size());
        assertEquals(2, backupFiles().size());
        assertEquals(repaired.toString(), contents.values().iterator().next().getTargetFilePath());
        System.out.println("Corrupted target preserved; valid content index now points to: " + repaired);
    }

    @Test
    void backfilledSourceCachesAttributesWithoutChangingHistoricalPathOrStatus() throws Exception {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Media existing = record(photo);
        String canonicalPath = existing.getTargetFilePath();
        Path historical = write(target.resolve("historical/photo-copy.jpg"), new byte[]{1, 2, 3});
        existing.setTargetFilePath(historical.toString());
        existing.setSourceFileSize(null);
        existing.setSourceLastModified(null);
        when(mediaInfo.getCreateDate(anyString())).thenReturn(null);
        clearInvocations(fingerprints, mediaInfo, mediaRepository, mediaService, contentRepository);

        runSync(source);

        assertEquals(historical.toString(), existing.getTargetFilePath());
        assertEquals(SyncStatusEnum.SUCCESS, existing.getStatus());
        assertEquals(canonicalPath, contents.values().iterator().next().getTargetFilePath());
        assertEquals(Files.size(photo), existing.getSourceFileSize());
        assertEquals(Files.getLastModifiedTime(photo).toMillis(), existing.getSourceLastModified());
        verify(fingerprints).fingerprint(photo);
        verify(mediaInfo, never()).getCreateDate(anyString());
        verify(mediaService).save(same(existing));
        clearInvocations(fingerprints, mediaInfo, mediaRepository, mediaService, contentRepository);

        runSync(source);

        assertEquals(historical.toString(), existing.getTargetFilePath());
        assertEquals(SyncStatusEnum.SUCCESS, existing.getStatus());
        verify(fingerprints, never()).fingerprint(any(Path.class));
        verify(fingerprints, never()).matches(any(Path.class), any());
        verify(fingerprints, never()).copyVerified(any(Path.class), any(Path.class), any());
        verify(mediaInfo, never()).getCreateDate(anyString());
        verify(mediaService, never()).save(any(Media.class));
        verify(mediaRepository, never()).save(any(Media.class));
        verify(contentRepository, never()).saveAndFlush(any(MediaContent.class));
        System.out.println("Backfilled source preserved historical path/status and subsequent sync skipped all content reads and writes");
    }

    @Test
    void missingSourceCacheDoesNotTrustCurrentSourceAttributesWithoutHashing() throws IOException {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Media existing = record(photo);
        Long sourceId = existing.getId();
        Long previousContentId = existing.getContentId();
        long originalModified = Files.getLastModifiedTime(photo).toMillis();
        existing.setSourceFileSize(null);
        existing.setSourceLastModified(null);
        Files.write(photo, new byte[]{4, 5, 6});
        Files.setLastModifiedTime(photo, FileTime.fromMillis(originalModified));
        clearInvocations(fingerprints);

        runSync(source);

        verify(fingerprints).fingerprint(photo);
        assertEquals(sourceId, record(photo).getId());
        assertNotEquals(previousContentId, record(photo).getContentId());
        assertEquals(2, contents.size());
        assertEquals(2, backupFiles().size());
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(Paths.get(record(photo).getTargetFilePath())));
        System.out.println("Uncached historical source was hashed before current attributes became trusted cache");
    }

    @Test
    void missingCanonicalTargetIsRestoredFromHistoricalCopyWithoutChangingSourceHistory() throws Exception {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Media existing = record(photo);
        Long sourceId = existing.getId();
        Long contentId = existing.getContentId();
        Path canonical = Paths.get(existing.getTargetFilePath());
        Path historical = write(target.resolve("historical/photo-copy.jpg"), new byte[]{1, 2, 3});
        existing.setTargetFilePath(historical.toString());
        existing.setSourceFileSize(null);
        existing.setSourceLastModified(null);
        Files.delete(canonical);
        when(mediaInfo.getCreateDate(anyString())).thenThrow(new IOException("Date extraction must not run for unchanged content"));
        clearInvocations(fingerprints, mediaInfo);

        runSync(source);

        assertEquals(1, sources.size());
        assertEquals(sourceId, existing.getId());
        assertEquals(contentId, existing.getContentId());
        assertEquals(historical.toString(), existing.getTargetFilePath());
        assertEquals(SyncStatusEnum.SUCCESS, existing.getStatus());
        assertEquals(1, contents.size());
        assertEquals(historical.toString(), contents.values().iterator().next().getTargetFilePath());
        assertEquals(1, backupFiles().size());
        assertFalse(Files.exists(canonical));
        assertArrayEquals(Files.readAllBytes(photo), Files.readAllBytes(historical));
        assertEquals(Files.size(photo), existing.getSourceFileSize());
        assertEquals(Files.getLastModifiedTime(photo).toMillis(), existing.getSourceLastModified());
        verify(fingerprints).fingerprint(photo);
        verify(fingerprints).matches(eq(historical), any());
        verify(fingerprints, never()).copyVerified(any(Path.class), any(Path.class), any());
        verify(mediaInfo, never()).getCreateDate(anyString());
        System.out.println("Missing canonical target was restored from verified historical copy without copying or rewriting source history");
    }

    @Test
    void incrementalFastPathLeavesSameSizeCorruptionForExplicitVerification() throws Exception {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        runSync(source);
        Path targetFile = Paths.get(record(photo).getTargetFilePath());
        Files.write(targetFile, new byte[]{4, 5, 6});
        clearInvocations(fingerprints, mediaInfo, mediaRepository, mediaService);

        runSync(source);

        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(targetFile));
        assertEquals(1, backupFiles().size());
        verify(fingerprints, never()).fingerprint(any(Path.class));
        verify(fingerprints, never()).matches(any(Path.class), any());
        verify(mediaInfo, never()).getCreateDate(anyString());
        verify(mediaRepository, never()).save(any(Media.class));
        verify(mediaService, never()).save(any(Media.class));
        System.out.println("Incremental sync checks attributes only; same-size target corruption requires explicit full verification");
    }

    @Test
    void concurrentStartsWithIdenticalContentProduceOneBackup() throws Exception {
        Path firstSource = directory.resolve("source-a");
        Path secondSource = directory.resolve("source-b");
        Path first = write(firstSource.resolve("first.jpg"), new byte[]{1, 2, 3});
        Path second = write(secondSource.resolve("second.jpg"), new byte[]{1, 2, 3});
        ExecutorService threads = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<?> one = threads.submit(() -> runTogether(firstSource, ready, start));
            Future<?> two = threads.submit(() -> runTogether(secondSource, ready, start));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            one.get(5, TimeUnit.SECONDS);
            two.get(5, TimeUnit.SECONDS);
        } finally {
            start.countDown();
            threads.shutdownNow();
        }

        assertEquals(1, backupFiles().size());
        assertEquals(1, contents.size());
        assertEquals(2, sources.size());
        assertEquals(record(first).getContentId(), record(second).getContentId());
        System.out.println("Concurrent starts produced one content entry and two source records");
    }

    @Test
    void retryAfterDatabaseFailureReusesAlreadyCopiedCollisionFile() throws IOException {
        Path source = directory.resolve("source");
        Path photo = write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        Path collision = write(target.resolve("2026/11/photo.jpg"), new byte[]{4, 5, 6});
        AtomicBoolean failOnce = new AtomicBoolean(true);
        when(mediaRepository.save(any(Media.class))).thenAnswer(invocation -> {
            if (failOnce.getAndSet(false)) {
                contents.clear();
                throw new IllegalStateException("Simulated transaction rollback after copy");
            }
            return saveSource(invocation.getArgument(0));
        });

        assertThrows(IllegalStateException.class, () -> runSync(source));
        List<Path> copiedBeforeRetry = backupFiles();
        assertEquals(2, copiedBeforeRetry.size());
        assertTrue(sources.isEmpty());
        assertTrue(contents.isEmpty());

        runSync(source);

        assertEquals(new HashSet<>(copiedBeforeRetry), new HashSet<>(backupFiles()));
        assertEquals(1, sources.size());
        assertEquals(1, contents.size());
        assertNotEquals(collision.toString(), record(photo).getTargetFilePath());
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(collision));
        assertTrue(fingerprints.matches(Paths.get(record(photo).getTargetFilePath()), fingerprints.fingerprint(photo)));
        System.out.println("Retry after database rollback reused copied collision path: " + record(photo).getTargetFilePath());
    }

    @Test
    void interruptedCallerWaitsForRunningWorkerBeforeReturning() throws Exception {
        Path source = directory.resolve("source");
        write(source.resolve("photo.jpg"), new byte[]{1, 2, 3});
        FileFingerprintHelper blockingFingerprints = spy(new FileFingerprintHelper());
        CountDownLatch copying = new CountDownLatch(1);
        CountDownLatch releaseCopy = new CountDownLatch(1);
        CountDownLatch callerExited = new CountDownLatch(1);
        AtomicBoolean interruptedAtExit = new AtomicBoolean();
        AtomicReference<Throwable> outcome = new AtomicReference<>();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        doAnswer(invocation -> {
            copying.countDown();
            if (!releaseCopy.await(5, TimeUnit.SECONDS)) {
                throw new IOException("Test did not release copy worker in time");
            }
            return invocation.callRealMethod();
        }).when(blockingFingerprints).copyVerified(any(Path.class), any(Path.class), any());
        doAnswer(invocation -> {
            worker.execute(invocation.getArgument(0));
            return null;
        }).when(executor).execute(any(Runnable.class));
        MediaContentService contentService = new MediaContentService(contentRepository, mediaRepository, blockingFingerprints);
        sync = new SyncHelper(mediaService, mediaInfo, executor, contentService, blockingFingerprints);
        Thread caller = new Thread(() -> {
            try {
                runSync(source);
            } catch (Throwable failure) {
                outcome.set(failure);
            } finally {
                interruptedAtExit.set(Thread.currentThread().isInterrupted());
                callerExited.countDown();
            }
        }, "interrupted-backup-caller");

        try {
            caller.start();
            assertTrue(copying.await(5, TimeUnit.SECONDS));
            caller.interrupt();
            caller.join(200);
            assertTrue(caller.isAlive(), "start must wait while the submitted worker is still copying");
            assertEquals(1, callerExited.getCount());

            releaseCopy.countDown();
            assertTrue(callerExited.await(5, TimeUnit.SECONDS));
            caller.join(1000);
            assertFalse(caller.isAlive());
            assertTrue(interruptedAtExit.get());
            assertTrue(outcome.get() instanceof IllegalStateException);
            assertEquals(1, backupFiles().size());
            assertTrue(sources.isEmpty());
            assertTrue(contents.isEmpty());
        } finally {
            releaseCopy.countDown();
            caller.join(1000);
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        }
        doAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        runSync(source);
        assertEquals(1, backupFiles().size());
        assertEquals(1, sources.size());
        assertEquals(1, contents.size());
        System.out.println("Interrupted caller waited for the active worker and retained its interrupted flag");
    }

    private void runTogether(Path source, CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        try {
            if (!start.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent test did not start in time");
            }
            runSync(source);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void runSync(Path source) {
        runSync(source, false);
    }

    private void runSync(Path source, boolean forceHash) {
        sync.start(source.toString(), target.toString(), directory.resolve("uncategorized").toString(),
                null, null, MediaTypeEnum.ALL, forceHash);
    }

    private Path write(Path path, byte[] content) throws IOException {
        Files.createDirectories(path.getParent());
        return Files.write(path, content);
    }

    private Media record(Path source) {
        return sources.get(source.toAbsolutePath().toString());
    }

    private Media saveSource(Media media) {
        Media previous = sources.get(media.getSourceDirPath());
        if (previous != null && !previous.getId().equals(media.getId())) {
            throw new IllegalStateException("Duplicate source record attempted");
        }
        if (media.getId() == null) {
            media.setId(nextSourceId.incrementAndGet());
        }
        sources.put(media.getSourceDirPath(), media);
        return media;
    }

    private List<Path> backupFiles() throws IOException {
        try (Stream<Path> files = Files.walk(target)) {
            return files.filter(Files::isRegularFile).collect(Collectors.toList());
        }
    }
}
