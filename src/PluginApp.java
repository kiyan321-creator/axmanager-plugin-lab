import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class PluginApp {

    private static final long SERVICE_INTERVAL_MS = 30_000L;
    private static final String ZIP_ENTRY_PREFIX = "assets/";

    private final PluginConfig config;
    private final String repositorySlug;
    private volatile boolean running = true;

    public PluginApp(PluginConfig config, String repositorySlug) {
        this.config = config;
        this.repositorySlug = repositorySlug;
    }

    public static void main(String[] args) {
        if (args.length < 4) {
            System.err.println("Penggunaan: PluginApp <select|off|status|service> <module_dir> <shared_dir> <mode> [variant] [owner/repo]");
            System.exit(1);
            return;
        }
        String command = args[0];
        Path moduleDir = Paths.get(args[1]);
        Path sharedDir = Paths.get(args[2]);
        String mode = args[3];
        String variant = args.length >= 5 ? args[4] : "";
        String repo = args.length >= 6 && !args[5].isEmpty() ? args[5] : System.getenv("PLUGIN_REPO");

        try {
            Path targetDir = moduleDir.resolve(".state/applied");
            PluginConfig config = PluginConfig.load(moduleDir, sharedDir, targetDir, mode);
            PluginApp app = new PluginApp(config, repo);

            switch (command) {
                case "select":
                    app.selectPreset(variant, false);
                    break;
                case "off":
                    app.disableAndCleanup();
                    break;
                case "status":
                    app.printStatus();
                    break;
                case "service":
                    app.runServiceLoop();
                    break;
                default:
                    throw new IOException("Perintah tidak dikenal: " + command);
            }
        } catch (Exception ex) {
            String message = ex.getMessage() != null ? ex.getMessage() : "Operasi plugin gagal.";
            System.err.println(message);
            System.exit(1);
        }
    }

    private AssetRepositoryClient requireClient() throws IOException {
        if (repositorySlug == null || repositorySlug.trim().isEmpty()) {
            throw new IOException("Repositori aset belum diatur (set PLUGIN_REPO=owner/repo).");
        }
        return new AssetRepositoryClient(repositorySlug.trim());
    }

    public void printStatus() throws IOException {
        boolean serviceOn = SafeFileOps.isLockedExternally(config.getServiceLockFile());
        String savedVariant = SafeFileOps.loadTextOrEmpty(config.getVariantFile());
        String activeLine = SafeFileOps.loadTextOrEmpty(config.getActiveFile());

        String activeVariant = "";
        String expiryText = "";
        String installedList = "";

        if (activeLine.startsWith(config.getOwnershipPrefix())) {
            String[] parts = activeLine.split("\\s+");
            if (parts.length == 2) {
                try {
                    String zipName = config.extractZipNameFromStatus(parts[0]);
                    activeVariant = extractVariantLabel(zipName);
                    Instant expiry = Instant.parse(parts[1]);
                    expiryText = ExpiryValidator.formatDisplay(expiry);
                    installedList = Files.isDirectory(config.getTargetDir(), LinkOption.NOFOLLOW_LINKS)
                            ? "sandbox" : "";
                } catch (IOException | DateTimeException ignored) {
                    activeVariant = "";
                }
            }
        }

        System.out.println(serviceOn ? "ON" : "OFF");
        System.out.println(savedVariant);
        System.out.println(activeVariant);
        System.out.println(expiryText);
        System.out.println("1");
        System.out.println(installedList);
    }

    private String extractVariantLabel(String zipFileName) {
        String dotZip = ".zip";
        if (!zipFileName.endsWith(dotZip)) {
            return "";
        }
        String base = zipFileName.substring(0, zipFileName.length() - dotZip.length());
        int dash = base.lastIndexOf('-');
        if (dash >= 0 && dash + 1 < base.length()) {
            return base.substring(dash + 1);
        }
        return base;
    }

    public void selectPreset(String variant, boolean fromService) throws IOException {
        if (!config.isValidVariant(variant)) {
            throw new IOException("Pilihan preset tidak valid: " + variant);
        }
        try (FileChannel ch = SafeFileOps.openExclusiveChannel(config.getPatchLockFile());
             FileLock lock = ch.lock()) {
            if (!fromService && !SafeFileOps.isLockedExternally(config.getServiceLockFile())) {
                throw new IOException("Aktifkan plugin (ON) di AXManager terlebih dahulu.");
            }
            String activeLine = SafeFileOps.loadTextOrEmpty(config.getActiveFile());
            if (!activeLine.isEmpty() && !activeLine.startsWith(config.getOwnershipPrefix())) {
                throw new IOException("Plugin lain sedang menggunakan folder aktif.");
            }

            AssetRepositoryClient client = requireClient();
            Instant expiry = client.fetchExpiry(config.getExpiryFile());
            if (!Instant.now().isBefore(expiry)) {
                cleanupOwnedFiles();
            }
            ExpiryValidator.ensureNotExpired(expiry);

            PluginConfig.AssetMetadata meta = config.getAssetMetadata(variant);
            String zipName = config.resolveZipFileName(variant);
            Path cacheFile = config.resolveCacheFile(zipName);

            if (!AssetRepositoryClient.matchesLocalCache(cacheFile, meta.getSha256(), meta.getSizeBytes())) {
                cacheFile = client.downloadVerifiedAsset(
                        config.getReleaseTag(),
                        zipName,
                        meta.getSha256(),
                        meta.getSizeBytes(),
                        cacheFile.getParent(),
                        expiry);
            }

            if (!fromService && !SafeFileOps.isLockedExternally(config.getServiceLockFile())) {
                throw new IOException("Aktifkan plugin (ON) di AXManager terlebih dahulu.");
            }

            String statusToken = config.resolveStatusToken(zipName) + " " + expiry;
            applyZipToTarget(cacheFile, expiry, statusToken);
            SafeFileOps.writeTextAtomically(config.getVariantFile(), variant);
            System.out.println("Preset " + variant + " terpasang. Kedaluwarsa: " + ExpiryValidator.formatDisplay(expiry));
        }
    }

    public void disableAndCleanup() throws IOException {
        try (FileChannel ch = SafeFileOps.openExclusiveChannel(config.getPatchLockFile());
             FileLock lock = ch.lock()) {
            cleanupOwnedFiles();
            System.out.println("Plugin dinonaktifkan dan file dibersihkan.");
        }
    }

    private void cleanupOwnedFiles() throws IOException {
        String activeLine = SafeFileOps.loadTextOrEmpty(config.getActiveFile());
        if (!activeLine.startsWith(config.getOwnershipPrefix())) {
            return;
        }
        Path target = config.getTargetDir();
        if (target.getParent() != null) {
            SafeFileOps.verifyDirectoryAncestors(target, target.getParent());
        }
        SafeFileOps.removeTree(target);
        Files.deleteIfExists(config.getActiveFile());
    }

    private void applyZipToTarget(Path zipPath, Instant expiry, String statusLine) throws IOException {
        Path targetRoot = config.getTargetDir();
        Files.createDirectories(targetRoot);

        try (ZipFile zipFile = new ZipFile(zipPath.toFile())) {
            Map<Path, ZipEntry> entries = new LinkedHashMap<>();
            Enumeration<? extends ZipEntry> all = zipFile.entries();
            while (all.hasMoreElements()) {
                ZipEntry entry = all.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String rel = SafeFileOps.extractSafeRelativePath(entry.getName(), ZIP_ENTRY_PREFIX);
                Path dest = targetRoot.resolve(rel);
                if (entries.put(dest, entry) != null) {
                    throw new IOException("Path ZIP duplikat: " + entry.getName());
                }
                SafeFileOps.verifyDirectoryAncestors(targetRoot, dest.getParent());
                if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Target bukan file reguler: " + dest);
                }
            }
            if (entries.isEmpty()) {
                throw new IOException("ZIP aset tidak berisi file di bawah folder " + ZIP_ENTRY_PREFIX);
            }

            ExpiryValidator.ensureNotExpired(expiry);
            String currentStatus = SafeFileOps.loadTextOrEmpty(config.getActiveFile());
            if (!statusLine.equals(currentStatus)) {
                SafeFileOps.writeTextAtomically(config.getActiveFile(), statusLine);
            }

            for (Map.Entry<Path, ZipEntry> item : entries.entrySet()) {
                Path dest = item.getKey();
                ZipEntry entry = item.getValue();
                if (!SafeFileOps.isMatchingZipContent(dest, entry)) {
                    try (InputStream in = zipFile.getInputStream(entry)) {
                        SafeFileOps.installStreamAtomically(in, dest, () -> ExpiryValidator.ensureNotExpired(expiry));
                    }
                }
            }
        }
    }

    private void checkOnce() throws IOException {
        String activeLine = SafeFileOps.loadTextOrEmpty(config.getActiveFile());
        if (!activeLine.startsWith(config.getOwnershipPrefix())) {
            return;
        }
        String[] parts = activeLine.split("\\s+");
        if (parts.length != 2) {
            throw new IOException("Status patch plugin tidak valid.");
        }
        String zipName = config.extractZipNameFromStatus(parts[0]);
        Instant expiry = Instant.parse(parts[1]);

        if (Instant.now().isBefore(expiry) && repositorySlug != null && !repositorySlug.trim().isEmpty()) {
            try {
                expiry = requireClient().fetchExpiry(config.getExpiryFile());
            } catch (IOException | DateTimeException ex) {
                System.err.println("Tanggal kedaluwarsa online belum dapat diperbarui.");
            }
        }

        try (FileChannel ch = SafeFileOps.openExclusiveChannel(config.getPatchLockFile());
             FileLock lock = ch.lock()) {
            if (!activeLine.equals(SafeFileOps.loadTextOrEmpty(config.getActiveFile()))) {
                return;
            }
            if (!Instant.now().isBefore(expiry)) {
                cleanupOwnedFiles();
                System.out.println("Masa berlaku berakhir; file dibersihkan.");
                return;
            }
            String updatedLine = parts[0] + " " + expiry;
            if (!updatedLine.equals(activeLine)) {
                SafeFileOps.writeTextAtomically(config.getActiveFile(), updatedLine);
            }
            Path cacheFile = config.resolveCacheFile(zipName);
            if (Files.isRegularFile(cacheFile, LinkOption.NOFOLLOW_LINKS)) {
                applyZipToTarget(cacheFile, expiry, updatedLine);
                if (!Instant.now().isBefore(expiry)) {
                    cleanupOwnedFiles();
                }
            }
        }
    }

    public void runServiceLoop() throws IOException {
        try (FileChannel ch = SafeFileOps.openExclusiveChannel(config.getServiceLockFile());
             FileLock lock = ch.tryLock()) {
            if (lock == null) {
                throw new IOException("Service plugin sudah berjalan.");
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> running = false));

            String savedVariant = SafeFileOps.loadTextOrEmpty(config.getVariantFile());
            if (config.isValidVariant(savedVariant) && repositorySlug != null && !repositorySlug.trim().isEmpty()) {
                try {
                    selectPreset(savedVariant, true);
                } catch (Exception ex) {
                    System.err.println(ex.getMessage() != null ? ex.getMessage() : "Gagal menerapkan ulang preset.");
                }
            }

            while (running && !Thread.currentThread().isInterrupted()) {
                long startNs = System.nanoTime();
                try {
                    checkOnce();
                } catch (Exception ex) {
                    System.err.println(ex.getMessage() != null ? ex.getMessage() : "Pemeriksaan berkala gagal.");
                }
                long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
                long sleepMs = Math.max(0L, SERVICE_INTERVAL_MS - elapsedMs);
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }
}
