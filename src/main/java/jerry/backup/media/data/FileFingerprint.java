package jerry.backup.media.data;

import lombok.Value;

@Value
public class FileFingerprint {

    String sha256;
    long fileSize;
}
