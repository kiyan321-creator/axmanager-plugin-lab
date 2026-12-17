import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;

public final class SafeFileOps {

    private static final int BUFFER_BYTES = 16 * 1024;
    private static final String SAFE_RELATIVE_REGEX =
            "(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*";

    private SafeFileOps() {
    }

    public static String loadTextOrEmpty(Path file) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return "";
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
    }

    public static void writeTextAtomically(Path destination, String text) throws IOException {
        Path parentDir = destination.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        Path staging = Files.createTempFile(parentDir, ".stage-", ".tmp");
        try {
            byte[] payload = (text + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
            Files.write(staging, payload);
            replaceSafely(staging, destination);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    public static void installStreamAtomically(
            InputStream source,
            Path destination,
            BeforeCommitCallback checkBeforeMove) throws IOException {
        Path parentDir = destination.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        Path staging = Files.createTempFile(parentDir, ".stage-", ".part");
        try {
            Files.copy(source, staging, StandardCopyOption.REPLACE_EXISTING);
            if (checkBeforeMove != null) {
                checkBeforeMove.onCheck();
            }
            replaceSafely(staging, destination);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    public static void replaceSafely(Path tempFile, Path destination) throws IOException {
        try {
            Files.move(tempFile, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(tempFile, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static FileChannel openExclusiveChannel(Path lockPath) throws IOException {
        Path parentDir = lockPath.getParent();
        if (parentDir != null) {
            Files.createDirectories(parentDir);
        }
        return FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    }

    public static boolean isLockedExternally(Path lockPath) throws IOException {
        try (FileChannel ch = openExclusiveChannel(lockPath);
             FileLock lock = ch.tryLock()) {
            return lock == null;
        }
    }

    public static void verifyDirectoryAncestors(Path stopAtRoot, Path current) throws IOException {
        if (current == null) {
            return;
        }
        if (current.startsWith(stopAtRoot) && !current.equals(stopAtRoot)) {
            verifyDirectoryAncestors(stopAtRoot, current.getParent());
        }
        if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Path bukan direktori valid: " + current);
        }
    }

    public static String extractSafeRelativePath(String zipEntryName, String requiredPrefix) throws IOException {
        if (zipEntryName == null || !zipEntryName.startsWith(requiredPrefix)) {
            throw new IOException("Prefix entry ZIP tidak sesuai.");
        }
        String rel = zipEntryName.substring(requiredPrefix.length());
        if (!rel.matches(SAFE_RELATIVE_REGEX)) {
            throw new IOException("Nama path ZIP tidak aman: " + zipEntryName);
        }
        return rel;
    }

    public static boolean isMatchingZipContent(Path localFile, ZipEntry entry) throws IOException {
        if (!Files.exists(localFile, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (!Files.isRegularFile(localFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Target bukan file reguler: " + localFile);
        }
        if (Files.size(localFile) != entry.getSize()) {
            return false;
        }
        CRC32 checksum = new CRC32();
        try (InputStream stream = Files.newInputStream(localFile)) {
            byte[] chunk = new byte[BUFFER_BYTES];
            int count;
            while ((count = stream.read(chunk)) != -1) {
                checksum.update(chunk, 0, count);
            }
        }
        return checksum.getValue() == entry.getCrc();
    }

    public static void removeTree(Path directory) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Files.walkFileTree(directory, new TreeCleanupVisitor());
    }

    @FunctionalInterface
    public interface BeforeCommitCallback {
        void onCheck() throws IOException;
    }

    public static final class TreeCleanupVisitor extends SimpleFileVisitor<Path> {
        @Override
        public FileVisitResult visitFile(Path path, BasicFileAttributes attrs) throws IOException {
            Files.deleteIfExists(path);
            return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path path, IOException error) throws IOException {
            throw error;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path dir, IOException error) throws IOException {
            if (error != null) {
                throw error;
            }
            Files.deleteIfExists(dir);
            return FileVisitResult.CONTINUE;
        }
    }
}
