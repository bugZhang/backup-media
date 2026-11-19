package jerry.backup.media.helper;

import com.adobe.internal.xmp.XMPConst;
import com.adobe.internal.xmp.XMPException;
import com.adobe.internal.xmp.XMPMeta;
import com.adobe.internal.xmp.XMPMetaFactory;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.mov.QuickTimeDirectory;
import com.drew.metadata.mov.media.QuickTimeVideoDirectory;
import com.drew.metadata.mov.metadata.QuickTimeMetadataDirectory;
import com.drew.metadata.mp4.Mp4Directory;
import com.drew.metadata.mp4.media.Mp4VideoDirectory;
import com.drew.metadata.xmp.XmpDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MediaMetadataDateReaderTest {

    private final MediaMetadataDateReader reader = new MediaMetadataDateReader();
    private final ZoneId archiveZone = ZoneId.of("Asia/Shanghai");
    @TempDir Path directory;

    @Test
    void readsOriginalDateFromActualJpegExifWithoutShiftingMonth() throws Exception {
        Path photo = Files.write(directory.resolve("photo.jpg"), jpegWithOriginalDate());

        assertEquals(LocalDate.of(2026, 1, 31), reader.read(photo.toFile(), archiveZone));
        System.out.println("Actual JPEG APP1/Exif bytes retain January capture month through ImageMetadataReader");
    }

    @Test
    void exifWithoutTimeZoneKeepsLocalMonthAndSupportsSubseconds() {
        Metadata metadata = new Metadata();
        metadata.addDirectory(exif("2026:01:31 20:30:00.123"));

        assertEquals(LocalDate.of(2026, 1, 31), reader.read(metadata, archiveZone));
        System.out.println("EXIF local capture remains January 31 rather than shifting to February");
    }

    @Test
    void explicitExifOffsetKeepsCaptureLocationDate() {
        Metadata metadata = new Metadata();
        ExifSubIFDDirectory exif = exif("2026:01:31 23:30:00");
        exif.setString(ExifSubIFDDirectory.TAG_TIME_ZONE_ORIGINAL, "-08:00");
        metadata.addDirectory(exif);

        assertEquals(LocalDate.of(2026, 1, 31), reader.read(metadata, archiveZone));
        System.out.println("EXIF offset is validated without changing capture-location calendar date");
    }

    @Test
    void malformedExifOffsetDoesNotDiscardValidLocalCaptureTime() {
        Metadata metadata = new Metadata();
        ExifSubIFDDirectory exif = exif("1986:06:15 12:00:00");
        exif.setString(ExifSubIFDDirectory.TAG_TIME_ZONE_ORIGINAL, "+99:00");
        metadata.addDirectory(exif);

        assertEquals(LocalDate.of(1986, 6, 15), reader.read(metadata, archiveZone));
        System.out.println("Malformed EXIF offset preserves valid old capture date as local time");
    }

    @Test
    void originalExifWinsOverXmpAndDigitizedDates() throws XMPException {
        Metadata metadata = new Metadata();
        ExifSubIFDDirectory exif = exif("1985:03:04 12:30:00");
        exif.setString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED, "2020:04:05 13:30:00");
        metadata.addDirectory(exif);
        metadata.addDirectory(xmp(XMPConst.NS_PHOTOSHOP, "DateCreated", "2019-05-06T12:30:00+08:00"));

        assertEquals(LocalDate.of(1985, 3, 4), reader.read(metadata, archiveZone));
        System.out.println("Original capture date takes precedence over edit and digitization metadata");
    }

    @Test
    void invalidOrFutureOriginalDateFallsBackToXmpCaptureDate() throws XMPException {
        Metadata metadata = new Metadata();
        metadata.addDirectory(exif("2026:02:30 12:00:00"));
        ExifSubIFDDirectory future = exif((LocalDate.now(archiveZone).getYear() + 10) + ":01:01 12:00:00");
        metadata.addDirectory(future);
        metadata.addDirectory(xmp(XMPConst.NS_PHOTOSHOP, "DateCreated", "1999-12-31"));

        assertEquals(LocalDate.of(1999, 12, 31), reader.read(metadata, archiveZone));
        System.out.println("Invalid and future original candidates do not block lower-priority capture metadata");
    }

    @Test
    void xmpCaptureDatePrecedesExifDigitizedDateAndRetainsExplicitOffset() throws XMPException {
        Metadata metadata = new Metadata();
        ExifSubIFDDirectory exif = new ExifSubIFDDirectory();
        exif.setString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED, "2020:06:10 00:30:00");
        metadata.addDirectory(exif);
        metadata.addDirectory(xmp(XMPConst.NS_EXIF, "DateTimeOriginal", "2018-01-31T23:30:00-08:00"));

        assertEquals(LocalDate.of(2018, 1, 31), reader.read(metadata, archiveZone));
        System.out.println("XMP capture date retains offset-local day and precedes digitization time");
    }

    @Test
    void digitizedAndXmpCreationDatesAreLowerPriorityFallbacks() throws XMPException {
        Metadata metadata = new Metadata();
        ExifSubIFDDirectory exif = new ExifSubIFDDirectory();
        exif.setString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED, "2001:07:08 09:10:11");
        metadata.addDirectory(exif);
        metadata.addDirectory(xmp(XMPConst.NS_XMP, "CreateDate", "2010-08-09T09:10:11"));
        assertEquals(LocalDate.of(2001, 7, 8), reader.read(metadata, archiveZone));

        exif.setString(ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED, "0000:00:00 00:00:00");
        assertEquals(LocalDate.of(2010, 8, 9), reader.read(metadata, archiveZone));
        System.out.println("Digitized and document creation dates are considered only after capture candidates");
    }

    @Test
    void quickTimeCreationDateWinsOverContainerAndAcceptsBasicOffset() {
        Metadata metadata = new Metadata();
        QuickTimeMetadataDirectory capture = new QuickTimeMetadataDirectory();
        capture.setString(QuickTimeMetadataDirectory.TAG_CREATION_DATE, "2019-01-31T23:30:00-0800");
        metadata.addDirectory(capture);
        QuickTimeDirectory container = new QuickTimeDirectory();
        container.setDate(QuickTimeDirectory.TAG_CREATION_TIME, Date.from(Instant.parse("2020-02-01T12:00:00Z")));
        metadata.addDirectory(container);

        assertEquals(LocalDate.of(2019, 1, 31), reader.read(metadata, archiveZone));
        System.out.println("MOV capture date uses com.apple.quicktime.creationdate before container creation");
    }

    @Test
    void utcQuickTimeCaptureAndContainersUseConfiguredArchiveZone() {
        Metadata captureMetadata = new Metadata();
        QuickTimeMetadataDirectory capture = new QuickTimeMetadataDirectory();
        capture.setString(QuickTimeMetadataDirectory.TAG_CREATION_DATE, "2020-01-31T20:30:00Z");
        captureMetadata.addDirectory(capture);
        assertEquals(LocalDate.of(2020, 2, 1), reader.read(captureMetadata, archiveZone));
        assertEquals(LocalDate.of(2020, 1, 31), reader.read(captureMetadata, ZoneOffset.UTC));

        Metadata containerMetadata = new Metadata();
        Mp4Directory mp4 = new Mp4Directory();
        mp4.setDate(Mp4Directory.TAG_CREATION_TIME, Date.from(Instant.parse("2020-01-31T20:30:00Z")));
        containerMetadata.addDirectory(mp4);
        assertEquals(LocalDate.of(2020, 2, 1), reader.read(containerMetadata, archiveZone));
        assertEquals(LocalDate.of(2020, 1, 31), reader.read(containerMetadata, ZoneOffset.UTC));
        System.out.println("UTC-only capture and MP4 container dates honor the configured archive zone");
    }

    @Test
    void quickTimeContainerAndTrackCreationAreSupportedWithoutCaptureTag() {
        Metadata metadata = new Metadata();
        QuickTimeDirectory quickTime = new QuickTimeDirectory();
        quickTime.setDate(QuickTimeDirectory.TAG_CREATION_TIME, Date.from(Instant.parse("2015-02-03T12:00:00Z")));
        metadata.addDirectory(quickTime);
        Mp4VideoDirectory track = new Mp4VideoDirectory();
        track.setDate(Mp4VideoDirectory.TAG_CREATION_TIME, Date.from(Instant.parse("2014-01-02T12:00:00Z")));
        metadata.addDirectory(track);
        assertEquals(LocalDate.of(2015, 2, 3), reader.read(metadata, archiveZone));

        quickTime.setDate(QuickTimeDirectory.TAG_CREATION_TIME, Date.from(Instant.EPOCH));
        assertEquals(LocalDate.of(2014, 1, 2), reader.read(metadata, archiveZone));
        System.out.println("Container creation precedes track creation; zero sentinel falls back to track");
    }

    @Test
    void zeroSentinelsAreExcludedAndQuickTimeTrackCanSupplyFallback() {
        Metadata metadata = new Metadata();
        Mp4Directory mp4 = new Mp4Directory();
        mp4.setDate(Mp4Directory.TAG_CREATION_TIME, Date.from(Instant.EPOCH));
        metadata.addDirectory(mp4);
        QuickTimeDirectory quickTime = new QuickTimeDirectory();
        quickTime.setDate(QuickTimeDirectory.TAG_CREATION_TIME, Date.from(Instant.parse("1904-01-01T00:00:00Z")));
        metadata.addDirectory(quickTime);
        assertNull(reader.read(metadata, archiveZone));

        QuickTimeVideoDirectory track = new QuickTimeVideoDirectory();
        track.setDate(QuickTimeVideoDirectory.TAG_CREATION_TIME, Date.from(Instant.parse("1990-06-07T12:00:00Z")));
        metadata.addDirectory(track);
        assertEquals(LocalDate.of(1990, 6, 7), reader.read(metadata, archiveZone));
        System.out.println("Epoch sentinels are excluded while older valid track capture dates remain supported");
    }

    @Test
    void nonZeroOffsetsUseTheirOwnTodayWhenCheckingFutureDates() {
        ZoneOffset captureZone = ZoneOffset.ofHours(14);
        LocalDate captureDate = LocalDate.now(captureZone);
        Metadata metadata = new Metadata();
        QuickTimeMetadataDirectory capture = new QuickTimeMetadataDirectory();
        capture.setString(QuickTimeMetadataDirectory.TAG_CREATION_DATE, captureDate + "T00:00:00+14:00");
        metadata.addDirectory(capture);

        assertEquals(captureDate, reader.read(metadata, ZoneOffset.ofHours(-12)));
        System.out.println("Explicit capture offset is used for future-date validation independently of archive calendar day");
    }

    private ExifSubIFDDirectory exif(String value) {
        ExifSubIFDDirectory directory = new ExifSubIFDDirectory();
        directory.setString(ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL, value);
        return directory;
    }

    private byte[] jpegWithOriginalDate() throws IOException {
        ByteArrayOutputStream jpegOutput = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB), "jpg", jpegOutput));
        byte[] jpeg = jpegOutput.toByteArray();
        ByteBuffer tiff = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN);
        tiff.putShort((short) 0x4949).putShort((short) 42).putInt(8);
        tiff.putShort((short) 1).putShort((short) 0x8769).putShort((short) 4).putInt(1).putInt(26).putInt(0);
        tiff.putShort((short) 1).putShort((short) 0x9003).putShort((short) 2).putInt(20).putInt(44).putInt(0);
        tiff.put("2026:01:31 20:30:00\0".getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(result)) {
            output.write(jpeg, 0, 2);
            output.writeShort(0xffe1);
            output.writeShort(2 + 6 + tiff.capacity());
            output.write(new byte[]{'E', 'x', 'i', 'f', 0, 0});
            output.write(tiff.array());
            output.write(jpeg, 2, jpeg.length - 2);
        }
        return result.toByteArray();
    }

    private XmpDirectory xmp(String namespace, String property, String value) throws XMPException {
        XMPMeta xmp = XMPMetaFactory.create();
        xmp.setProperty(namespace, property, value);
        XmpDirectory directory = new XmpDirectory();
        directory.setXMPMeta(xmp);
        return directory;
    }
}
