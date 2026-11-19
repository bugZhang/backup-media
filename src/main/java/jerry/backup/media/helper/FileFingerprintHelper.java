package jerry.backup.media.helper;

import jerry.backup.media.data.FileFingerprint;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.UUID;

@Component
public class FileFingerprintHelper {

    private static final int BUFFER_SIZE = 1024 * 1024;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public FileFingerprint fingerprint(Path path) throws IOException {
        BasicFileAttributes before = readFileAttributes(path);
        FileFingerprint result;
        try (InputStream input = Files.newInputStream(path)) {
            result = digest(input, null);
        }
        verifyUnchanged(path, before, result.getFileSize());
        return result;
    }

    public boolean matches(Path path, FileFingerprint expected) throws IOException {
        BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(path, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            return false;
        }
        if (!attributes.isRegularFile() || attributes.size() != expected.getFileSize()) {
            return false;
        }
        return expected.equals(fingerprint(path));
    }

    public void copyVerified(Path source, Path target, FileFingerprint expected) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        BasicFileAttributes before = readFileAttributes(source);
        Path temporary = target.toAbsolutePath().getParent().resolve(".backup-" + UUID.randomUUID() + ".part");
        Files.createFile(temporary);
        try {
            FileFingerprint actual;
            try (InputStream input = Files.newInputStream(source);
                 OutputStream output = Files.newOutputStream(temporary, StandardOpenOption.WRITE)) {
                actual = digest(input, output);
            }
            verifyUnchanged(source, before, actual.getFileSize());
            if (!expected.equals(actual)) {
                throw new IOException("Source content changed before copying: " + source);
            }
            Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private BasicFileAttributes readFileAttributes(Path path) throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
        if (!attributes.isRegularFile()) {
            throw new IOException("Not a regular file: " + path);
        }
        return attributes;
    }

    private void verifyUnchanged(Path path, BasicFileAttributes before, long bytesRead) throws IOException {
        BasicFileAttributes after = readFileAttributes(path);
        if (before.size() != bytesRead || before.size() != after.size()
                || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("File changed while reading: " + path);
        }
    }

    private FileFingerprint digest(InputStream input, OutputStream output) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        long size = 0;
        int count;
        while ((count = input.read(buffer)) != -1) {
            digest.update(buffer, 0, count);
            if (output != null) {
                output.write(buffer, 0, count);
            }
            size += count;
        }
        byte[] hash = digest.digest();
        char[] hex = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            hex[i * 2] = HEX[(hash[i] & 0xff) >>> 4];
            hex[i * 2 + 1] = HEX[hash[i] & 0xf];
        }
        return new FileFingerprint(new String(hex), size);
    }

    private MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
