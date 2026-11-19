package jerry.backup.media.helper;

import jerry.backup.media.data.FileFingerprint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileFingerprintHelperTest {

    @TempDir
    Path directory;

    private final FileFingerprintHelper helper = new FileFingerprintHelper();

    @Test
    void fingerprintsAcrossBufferBoundariesAndCopiesVerifiedContent() throws Exception {
        byte[] content = new byte[3 * 1024 * 1024 + 17];
        new Random(7).nextBytes(content);
        Path source = Files.write(directory.resolve("source.mp4"), content);
        Path target = directory.resolve("target.mp4");

        FileFingerprint fingerprint = helper.fingerprint(source);
        assertEquals(content.length, fingerprint.getFileSize());
        assertEquals(toHex(MessageDigest.getInstance("SHA-256").digest(content)), fingerprint.getSha256());
        helper.copyVerified(source, target, fingerprint);
        assertArrayEquals(content, Files.readAllBytes(target));
        assertTrue(helper.matches(target, fingerprint));
        assertNoTemporaryFiles();
        System.out.println("Verified multi-buffer fingerprint: " + fingerprint);
    }

    @Test
    void supportsEmptyFiles() throws IOException {
        Path source = Files.createFile(directory.resolve("empty.jpg"));
        FileFingerprint fingerprint = helper.fingerprint(source);
        assertEquals(0, fingerprint.getFileSize());
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", fingerprint.getSha256());
        helper.copyVerified(source, directory.resolve("empty-copy.jpg"), fingerprint);
        assertTrue(helper.matches(directory.resolve("empty-copy.jpg"), fingerprint));
        System.out.println("Verified empty fingerprint: " + fingerprint);
    }

    @Test
    void neverOverwritesAnExistingTarget() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        Path target = Files.write(directory.resolve("target.jpg"), new byte[]{4, 5, 6});
        FileFingerprint fingerprint = helper.fingerprint(source);

        assertThrows(FileAlreadyExistsException.class, () -> helper.copyVerified(source, target, fingerprint));
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(target));
        assertNoTemporaryFiles();
        System.out.println("Existing target was preserved");
    }

    @Test
    void rejectsChangedSourceAndCleansTemporaryFiles() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        FileFingerprint original = helper.fingerprint(source);
        Files.write(source, new byte[]{4, 5, 6});
        Path target = directory.resolve("target.jpg");

        assertThrows(IOException.class, () -> helper.copyVerified(source, target, original));
        assertFalse(Files.exists(target));
        assertArrayEquals(new byte[]{4, 5, 6}, Files.readAllBytes(source));
        assertNoTemporaryFiles();
        System.out.println("Changed source was rejected and temporary file removed");
    }

    @Test
    void detectsSameSizeCorruptionAndHandlesMissingFilesAndDirectories() throws IOException {
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        FileFingerprint fingerprint = helper.fingerprint(source);
        Files.write(source, new byte[]{4, 5, 6});

        assertFalse(helper.matches(source, fingerprint));
        assertFalse(helper.matches(directory.resolve("missing.jpg"), fingerprint));
        assertFalse(helper.matches(directory, fingerprint));
        assertThrows(IOException.class, () -> helper.fingerprint(directory));
        System.out.println("Same-size corruption, missing paths and directories were detected");
    }

    @Test
    void copiedFileUsesOrdinaryCreationPermissionsOnPosix() throws IOException {
        assumeTrue(Files.getFileStore(directory).supportsFileAttributeView("posix"));
        Path reference = directory.resolve("ordinary.jpg");
        try (OutputStream output = Files.newOutputStream(reference, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            output.write(new byte[]{1, 2, 3});
        }
        Path source = Files.write(directory.resolve("source.jpg"), new byte[]{1, 2, 3});
        Path target = directory.resolve("target.jpg");

        helper.copyVerified(source, target, helper.fingerprint(source));

        assertEquals(Files.getPosixFilePermissions(reference), Files.getPosixFilePermissions(target));
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(target));
        assertNoTemporaryFiles();
        System.out.println("Copied target uses ordinary file creation permissions: " + Files.getPosixFilePermissions(target));
    }

    private void assertNoTemporaryFiles() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".part")));
        }
    }

    private String toHex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }
}
