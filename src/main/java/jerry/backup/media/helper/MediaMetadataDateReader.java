package jerry.backup.media.helper;

import com.drew.imaging.ImageMetadataReader;
import com.drew.imaging.ImageProcessingException;
import com.drew.metadata.Directory;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifSubIFDDirectory;
import com.drew.metadata.mov.QuickTimeDirectory;
import com.drew.metadata.mov.media.QuickTimeMediaDirectory;
import com.drew.metadata.mov.metadata.QuickTimeMetadataDirectory;
import com.drew.metadata.mp4.Mp4Directory;
import com.drew.metadata.mp4.media.Mp4MediaDirectory;
import com.drew.metadata.xmp.XmpDirectory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.Date;
import java.util.Locale;

@Component
@Slf4j
public class MediaMetadataDateReader {

    private static final DateTimeFormatter EXIF_DATE_TIME = new DateTimeFormatterBuilder()
            .appendPattern("uuuu:MM:dd HH:mm:ss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true).optionalEnd()
            .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter BASIC_OFFSET_DATE_TIME = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME).appendOffset("+HHMM", "Z")
            .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
    private static final Instant QUICKTIME_EPOCH = Instant.parse("1904-01-01T00:00:00Z");

    public LocalDate read(File file, ZoneId archiveZone) throws ImageProcessingException, IOException {
        return read(ImageMetadataReader.readMetadata(file), archiveZone);
    }

    LocalDate read(Metadata metadata, ZoneId archiveZone) {
        LocalDate date = readExif(metadata, true, archiveZone);
        if (date == null) {
            date = readQuickTimeCaptureDate(metadata, archiveZone);
        }
        if (date == null) {
            date = readXmp(metadata, archiveZone, "exif:DateTimeOriginal", "photoshop:DateCreated");
        }
        if (date == null) {
            date = readExif(metadata, false, archiveZone);
        }
        if (date == null) {
            date = readXmp(metadata, archiveZone, "exif:DateTimeDigitized", "xmp:CreateDate");
        }
        if (date == null) {
            date = readContainers(metadata, archiveZone, false);
        }
        if (date == null) {
            date = readContainers(metadata, archiveZone, true);
        }
        return date;
    }

    private LocalDate readExif(Metadata metadata, boolean original, ZoneId archiveZone) {
        int dateTag = original ? ExifSubIFDDirectory.TAG_DATETIME_ORIGINAL : ExifSubIFDDirectory.TAG_DATETIME_DIGITIZED;
        int zoneTag = original ? ExifSubIFDDirectory.TAG_TIME_ZONE_ORIGINAL : ExifSubIFDDirectory.TAG_TIME_ZONE_DIGITIZED;
        for (ExifSubIFDDirectory directory : metadata.getDirectoriesOfType(ExifSubIFDDirectory.class)) {
            String value = directory.getString(dateTag);
            if (value == null) {
                continue;
            }
            LocalDateTime local;
            try {
                local = LocalDateTime.parse(value.trim(), EXIF_DATE_TIME);
            } catch (DateTimeException exception) {
                log.debug("invalid metadata date, field:{}, value:{}", directory.getTagName(dateTag), value);
                continue;
            }
            ZoneId validationZone = archiveZone;
            String offset = directory.getString(zoneTag);
            if (offset != null && !offset.trim().isEmpty()) {
                try {
                    validationZone = ZoneOffset.of(offset.trim());
                } catch (DateTimeException exception) {
                    log.warn("invalid EXIF offset, field:{}, offset:{}; keeping local date", directory.getTagName(zoneTag), offset);
                }
            }
            LocalDate date = accept(local.toLocalDate(), validationZone, directory.getTagName(dateTag), value);
            if (date != null) {
                return date;
            }
        }
        return null;
    }

    private LocalDate readQuickTimeCaptureDate(Metadata metadata, ZoneId archiveZone) {
        for (QuickTimeMetadataDirectory directory : metadata.getDirectoriesOfType(QuickTimeMetadataDirectory.class)) {
            LocalDate date = parseDate(directory.getString(QuickTimeMetadataDirectory.TAG_CREATION_DATE),
                    archiveZone, "com.apple.quicktime.creationdate");
            if (date != null) {
                return date;
            }
        }
        return null;
    }

    private LocalDate readXmp(Metadata metadata, ZoneId archiveZone, String... properties) {
        for (String property : properties) {
            for (XmpDirectory directory : metadata.getDirectoriesOfType(XmpDirectory.class)) {
                LocalDate date = parseDate(directory.getXmpProperties().get(property), archiveZone, property);
                if (date != null) {
                    return date;
                }
            }
        }
        return null;
    }

    private LocalDate parseDate(String value, ZoneId archiveZone, String field) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        String text = value.trim();
        if (text.length() > 10 && text.charAt(10) == ' ') {
            text = text.substring(0, 10) + "T" + text.substring(11);
        }
        for (DateTimeFormatter formatter : new DateTimeFormatter[]{DateTimeFormatter.ISO_DATE_TIME, BASIC_OFFSET_DATE_TIME}) {
            try {
                OffsetDateTime offset = OffsetDateTime.parse(text, formatter);
                if (offset.getOffset().equals(ZoneOffset.UTC)) {
                    return accept(offset.atZoneSameInstant(archiveZone).toLocalDate(), archiveZone, field, value);
                }
                return accept(offset.toLocalDate(), offset.getOffset(), field, value);
            } catch (DateTimeException ignored) {
            }
        }
        try {
            return accept(LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME).toLocalDate(), archiveZone, field, value);
        } catch (DateTimeException ignored) {
        }
        try {
            return accept(LocalDate.parse(text, DateTimeFormatter.ISO_LOCAL_DATE), archiveZone, field, value);
        } catch (DateTimeException ignored) {
            log.debug("invalid metadata date, field:{}, value:{}", field, value);
            return null;
        }
    }

    private LocalDate readContainers(Metadata metadata, ZoneId archiveZone, boolean tracks) {
        for (Mp4Directory directory : metadata.getDirectoriesOfType(Mp4Directory.class)) {
            if ((directory instanceof Mp4MediaDirectory) == tracks) {
                int tag = tracks ? Mp4MediaDirectory.TAG_CREATION_TIME : Mp4Directory.TAG_CREATION_TIME;
                LocalDate date = readContainer(directory, tag, archiveZone);
                if (date != null) {
                    return date;
                }
            }
        }
        for (QuickTimeDirectory directory : metadata.getDirectoriesOfType(QuickTimeDirectory.class)) {
            if ((directory instanceof QuickTimeMediaDirectory) == tracks) {
                int tag = tracks ? QuickTimeMediaDirectory.TAG_CREATION_TIME : QuickTimeDirectory.TAG_CREATION_TIME;
                LocalDate date = readContainer(directory, tag, archiveZone);
                if (date != null) {
                    return date;
                }
            }
        }
        return null;
    }

    private LocalDate readContainer(Directory directory, int tag, ZoneId archiveZone) {
        Object value = directory.getObject(tag);
        if (!(value instanceof Date)) {
            return null;
        }
        Instant instant = ((Date) value).toInstant();
        if (instant.equals(Instant.EPOCH) || !instant.isAfter(QUICKTIME_EPOCH)) {
            return null;
        }
        return accept(instant.atZone(archiveZone).toLocalDate(), archiveZone, directory.getName() + ":creation_time", value);
    }

    private LocalDate accept(LocalDate date, ZoneId validationZone, String field, Object value) {
        if (date.getYear() < 1 || date.isAfter(LocalDate.now(validationZone))) {
            log.debug("out-of-range metadata date, field:{}, value:{}", field, value);
            return null;
        }
        log.debug("selected metadata date, field:{}, value:{}, date:{}", field, value, date);
        return date;
    }
}
