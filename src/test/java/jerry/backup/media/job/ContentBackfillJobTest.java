package jerry.backup.media.job;

import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.data.Media;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.helper.FileFingerprintHelper;
import jerry.backup.media.repository.MediaRepository;
import jerry.backup.media.service.MediaContentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ContentBackfillJobTest {

    private MediaRepository repository;
    private MediaContentService service;
    private FileFingerprintHelper helper;
    private ContentBackfillJob job;

    @BeforeEach
    void setUp() {
        repository = mock(MediaRepository.class);
        service = mock(MediaContentService.class);
        helper = mock(FileFingerprintHelper.class);
        job = new ContentBackfillJob(repository, service, helper);
    }

    @Test
    void advancesCursorAndLimitsEligibleStatuses() throws IOException {
        Media first = media(7L, "first.jpg");
        Media second = media(11L, "second.jpg");
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(first))
                .thenReturn(Collections.singletonList(second))
                .thenReturn(Collections.emptyList());
        FileFingerprint fingerprint = new FileFingerprint("sha256", 10L);
        when(helper.fingerprint(any())).thenReturn(fingerprint);

        job.start(3, 1);

        ArgumentCaptor<Long> cursor = ArgumentCaptor.forClass(Long.class);
        ArgumentCaptor<Pageable> pages = ArgumentCaptor.forClass(Pageable.class);
        verify(repository, times(3)).findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(
                cursor.capture(), eq(Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME)), pages.capture());
        assertEquals(Arrays.asList(3L, 7L, 11L), cursor.getAllValues());
        assertEquals(0, pages.getValue().getPageNumber());
        assertEquals(1, pages.getValue().getPageSize());
        verify(service).registerAndLink(first, fingerprint, "first.jpg");
        verify(service).registerAndLink(second, fingerprint, "second.jpg");
        System.out.println("backfill cursor sequence: " + cursor.getAllValues());
    }

    @Test
    void continuesAfterUnreadableFileAndReportsFailure() throws IOException {
        Media missing = media(1L, "missing.jpg");
        Media valid = media(2L, "valid.jpg");
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Arrays.asList(missing, valid)).thenReturn(Collections.emptyList());
        when(helper.fingerprint(Paths.get("missing.jpg"))).thenThrow(new AccessDeniedException("missing.jpg"));
        FileFingerprint fingerprint = new FileFingerprint("sha256", 10L);
        when(helper.fingerprint(Paths.get("valid.jpg"))).thenReturn(fingerprint);
        when(repository.countByContentIdIsNullAndStatusIn(anyCollection())).thenReturn(1L);

        IOException error = assertThrows(IOException.class, () -> job.start(0, 100));

        verify(service, never()).registerAndLink(eq(missing), any(), any());
        verify(service).registerAndLink(valid, fingerprint, "valid.jpg");
        assertEquals("Content backfill finished with 1 failed records; fix errors and rerun from after-id=0", error.getMessage());
        System.out.println("backfill expected failure: " + error.getMessage());
    }

    @Test
    void missingTargetIsLoggedWithoutFailingOrChangingItsRecord() throws IOException {
        Media missing = media(1L, "missing.jpg");
        Media valid = media(2L, "valid.jpg");
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Arrays.asList(missing, valid)).thenReturn(Collections.emptyList());
        when(helper.fingerprint(Paths.get("missing.jpg"))).thenThrow(new NoSuchFileException("missing.jpg"));
        FileFingerprint fingerprint = new FileFingerprint("sha256", 10L);
        when(helper.fingerprint(Paths.get("valid.jpg"))).thenReturn(fingerprint);
        when(repository.countByContentIdIsNullAndStatusIn(anyCollection())).thenReturn(1L);

        job.start(0, 100);

        verify(service, never()).registerAndLink(eq(missing), any(), any());
        verify(service).registerAndLink(valid, fingerprint, "valid.jpg");
        assertNull(missing.getContentId());
        assertEquals(SyncStatusEnum.SUCCESS, missing.getStatus());
        assertEquals("missing.jpg", missing.getTargetFilePath());
        System.out.println("Missing target remains unlinked and does not block other backfill records");
    }

    @Test
    void emptyBatchDoesNotTouchFiles() throws IOException {
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Collections.emptyList());

        job.start(0, 100);

        verifyNoInteractions(helper, service);
    }

    @Test
    void rejectsInvalidCursorAndBatchSize() {
        assertThrows(IllegalArgumentException.class, () -> job.start(-1, 100));
        assertThrows(IllegalArgumentException.class, () -> job.start(0, 0));
        assertThrows(IllegalArgumentException.class, () -> job.start(0, 1001));
        verifyNoInteractions(repository, helper, service);
    }

    private Media media(long id, String path) {
        Media media = new Media();
        media.setId(id);
        media.setTargetFilePath(path);
        media.setStatus(SyncStatusEnum.SUCCESS);
        return media;
    }
}
