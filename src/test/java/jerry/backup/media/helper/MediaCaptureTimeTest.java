package jerry.backup.media.helper;

import com.drew.imaging.ImageProcessingException;
import jerry.backup.media.config.BackupConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MediaCaptureTimeTest {

    @TempDir
    Path directory;

    private MediaMetadataDateReader reader;
    private MediaInfoHelper helper;

    @BeforeEach
    void setUp() {
        reader = mock(MediaMetadataDateReader.class);
        helper = helper("Asia/Shanghai");
    }

    @Test
    void metadataTakesPriorityOverConflictingFilename() throws Exception {
        Path photo = file("IMG_20240201.jpg");
        when(reader.read(any(File.class), any(ZoneId.class))).thenReturn(LocalDate.of(2024, 1, 31));

        assertArrayEquals(new int[]{2024, 1, 31}, helper.getCreateDate(photo.toString()));

        verify(reader).read(photo.toFile(), ZoneId.of("Asia/Shanghai"));
        System.out.println("Original capture metadata won over a conflicting filename date");
    }

    @Test
    void imageProcessingFailureFallsBackToFilename() throws Exception {
        Path photo = file("IMG_2024-02-29.jpg");
        when(reader.read(any(File.class), any(ZoneId.class)))
                .thenThrow(new ImageProcessingException("Unsupported or damaged metadata"));

        assertArrayEquals(new int[]{2024, 2, 29}, helper.getCreateDate(photo.toString()));

        System.out.println("Metadata parse failure did not prevent a valid filename fallback");
    }

    @Test
    void metadataIoFailureFallsBackToFilename() throws Exception {
        Path photo = file("VID_2024_01_31.mp4");
        when(reader.read(any(File.class), any(ZoneId.class))).thenThrow(new IOException("Metadata read failed"));

        assertArrayEquals(new int[]{2024, 1, 31}, helper.getCreateDate(photo.toString()));

        System.out.println("Metadata I/O failure still allowed an independently valid filename date");
    }

    @Test
    void filenameCalendarDatesStartAt2000AndRemainStrict() {
        assertArrayEquals(new int[3], helper.parseDateFromDateString("IMG_19991231.jpg"));
        assertArrayEquals(new int[3], helper.parseDateFromDateString("19991231_1.jpg"));
        assertArrayEquals(new int[]{2000, 1, 1}, helper.parseDateFromDateString("IMG_20000101.jpg"));
        assertArrayEquals(new int[]{2024, 2, 29}, helper.parseDateFromDateString("IMG_2024-02-29.jpg"));
        assertArrayEquals(new int[]{2024, 1, 31}, helper.parseDateFromDateString("VID_2024_01_31.mp4"));

        System.out.println("Filename dates retain the 2000 boundary and strict calendar validation");
    }

    @Test
    void rejectsInvalidMonthsDaysAndNonLeapDates() {
        assertArrayEquals(new int[3], helper.parseDateFromDateString("IMG_20241301.jpg"));
        assertArrayEquals(new int[3], helper.parseDateFromDateString("IMG_20240140.jpg"));
        assertArrayEquals(new int[3], helper.parseDateFromDateString("IMG_20230229.jpg"));
        assertArrayEquals(new int[3], helper.parseDateFromDateString("IMG_00000000.jpg"));

        System.out.println("Invalid calendar dates were rejected instead of becoming archive directory names");
    }

    @Test
    void rejectsFutureFilenameDates() {
        String tomorrow = LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(1).format(DateTimeFormatter.BASIC_ISO_DATE);

        assertArrayEquals(new int[3], helper.parseDateFromDateString("IMG_" + tomorrow + ".jpg"));

        System.out.println("Future filename date was rejected: " + tomorrow);
    }

    @Test
    void compactDateTimeIsNotMistakenForUnixTimestamp() throws Exception {
        Path video = file("VID_20240131203000.mp4");

        assertArrayEquals(new int[]{2024, 1, 31}, helper.getCreateDate(video.toString()));
        assertArrayEquals(new int[3], helper.parseDateFromDateString("VID_20240131246000.mp4"));

        System.out.println("A complete 14-digit calendar datetime was recognized and its clock fields validated");
    }

    @Test
    void recognizesCommonCompactFilenameLengthsWithoutMetadata() throws Exception {
        String[] names = {
                "IMG_20190826.jpg",
                "IMG_201908261230.jpg",
                "VID_20190826123456.mp4",
                "20190826123456789.jpg",
                "IMG_20190826123456000.jpg",
                "IMG_20190826123456999.jpg"
        };
        for (String name : names) {
            assertArrayEquals(new int[]{2019, 8, 26}, helper.getCreateDate(file(name).toString()), name);
        }

        System.out.println("8, 12, 14 and 17 digit calendar names retain August 26, including millisecond endpoints");
    }

    @Test
    void rejectsInvalidCompactHoursMinutesAndSecondsWithoutMetadata() throws Exception {
        String[] names = {
                "IMG_201908262560.jpg",
                "IMG_201908261260.jpg",
                "VID_20190826240000.mp4",
                "IMG_20190826240000000.jpg",
                "IMG_20190826126056789.jpg",
                "IMG_20190826123460789.jpg"
        };
        for (String name : names) {
            assertNull(helper.getCreateDate(file(name).toString()), name);
        }

        System.out.println("Compact HHmm, HHmmss and HHmmssSSS reject invalid clock fields rather than retaining date prefixes");
    }

    @Test
    void unsupportedCompactLengthsAreNotTruncated() throws Exception {
        String[] names = {
                "IMG_20190826123.jpg",
                "IMG_201908261234567.jpg",
                "IMG_2019082612345678.jpg",
                "IMG_201908261234567890.jpg"
        };
        for (String name : names) {
            assertNull(helper.getCreateDate(file(name).toString()), name);
        }

        System.out.println("11, 15, 16 and 18 digit names do not silently lose trailing digits");
    }

    @Test
    void secondsAndMillisecondsRespectConfiguredArchiveTimeZone() throws Exception {
        Instant captured = Instant.parse("2020-01-31T20:30:00Z");
        Path seconds = file("IMG_" + captured.getEpochSecond() + ".jpg");
        Path milliseconds = file("mmexport" + (captured.toEpochMilli() + 345) + ".jpg");
        MediaInfoHelper utc = helper("UTC");

        assertArrayEquals(new int[]{2020, 2, 1}, helper.getCreateDate(seconds.toString()));
        assertArrayEquals(new int[]{2020, 2, 1}, helper.getCreateDate(milliseconds.toString()));
        assertArrayEquals(new int[]{2020, 1, 31}, utc.getCreateDate(seconds.toString()));
        assertArrayEquals(new int[]{2020, 1, 31}, utc.getCreateDate(milliseconds.toString()));

        System.out.println("Second and millisecond timestamps agree; explicit archive zone controls UTC date boundaries");
    }

    @Test
    void longNumericIdentifiersAreNotTruncatedIntoTimestamps() throws Exception {
        Path photo = file("IMG_1580502600123456.jpg");
        Path embeddedIdentifier = file("invoice_1580502600.jpg");

        assertNull(helper.getCreateDate(photo.toString()));
        assertNull(helper.getCreateDate(embeddedIdentifier.toString()));

        System.out.println("Long and embedded identifiers were not treated as partial Unix timestamps");
    }

    @Test
    void combinedLegacyPrefixesStillAllowCompleteTimestamp() throws Exception {
        Path photo = file("IMG_mmexport1580502600000.jpg");

        assertArrayEquals(new int[]{2020, 2, 1}, helper.getCreateDate(photo.toString()));

        System.out.println("Combined legacy prefixes preserve complete timestamp recognition");
    }

    @Test
    void editedFilenameRetainsTimestampExclusion() throws Exception {
        Path photo = file("IMG_1580502600_edit_1.jpg");

        assertNull(helper.getCreateDate(photo.toString()));

        System.out.println("Legacy edited-file timestamp exclusion was retained");
    }

    @Test
    void zeroAndFutureTimestampsAreRejected() throws Exception {
        Path zero = file("mmexport0000000000000.jpg");
        Path future = file("IMG_" + Instant.now().plusSeconds(3 * 86400).getEpochSecond() + ".jpg");

        assertNull(helper.getCreateDate(zero.toString()));
        assertNull(helper.getCreateDate(future.toString()));

        System.out.println("Zero and future Unix timestamps were rejected");
    }

    @Test
    void paddedSerialNumbersAreNotUnixCaptureTimes() throws Exception {
        String[] names = {"0000000001.jpg", "0000123456.jpg", "IMG_0000000000001.jpg", "mmexport0000123456000.jpg"};
        for (String name : names) {
            assertNull(helper.getCreateDate(file(name).toString()), name);
        }

        System.out.println("Padded 10 and 13 digit serial numbers do not create 1970 archive dates");
    }

    @Test
    void unixTimestampLowerBoundaryIsInclusive2010UtcForEveryArchiveZone() throws Exception {
        Instant lowerBoundary = Instant.parse("2010-01-01T00:00:00Z");
        Path earlierSecond = file("IMG_" + (lowerBoundary.getEpochSecond() - 1) + ".jpg");
        Path earlierMillisecond = file("mmexport" + (lowerBoundary.toEpochMilli() - 1) + ".jpg");
        Path firstSecond = file("IMG_" + lowerBoundary.getEpochSecond() + ".jpg");
        Path firstMillisecond = file("mmexport" + lowerBoundary.toEpochMilli() + ".jpg");
        for (String zone : new String[]{"UTC", "Asia/Shanghai"}) {
            MediaInfoHelper configured = helper(zone);
            assertNull(configured.getCreateDate(earlierSecond.toString()), zone);
            assertNull(configured.getCreateDate(earlierMillisecond.toString()), zone);
            assertArrayEquals(new int[]{2010, 1, 1}, configured.getCreateDate(firstSecond.toString()), zone);
            assertArrayEquals(new int[]{2010, 1, 1}, configured.getCreateDate(firstMillisecond.toString()), zone);
        }
        assertArrayEquals(new int[]{2009, 12, 31},
                helper("America/Los_Angeles").getCreateDate(firstSecond.toString()));

        System.out.println("2010-01-01T00:00:00Z is accepted inclusively; archive zone changes output date, not threshold");
    }

    @Test
    void oldCaptureMetadataIsNotRestrictedByFilenameYearBoundary() throws Exception {
        Path photo = file("IMG_19991231.jpg");
        when(reader.read(any(File.class), any(ZoneId.class))).thenReturn(LocalDate.of(1985, 3, 4));

        assertArrayEquals(new int[]{1985, 3, 4}, helper.getCreateDate(photo.toString()));

        System.out.println("Pre-2000 capture metadata remains valid independently of the weaker filename fallback");
    }

    @Test
    void metadataFailureStillAllowsExplicitModifiedTimeFallback() throws Exception {
        Path permitted = file("PAS_ATR_PICT0005.jpg");
        Path ordinary = file("PICT0005.jpg");
        FileTime modified = FileTime.from(Instant.parse("2020-01-31T20:30:00Z"));
        Files.setLastModifiedTime(permitted, modified);
        Files.setLastModifiedTime(ordinary, modified);
        when(reader.read(any(File.class), any(ZoneId.class)))
                .thenThrow(new ImageProcessingException("No readable metadata"));

        assertArrayEquals(new int[]{2020, 2, 1}, helper.getCreateDate(permitted.toString()));
        assertNull(helper.getCreateDate(ordinary.toString()));

        System.out.println("Modified time was used only for the existing explicit PAS_ATR_ opt-in prefix");
    }

    @Test
    void explicitModifiedTimeFallbackKeepsItsEarlierDateRange() throws Exception {
        Path photo = file("PAS_ATR_PICT1999.jpg");
        Files.setLastModifiedTime(photo, FileTime.from(Instant.parse("1999-12-30T12:00:00Z")));

        assertArrayEquals(new int[]{1999, 12, 30}, helper.getCreateDate(photo.toString()));

        System.out.println("Restoring filename year limits does not tighten the existing explicit modification-time fallback");
    }

    @Test
    void missingFilesAndDirectoriesDoNotInvokeMetadataReader() throws Exception {
        assertNull(helper.getCreateDate(directory.resolve("missing.jpg").toString()));
        assertNull(helper.getCreateDate(directory.toString()));

        verifyNoInteractions(reader);
        System.out.println("Missing paths and directories were rejected before metadata processing");
    }

    @Test
    void invalidArchiveZoneFailsAtConstruction() {
        assertThrows(DateTimeException.class, () -> helper("Not/A_TimeZone"));

        System.out.println("Invalid archive timezone configuration was rejected at startup");
    }

    private MediaInfoHelper helper(String zone) {
        BackupConfiguration configuration = new BackupConfiguration();
        configuration.setArchiveTimeZone(zone);
        return new MediaInfoHelper(reader, configuration);
    }

    private Path file(String filename) throws IOException {
        return Files.createFile(directory.resolve(filename));
    }
}
