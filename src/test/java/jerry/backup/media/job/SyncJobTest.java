package jerry.backup.media.job;

import jerry.backup.media.config.BackupConfiguration;
import jerry.backup.media.data.Media;
import jerry.backup.media.enums.MediaTypeEnum;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.helper.SyncHelper;
import jerry.backup.media.helper.ToolExecutor;
import jerry.backup.media.repository.MediaRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SyncJobTest {

    private MediaRepository repository;
    private SyncHelper helper;
    private SyncJob job;
    @TempDir Path directory;

    @BeforeEach
    void setUp() {
        repository = mock(MediaRepository.class);
        helper = mock(SyncHelper.class);
        BackupConfiguration configuration = new BackupConfiguration();
        configuration.setSourcePath("source");
        configuration.setTargetPath("target");
        configuration.setUncategorizedPath("uncategorized");
        job = new SyncJob(configuration, helper, mock(ToolExecutor.class), repository);
    }

    @Test
    void missingHistoricalTargetsDoNotBlockSyncAndCursorStillAdvances() {
        Media first = media(5L, directory.resolve("missing-first.jpg"));
        Media second = media(8L, directory.resolve("missing-second.jpg"));
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(first))
                .thenReturn(Collections.singletonList(second))
                .thenReturn(Collections.emptyList());

        job.start();

        ArgumentCaptor<Long> cursor = ArgumentCaptor.forClass(Long.class);
        verify(repository, times(3)).findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(
                cursor.capture(), eq(Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME)), any());
        assertEquals(Arrays.asList(0L, 5L, 8L), cursor.getAllValues());
        verify(helper).start("source", "target", "uncategorized", null, null, MediaTypeEnum.ALL, false);
        System.out.println("Missing historical targets were logged and sync continued; cursor=" + cursor.getAllValues());
    }

    @Test
    void existingUnlinkedHistoricalTargetStillRequiresBackfill() throws IOException {
        Path existing = Files.write(directory.resolve("existing.jpg"), new byte[]{1});
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(media(1L, existing))).thenReturn(Collections.emptyList());

        IllegalStateException exception = assertThrows(IllegalStateException.class, job::start);

        assertEquals("Run backfill before sync; existing unlinked successful records: 1", exception.getMessage());
        verifyNoInteractions(helper);
        System.out.println("Existing historical target still blocks sync until backfill completes");
    }

    @Test
    void invalidHistoricalPathIsNotClassifiedAsMissing() {
        Media invalid = media(1L, directory.resolve("invalid.jpg"));
        invalid.setTargetFilePath("invalid\u0000path");
        when(repository.findByIdGreaterThanAndContentIdIsNullAndStatusInOrderByIdAsc(anyLong(), anyCollection(), any()))
                .thenReturn(Collections.singletonList(invalid));

        assertThrows(IllegalStateException.class, job::start);

        verifyNoInteractions(helper);
        System.out.println("Invalid filesystem path is an inspection failure, not a missing target");
    }

    private Media media(long id, Path target) {
        Media media = new Media();
        media.setId(id);
        media.setTargetFilePath(target.toString());
        media.setStatus(SyncStatusEnum.SUCCESS);
        return media;
    }
}
