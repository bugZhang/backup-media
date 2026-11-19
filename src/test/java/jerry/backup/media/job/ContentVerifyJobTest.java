package jerry.backup.media.job;

import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.data.Media;
import jerry.backup.media.data.MediaContent;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.helper.FileFingerprintHelper;
import jerry.backup.media.repository.MediaContentRepository;
import jerry.backup.media.repository.MediaRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class ContentVerifyJobTest {

    @TempDir
    Path directory;

    private MediaRepository mediaRepository;
    private MediaContentRepository contentRepository;
    private FileFingerprintHelper fingerprintHelper;
    private ContentVerifyJob job;
    private final Map<Long, MediaContent> indexedContents = new HashMap<>();

    @BeforeEach
    void setUp() {
        mediaRepository = mock(MediaRepository.class);
        contentRepository = mock(MediaContentRepository.class);
        fingerprintHelper = spy(new FileFingerprintHelper());
        when(contentRepository.findByIdGreaterThanOrderByIdAsc(anyLong(), any())).thenReturn(Collections.emptyList());
        when(contentRepository.findAllById(any())).thenAnswer(invocation -> {
            Iterable<Long> ids = invocation.getArgument(0);
            List<MediaContent> result = new ArrayList<>();
            for (Long id : ids) {
                MediaContent content = indexedContents.get(id);
                if (content != null) {
                    result.add(content);
                }
            }
            return result;
        });
        when(mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                anyLong(), anyCollection(), any())).thenReturn(Collections.emptyList());
        job = new ContentVerifyJob(mediaRepository, contentRepository, fingerprintHelper);
    }

    @AfterEach
    void neverMutatesDatabase() {
        verify(mediaRepository, never()).save(any());
        verify(contentRepository, never()).save(any());
        verify(contentRepository, never()).saveAndFlush(any());
        verify(contentRepository, never()).findById(any());
    }

    @Test
    void verifiesSourcesAndAllIndexedContentsIncludingUnreferencedBackups() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        Path target = Files.copy(source, directory.resolve("target.jpg"));
        Path historical = Files.write(directory.resolve("historical.jpg"), new byte[]{4, 5, 6});
        MediaContent content = content(7, target);
        MediaContent old = content(11, historical);
        when(contentRepository.findByIdGreaterThanOrderByIdAsc(anyLong(), any()))
                .thenReturn(Collections.singletonList(content))
                .thenReturn(Collections.singletonList(old)).thenReturn(Collections.emptyList());
        sources(media(19, source, content.getId()));

        job.start();

        ArgumentCaptor<Long> cursor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Pageable> pages = ArgumentCaptor.forClass(Pageable.class);
        verify(contentRepository, times(3)).findByIdGreaterThanOrderByIdAsc(cursor.capture(), pages.capture());
        assertEquals(Arrays.asList(0L, 7L, 11L), cursor.getAllValues());
        assertEquals(0, pages.getValue().getPageNumber());
        assertEquals(100, pages.getValue().getPageSize());
        verify(mediaRepository, times(2)).findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(anyLong(),
                eq(Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME)), any());
        assertTrue(Files.exists(historical));
        System.out.println("Verification covered sources and unreferenced historical content using cursor batches");
    }

    @Test
    void detectsSameSizeBackupCorruptionWithoutChangingFiles() throws IOException {
        Path target = Files.write(directory.resolve("target.jpg"), new byte[]{1, 2, 3});
        MediaContent content = content(1, target);
        contents(content);
        Files.write(target, new byte[]{4, 5, 6});

        IOException error = assertThrows(IOException.class, job::start);

        assertEquals("Content verification finished with 1 failed checks", error.getMessage());
        assertEquals(4, Files.readAllBytes(target)[0]);
        System.out.println("Same-size corrupted backup was reported without rewriting it");
    }

    @Test
    void detectsSourceChangesEvenWhenBackupIsValid() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        Path target = Files.copy(source, directory.resolve("target.jpg"));
        MediaContent content = content(1, target);
        contents(content);
        sources(media(2, source, content.getId()));
        Files.write(source, new byte[]{4, 5, 6});

        IOException error = assertThrows(IOException.class, job::start);

        assertEquals("Content verification finished with 1 failed checks", error.getMessage());
        assertEquals(1, Files.readAllBytes(target)[0]);
        System.out.println("Source drift was detected independently of valid backup content");
    }

    @Test
    void missingSourcesAndTargetsAreLoggedWithoutFailing() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        Path target = Files.copy(source, directory.resolve("target.jpg"));
        MediaContent content = content(1, target);
        contents(content);
        sources(media(2, source, content.getId()));
        Files.delete(source);
        Files.delete(target);

        job.start();

        assertTrue(Files.notExists(target));
        assertTrue(Files.notExists(source));
        System.out.println("Missing source and target were only reported; no records or files were created");
    }

    @Test
    void reportsBrokenContentLinks() {
        sources(media(1, directory.resolve("source.jpg"), 99L));

        IOException error = assertThrows(IOException.class, job::start);

        assertEquals("Content verification finished with 1 failed checks", error.getMessage());
        System.out.println("Broken content association was reported as a failed verification");
    }

    @Test
    void unreadableFileIsAFailureRatherThanAMissingFile() throws IOException {
        Path target = Files.write(directory.resolve("target.jpg"), new byte[]{1, 2, 3});
        contents(content(1, target));
        doThrow(new AccessDeniedException(target.toString())).when(fingerprintHelper).fingerprint(target);

        IOException error = assertThrows(IOException.class, job::start);

        assertEquals("Content verification finished with 1 failed checks", error.getMessage());
        System.out.println("Access denied was treated as verification failure");
    }

    @Test
    void interruptedTaskStopsWithoutClearingTheFlag() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(IOException.class, job::start);
            assertTrue(Thread.currentThread().isInterrupted());
            verifyNoInteractions(mediaRepository, contentRepository);
        } finally {
            Thread.interrupted();
        }
        System.out.println("Interrupted verification stopped before reading the index and preserved cancellation");
    }

    @Test
    void reloadsContentForEachSourceBatchUsingSourceCursor() throws IOException {
        Path first = Files.write(directory.resolve("first.jpg"), new byte[]{1, 2, 3});
        Path second = Files.copy(first, directory.resolve("second.jpg"));
        MediaContent content = content(7, Files.copy(first, directory.resolve("target.jpg")));
        contents(content);
        when(mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(media(10, first, content.getId())))
                .thenReturn(Collections.singletonList(media(20, second, content.getId())))
                .thenReturn(Collections.emptyList());

        job.start();

        ArgumentCaptor<Long> cursor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Pageable> pages = ArgumentCaptor.forClass(Pageable.class);
        verify(mediaRepository, times(3)).findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                cursor.capture(), anyCollection(), pages.capture());
        assertEquals(Arrays.asList(0L, 10L, 20L), cursor.getAllValues());
        for (Pageable page : pages.getAllValues()) {
            assertEquals(0, page.getPageNumber());
            assertEquals(100, page.getPageSize());
        }
        verify(contentRepository, times(2)).findAllById(argThat(ids -> contentIds(ids).equals(Collections.singletonList(7L))));
        verify(fingerprintHelper).fingerprint(first);
        verify(fingerprintHelper).fingerprint(second);
        System.out.println("Each source cursor batch reloaded its own content indices: " + cursor.getAllValues());
    }

    @Test
    void deduplicatesContentIdsWithinOneSourceBatch() throws IOException {
        Path first = Files.write(directory.resolve("first.jpg"), new byte[]{1, 2, 3});
        Path second = Files.copy(first, directory.resolve("second.jpg"));
        Path third = Files.write(directory.resolve("third.jpg"), new byte[]{4, 5, 6});
        MediaContent shared = content(7, Files.copy(first, directory.resolve("shared-target.jpg")));
        MediaContent separate = content(9, Files.copy(third, directory.resolve("separate-target.jpg")));
        when(contentRepository.findByIdGreaterThanOrderByIdAsc(anyLong(), any()))
                .thenReturn(Arrays.asList(shared, separate)).thenReturn(Collections.emptyList());
        when(mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                anyLong(), anyCollection(), any()))
                .thenReturn(Arrays.asList(media(10, first, 7L), media(11, second, 7L), media(12, third, 9L)))
                .thenReturn(Collections.emptyList());

        job.start();

        verify(contentRepository).findAllById(argThat(ids -> {
            List<Long> values = contentIds(ids);
            return values.size() == 2 && values.containsAll(Arrays.asList(7L, 9L));
        }));
        verify(contentRepository, times(1)).findAllById(any());
        verify(fingerprintHelper).fingerprint(first);
        verify(fingerprintHelper).fingerprint(second);
        verify(fingerprintHelper).fingerprint(third);
        System.out.println("Three source records sharing content used one batch query with two distinct IDs");
    }

    @Test
    void missingContentInLaterBatchDoesNotReuseEarlierFingerprint() throws IOException {
        Path first = Files.write(directory.resolve("first.jpg"), new byte[]{1, 2, 3});
        Path second = Files.copy(first, directory.resolve("second.jpg"));
        MediaContent content = content(7, Files.copy(first, directory.resolve("target.jpg")));
        contents(content);
        when(mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(media(10, first, content.getId())))
                .thenReturn(Collections.singletonList(media(20, second, content.getId())))
                .thenReturn(Collections.emptyList());
        doReturn(Collections.singletonList(content), Collections.emptyList()).when(contentRepository).findAllById(any());

        IOException error = assertThrows(IOException.class, job::start);

        assertEquals("Content verification finished with 1 failed checks", error.getMessage());
        verify(contentRepository, times(2)).findAllById(any());
        verify(fingerprintHelper).fingerprint(first);
        verify(fingerprintHelper, never()).fingerprint(second);
        System.out.println("Missing content in the next source batch was reported without using an earlier fingerprint");
    }

    @Test
    void invalidIndicesAreNotUsedAsSourceFingerprints() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        MediaContent missingHash = content(7, Files.copy(source, directory.resolve("missing-hash.jpg")));
        MediaContent missingSize = content(9, Files.copy(source, directory.resolve("missing-size.jpg")));
        missingHash.setContentSha256(null);
        missingSize.setFileSize(null);
        when(contentRepository.findByIdGreaterThanOrderByIdAsc(anyLong(), any()))
                .thenReturn(Arrays.asList(missingHash, missingSize)).thenReturn(Collections.emptyList());
        when(mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(
                anyLong(), anyCollection(), any()))
                .thenReturn(Arrays.asList(media(10, source, 7L), media(11, source, 9L)))
                .thenReturn(Collections.emptyList());
        clearInvocations(fingerprintHelper);

        IOException error = assertThrows(IOException.class, job::start);

        assertEquals("Content verification finished with 4 failed checks", error.getMessage());
        verify(contentRepository).findAllById(any());
        verifyNoInteractions(fingerprintHelper);
        System.out.println("Null hash and size indices failed both index and source association checks without hashing files");
    }

    private void contents(MediaContent content) {
        when(contentRepository.findByIdGreaterThanOrderByIdAsc(anyLong(), any()))
                .thenReturn(Collections.singletonList(content)).thenReturn(Collections.emptyList());
    }

    private void sources(Media media) {
        when(mediaRepository.findByIdGreaterThanAndContentIdIsNotNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(media)).thenReturn(Collections.emptyList());
    }

    private MediaContent content(long id, Path path) throws IOException {
        FileFingerprint fingerprint = fingerprintHelper.fingerprint(path);
        MediaContent content = new MediaContent();
        content.setId(id);
        content.setTargetFilePath(path.toString());
        content.setContentSha256(fingerprint.getSha256());
        content.setFileSize(fingerprint.getFileSize());
        indexedContents.put(id, content);
        return content;
    }

    private List<Long> contentIds(Iterable<Long> ids) {
        List<Long> result = new ArrayList<>();
        ids.forEach(result::add);
        return result;
    }

    private Media media(long id, Path path, Long contentId) {
        Media media = new Media();
        media.setId(id);
        media.setSourceDirPath(path.toString());
        media.setContentId(contentId);
        media.setStatus(SyncStatusEnum.SUCCESS);
        return media;
    }
}
