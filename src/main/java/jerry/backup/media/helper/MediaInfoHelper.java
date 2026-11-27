package jerry.backup.media.helper;

import com.drew.imaging.ImageProcessingException;
import jerry.backup.media.config.BackupConfiguration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Slf4j
public class MediaInfoHelper {

    private static final Pattern[] DATE_PATTERNS = {
            Pattern.compile("(?<!\\d)(\\d{4})-(\\d{2})-(\\d{2})(?!\\d)"),
            Pattern.compile("(?<!\\d)(\\d{4})_(\\d{2})_(\\d{2})(?!\\d)"),
            Pattern.compile("(?<!\\d)(\\d{4})(\\d{2})(\\d{2})(\\d{9}|\\d{6}|\\d{4})?(?!\\d)")
    };
    private static final Pattern TIMESTAMP_PATTERN = Pattern.compile("^(\\d{13}|\\d{10})(?!\\d)");
    private static final LocalDate MIN_FILENAME_DATE = LocalDate.of(2000, 1, 1);
    private static final LocalDate MIN_ATTRIBUTE_DATE = LocalDate.of(1900, 1, 1);
    private static final Instant MIN_FILENAME_TIMESTAMP = Instant.parse("2010-01-01T00:00:00Z");
    private static final String[] FILENAME_PREFIXES = {
            "IMG_", "IMG", "MEIPAI_", "PANO_", "SNAPSHOT_", "wx_camera_", "Screenshot_", "TG-", "retouch_", "lv_", "mmexport",
            "VID_", "Camera_XHS_", "mm_facetoface_collect_qrcode_"
    };

    private final MediaMetadataDateReader metadataReader;
    private final ZoneId archiveZone;

    public MediaInfoHelper() {
        this(new MediaMetadataDateReader(), new BackupConfiguration());
    }

    @Autowired
    public MediaInfoHelper(MediaMetadataDateReader metadataReader, BackupConfiguration configuration) {
        this.metadataReader = metadataReader;
        this.archiveZone = ZoneId.of(configuration.getArchiveTimeZone());
    }

    @Nullable
    public int[] getCreateDate(String filePath) throws ImageProcessingException, IOException {
        File file = new File(filePath);
        if (!file.isFile()) {
            return null;
        }

        try {
            int[] date = parseDateFromMetaData(file);
            if (date[0] != 0) {
                log.info("capture date selected, source:metadata, date:{}-{}-{}, file:{}", date[0], date[1], date[2], filePath);
                return date;
            }
        } catch (ImageProcessingException | IOException | RuntimeException exception) {
            log.warn("capture metadata unavailable, file:{}, message:{}", filePath, exception.getMessage());
        }

        int[] date = parseDateFromDateString(file.getName());
        if (date[0] != 0) {
            log.info("capture date selected, source:filename-date, date:{}-{}-{}, file:{}", date[0], date[1], date[2], filePath);
            return date;
        }
        date = parseDateFromTimestamp(file.getName());
        if (date[0] != 0) {
            log.info("capture date selected, source:filename-timestamp, date:{}-{}-{}, zone:{}, file:{}",
                    date[0], date[1], date[2], archiveZone, filePath);
            return date;
        }
        date = parseDateFromAttributeData(file);
        return date[0] == 0 ? null : date;
    }

    public int[] parseDateFromDateString(String filename) {
        for (Pattern pattern : DATE_PATTERNS) {
            Matcher matcher = pattern.matcher(filename);
            while (matcher.find()) {
                try {
                    LocalDate date = LocalDate.of(Integer.parseInt(matcher.group(1)),
                            Integer.parseInt(matcher.group(2)), Integer.parseInt(matcher.group(3)));
                    if (matcher.groupCount() == 4 && matcher.group(4) != null) {
                        String time = matcher.group(4);
                        int second = time.length() >= 6 ? Integer.parseInt(time.substring(4, 6)) : 0;
                        int nano = time.length() == 9 ? Integer.parseInt(time.substring(6, 9)) * 1_000_000 : 0;
                        LocalTime.of(Integer.parseInt(time.substring(0, 2)), Integer.parseInt(time.substring(2, 4)),
                                second, nano);
                    }
                    if (isValidFilenameDate(date)) {
                        return toDateArray(date);
                    }
                } catch (DateTimeException | NumberFormatException ignored) {
                    // A later date token may still be valid.
                }
            }
        }
        return new int[3];
    }

    private int[] parseDateFromTimestamp(String filename) {
        if (filename.contains("_edit_")) {
            return new int[3];
        }
        int extension = filename.lastIndexOf('.');
        String stem = extension > 0 ? filename.substring(0, extension) : filename;
        boolean prefixRemoved;
        do {
            prefixRemoved = false;
            for (String prefix : FILENAME_PREFIXES) {
                if (stem.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    stem = stem.substring(prefix.length());
                    prefixRemoved = true;
                    break;
                }
            }
        } while (prefixRemoved);
        Matcher matcher = TIMESTAMP_PATTERN.matcher(stem);
        if (matcher.find()) {
            String value = matcher.group(1);
            long timestamp = Long.parseLong(value);
            Instant instant = value.length() == 13 ? Instant.ofEpochMilli(timestamp) : Instant.ofEpochSecond(timestamp);
            if (!instant.isBefore(MIN_FILENAME_TIMESTAMP) && !instant.isAfter(Instant.now())) {
                return toDateArray(instant.atZone(archiveZone).toLocalDate());
            }
        }
        return new int[3];
    }

    public static void main(String[] args) throws ImageProcessingException, IOException {
        MediaInfoHelper mediaInfoHelper = new MediaInfoHelper();
        List<String> filenames = new ArrayList<>();
        filenames.add("D:\\TimeMachine\\2025\\07\\IMG_1663.JPG");
        for (String filename : filenames) {
            int[] date = mediaInfoHelper.getCreateDate(filename);
            if (date == null) {
                System.out.println("\u89e3\u6790\u5931\u8d25");
                continue;
            }
            System.out.println(date.length);
            System.out.println(date[0] + " " + date[1] + " " + date[2]);
            System.out.println("===================");
        }
    }

    public int[] parseDateFromMetaData(File file) throws ImageProcessingException, IOException {
        LocalDate date = metadataReader.read(file, archiveZone);
        return date == null ? new int[3] : toDateArray(date);
    }

    public int[] parseDateFromAttributeData(File file) throws IOException {
        if (!file.getName().startsWith("PAS_ATR_")) {
            return new int[3];
        }
        BasicFileAttributes attributes = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
        Instant modified = attributes.lastModifiedTime().toInstant();
        LocalDate date = modified.atZone(archiveZone).toLocalDate();
        if (modified.equals(Instant.EPOCH) || date.isBefore(MIN_ATTRIBUTE_DATE) || date.isAfter(LocalDate.now(archiveZone))) {
            return new int[3];
        }
        log.warn("capture date selected from file modification time, date:{}, zone:{}, file:{}", date, archiveZone, file);
        return toDateArray(date);
    }

    private boolean isValidFilenameDate(LocalDate date) {
        return !date.isBefore(MIN_FILENAME_DATE) && !date.isAfter(LocalDate.now(archiveZone));
    }

    private int[] toDateArray(LocalDate date) {
        return new int[]{date.getYear(), date.getMonthValue(), date.getDayOfMonth()};
    }
}
