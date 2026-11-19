package jerry.backup.media.service;

import jerry.backup.media.data.FileFingerprint;
import jerry.backup.media.data.Media;
import jerry.backup.media.data.MediaContent;
import jerry.backup.media.enums.MediaTypeEnum;
import jerry.backup.media.enums.SyncStatusEnum;
import jerry.backup.media.helper.BackupTaskLock;
import jerry.backup.media.helper.FileFingerprintHelper;
import jerry.backup.media.job.ContentBackfillJob;
import jerry.backup.media.job.SyncJob;
import jerry.backup.media.repository.MediaContentRepository;
import jerry.backup.media.repository.MediaRepository;
import jerry.xtool.utils.StringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.util.ReflectionTestUtils;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;

import javax.sql.DataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "backup.test.mysql", matches = "true")
@ContextConfiguration(initializers = ContentPersistenceTest.IsolatedDatabaseOnly.class)
@SpringBootTest(properties = {
        "spring.datasource.url=${backup.test.jdbc-url}",
        "spring.datasource.username=root",
        "spring.datasource.password=",
        "spring.datasource.driver-class-name=com.mysql.cj.jdbc.Driver",
        "spring.jpa.hibernate.ddl-auto=none",
        "spring.flyway.enabled=true",
        "spring.flyway.locations=classpath:db/migration"
})
class ContentPersistenceTest {

    @Autowired private MediaRepository mediaRepository;
    @Autowired private MediaContentRepository contentRepository;
    @Autowired private MediaContentService contentService;
    @Autowired private FileFingerprintHelper fingerprintHelper;
    @Autowired private ContentBackfillJob backfillJob;
    @Autowired private SyncJob syncJob;
    @Autowired private BackupTaskLock taskLock;
    @Autowired private DataSource dataSource;
    @TempDir Path directory;

    @BeforeEach
    void clearIsolatedDatabase() {
        mediaRepository.deleteAll();
        contentRepository.deleteAll();
    }

    @Test
    void identicalFilesShareContentButPreserveHistoricalPaths() throws Exception {
        Path first = Files.write(directory.resolve("first.jpg"), new byte[]{1, 2, 3});
        Path second = Files.copy(first, directory.resolve("renamed.jpg"));
        Media left = media(first, SyncStatusEnum.SUCCESS);
        Media right = media(second, SyncStatusEnum.FAILED_PARSE_FILENAME);
        FileFingerprint fingerprint = fingerprintHelper.fingerprint(first);
        MediaContent content = contentService.registerAndLink(left, fingerprint, first.toString());
        contentService.registerAndLink(right, fingerprint, second.toString());

        assertEquals(1, contentRepository.count());
        assertEquals(2, mediaRepository.count());
        assertEquals(content.getId(), mediaRepository.findById(right.getId()).get().getContentId());
        assertEquals(second.toString(), mediaRepository.findById(right.getId()).get().getTargetFilePath());
        System.out.println("Persisted two historical sources with one SHA-256 content record");
    }

    @Test
    void sourceConstraintFailureRollsBackNewContent() throws Exception {
        Path first = Files.write(directory.resolve("source.jpg"), new byte[]{1});
        contentService.registerAndLink(media(first, SyncStatusEnum.SUCCESS),
                fingerprintHelper.fingerprint(first), first.toString());
        Path different = Files.write(directory.resolve("different.jpg"), new byte[]{2});
        Media duplicateSource = media(first, SyncStatusEnum.SUCCESS);

        assertThrows(DataIntegrityViolationException.class, () -> contentService.registerAndLink(
                duplicateSource, fingerprintHelper.fingerprint(different), different.toString()));
        assertEquals(1, contentRepository.count());
        assertEquals(1, mediaRepository.count());
        System.out.println("Rejected source constraint conflict and rolled back content insert");
    }

    @Test
    void backfillUsesCursorAndCanBeRepeated() throws Exception {
        Path first = Files.write(directory.resolve("old.jpg"), new byte[]{4, 5});
        Path second = Files.copy(first, directory.resolve("old-copy.jpg"));
        mediaRepository.save(media(first, SyncStatusEnum.SUCCESS));
        mediaRepository.save(media(second, SyncStatusEnum.FAILED_PARSE_FILENAME));
        mediaRepository.save(media(directory.resolve("missing.jpg"), SyncStatusEnum.FAILED_COPY_FAILED));

        assertThrows(IllegalStateException.class, () -> syncJob.start());
        backfillJob.start(0, 1);
        backfillJob.start(0, 1);

        assertEquals(1, contentRepository.count());
        assertEquals(0, mediaRepository.countByContentIdIsNullAndStatusIn(
                Arrays.asList(SyncStatusEnum.SUCCESS, SyncStatusEnum.FAILED_PARSE_FILENAME)));
        assertEquals(3, mediaRepository.count());
        System.out.println("Backfilled two successful records in cursor batches, safely repeated; failed copies remain retryable");
    }

    @Test
    void missingCanonicalFileIsReplacedByValidHistoricalCopy() throws Exception {
        Path first = Files.write(directory.resolve("lost.jpg"), new byte[]{8, 9});
        Path replacement = Files.copy(first, directory.resolve("valid.jpg"));
        FileFingerprint fingerprint = fingerprintHelper.fingerprint(first);
        MediaContent original = contentService.registerAndLink(media(first, SyncStatusEnum.SUCCESS),
                fingerprint, first.toString());
        Files.delete(first);

        MediaContent repaired = contentService.registerAndLink(media(replacement, SyncStatusEnum.SUCCESS),
                fingerprint, replacement.toString());

        assertEquals(original.getId(), repaired.getId());
        assertEquals(replacement.toString(), contentService.findUsable(fingerprint).get().getTargetFilePath());
        assertEquals(1, contentRepository.count());
        System.out.println("Repaired missing canonical target using an independently verified historical copy");
    }

    @Test
    void databaseTaskLockRejectsAnotherConnectionAndCanBeReleased() throws Exception {
        try (BackupTaskLock.Handle ignored = taskLock.acquire()) {
            assertThrows(SQLException.class, () -> taskLock.acquire());
        }
        try (BackupTaskLock.Handle ignored = taskLock.acquire()) {
            assertNotNull(ignored);
        }
        System.out.println("MySQL task lock rejected a concurrent connection and was reusable after release");
    }

    @Test
    void lostDatabaseLockInterruptsOwnerAndFailsTask() throws Exception {
        BackupTaskLock.Handle handle = taskLock.acquire();
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            Long connectionId = jdbc.queryForObject(
                    "SELECT IS_USED_LOCK(CONCAT('backup-media:', MD5(DATABASE())))", Long.class);
            jdbc.execute("KILL " + connectionId);
            ReflectionTestUtils.invokeMethod(handle, "checkLock");
            assertTrue(Thread.currentThread().isInterrupted());
            Thread.interrupted();
            assertThrows(SQLException.class, handle::close);
            System.out.println("Killed lock connection; heartbeat interrupted task owner and rejected successful completion");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void schemaUpgradePreservesOldRowsWithNullableContentLink() {
        JdbcTemplate admin = new JdbcTemplate(dataSource);
        admin.execute("CREATE DATABASE backup_media_upgrade_test");
        try {
            String url = System.getProperty("backup.test.jdbc-url").replace("/backup_media_test?", "/backup_media_upgrade_test?");
            DriverManagerDataSource upgradeSource = new DriverManagerDataSource(url, "root", "");
            Flyway flyway = new Flyway();
            flyway.setDataSource(upgradeSource);
            flyway.setTarget(MigrationVersion.fromVersion("20260523153654"));
            flyway.migrate();
            JdbcTemplate jdbc = new JdbcTemplate(upgradeSource);
            jdbc.update("INSERT INTO media (filename, type, source_dir_path, target_file_path, source_dir_md5, status) "
                    + "VALUES ('old.jpg', 1, '/source/old.jpg', '/backup/old.jpg', 'old-path-md5', 1)");

            flyway.setTarget(MigrationVersion.LATEST);
            flyway.migrate();

            assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM media", Integer.class));
            assertEquals("/backup/old.jpg", jdbc.queryForObject("SELECT target_file_path FROM media", String.class));
            assertNull(jdbc.queryForObject("SELECT content_id FROM media", Long.class));
            assertNull(jdbc.queryForObject("SELECT source_file_size FROM media", Long.class));
            assertNull(jdbc.queryForObject("SELECT source_last_modified FROM media", Long.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM media_content", Integer.class));
            System.out.println("Upgraded an old schema with existing data; all original fields and files remain untouched");
        } finally {
            admin.execute("DROP DATABASE backup_media_upgrade_test");
        }
    }

    public static class IsolatedDatabaseOnly implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override
        public void initialize(ConfigurableApplicationContext context) {
            String url = context.getEnvironment().getProperty("backup.test.jdbc-url", "");
            if (!url.startsWith("jdbc:mysql://127.0.0.1:") || !url.contains("/backup_media_test?")) {
                throw new IllegalArgumentException("Persistence tests require a temporary localhost database named backup_media_test");
            }
        }
    }

    private Media media(Path target, SyncStatusEnum status) {
        Media media = new Media();
        media.setSourceDirPath(target.toString());
        media.setSourceDirMd5(StringUtils.toMD5(target.toString()));
        media.setFilename(target.getFileName().toString());
        media.setTargetFilePath(target.toString());
        media.setType(MediaTypeEnum.IMAGE);
        media.setStatus(status);
        return media;
    }
}
