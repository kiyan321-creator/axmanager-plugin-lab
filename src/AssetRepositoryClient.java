import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import javax.net.ssl.HttpsURLConnection;

public final class AssetRepositoryClient {

    private static final int MAX_REDIRECTS = 5;
    private static final int CONNECT_TIMEOUT_MS = 7000;
    private static final int READ_TIMEOUT_MS = 10000;
    private static final int BUFFER_BYTES = 16 * 1024;

    private static final Set<String> ALLOWED_HOSTS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "github.com",
            "raw.githubusercontent.com",
            "release-assets.githubusercontent.com",
            "objects.githubusercontent.com"
    )));

    private final String repositorySlug;

    public AssetRepositoryClient(String repositorySlug) throws IOException {
        if (repositorySlug == null || !repositorySlug.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")) {
            throw new IOException("Format repositori GitHub tidak valid (harus owner/repo).");
        }
        this.repositorySlug = repositorySlug;
    }

    public String getRepositorySlug() {
        return repositorySlug;
    }

    public Instant fetchExpiry(String expiryFileName) throws IOException {
        if (!PluginConfig.DEFAULT_EXPIRY_FILE.equals(expiryFileName)
                && !PluginConfig.ALT_EXPIRY_FILE.equals(expiryFileName)) {
            throw new IOException("File kedaluwarsa tidak valid: " + expiryFileName);
        }
        String url = "https://raw.githubusercontent.com/" + repositorySlug + "/refs/heads/main/" + expiryFileName;
        HttpsURLConnection connection = openVerifiedConnection(url);
        try (InputStream in = connection.getInputStream()) {
            return ExpiryValidator.readFromStream(in);
        } finally {
            connection.disconnect();
        }
    }

    public Path downloadVerifiedAsset(
            String releaseTag,
            String assetFileName,
            String expectedSha256Hex,
            long expectedSizeBytes,
            Path cacheDir,
            Instant expiryLimit) throws IOException {
        if (expectedSizeBytes <= 0) {
            throw new IOException("Ukuran aset yang diharapkan tidak valid.");
        }
        byte[] expectedDigest = decodeSha256Hex(expectedSha256Hex);
        Files.createDirectories(cacheDir);

        String downloadUrl = "https://github.com/" + repositorySlug
                + "/releases/download/" + releaseTag + "/" + assetFileName;

        Path tempFile = Files.createTempFile(cacheDir, ".dl-", ".part");
        HttpsURLConnection connection = openVerifiedConnection(downloadUrl);
        try {
            MessageDigest digest = newSha256();
            long totalRead = 0L;
            try (InputStream in = connection.getInputStream();
                 OutputStream out = Files.newOutputStream(tempFile)) {
                byte[] buffer = new byte[BUFFER_BYTES];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    totalRead += n;
                    if (totalRead > expectedSizeBytes) {
                        throw new IOException("Ukuran unduhan melebihi batas rilis.");
                    }
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
            }
            if (totalRead != expectedSizeBytes || !MessageDigest.isEqual(expectedDigest, digest.digest())) {
                throw new IOException("File unduhan tidak cocok dengan ukuran atau SHA-256 rilis.");
            }
            if (expiryLimit != null) {
                ExpiryValidator.ensureNotExpired(expiryLimit);
            }
            Path finalPath = cacheDir.resolve(assetFileName);
            SafeFileOps.replaceSafely(tempFile, finalPath);
            return finalPath;
        } finally {
            connection.disconnect();
            Files.deleteIfExists(tempFile);
        }
    }

    public static boolean matchesLocalCache(Path localFile, String expectedSha256Hex, long expectedSizeBytes)
            throws IOException {
        if (!Files.isRegularFile(localFile, LinkOption.NOFOLLOW_LINKS)
                || Files.size(localFile) != expectedSizeBytes) {
            return false;
        }
        byte[] expectedDigest = decodeSha256Hex(expectedSha256Hex);
        MessageDigest digest = newSha256();
        try (InputStream in = Files.newInputStream(localFile)) {
            byte[] buffer = new byte[BUFFER_BYTES];
            int n;
            while ((n = in.read(buffer)) != -1) {
                digest.update(buffer, 0, n);
            }
        }
        return MessageDigest.isEqual(expectedDigest, digest.digest());
    }

    public static HttpsURLConnection openVerifiedConnection(String startUrl) throws IOException {
        URL current = new URL(startUrl);
        for (int hop = 0; hop < MAX_REDIRECTS; hop++) {
            validateGitHubHttpsUrl(current);
            HttpsURLConnection conn = (HttpsURLConnection) current.openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            try {
                int code = conn.getResponseCode();
                if (code == HttpsURLConnection.HTTP_OK) {
                    return conn;
                }
                if (isRedirect(code)) {
                    String location = conn.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        throw new IOException("Redirect GitHub tidak memiliki header Location.");
                    }
                    current = new URL(current, location);
                    conn.disconnect();
                    continue;
                }
                throw new IOException("GitHub mengembalikan HTTP " + code + ".");
            } catch (Throwable error) {
                conn.disconnect();
                if (error instanceof IOException) {
                    throw (IOException) error;
                }
                throw new IOException("Gagal membuka koneksi HTTPS: " + error.getMessage(), error);
            }
        }
        throw new IOException("Pengalihan unduhan GitHub terlalu banyak (lebih dari " + MAX_REDIRECTS + ").");
    }

    private static void validateGitHubHttpsUrl(URL url) throws IOException {
        int port = url.getPort();
        boolean validPort = (port == -1 || port == 443);
        if (!"https".equals(url.getProtocol())
                || url.getUserInfo() != null
                || !validPort
                || !ALLOWED_HOSTS.contains(url.getHost())) {
            throw new IOException("Alamat unduhan GitHub tidak valid.");
        }
    }

    private static boolean isRedirect(int code) {
        return code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("Algoritma SHA-256 tidak tersedia di perangkat.", ex);
        }
    }

    public static byte[] decodeSha256Hex(String hex) throws IOException {
        if (hex == null || hex.length() != 64 || !hex.matches("[a-f0-9]{64}")) {
            throw new IOException("Format hash SHA-256 tidak valid.");
        }
        byte[] out = new byte[32];
        for (int i = 0; i < 32; i++) {
            int pos = i * 2;
            out[i] = (byte) Integer.parseInt(hex.substring(pos, pos + 2), 16);
        }
        return out;
    }
}
