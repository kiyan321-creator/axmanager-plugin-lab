import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.regex.Pattern;

public final class PluginConfig {

    public static final String MODE_COMBAT = "combat";
    public static final String RELEASE_COMBAT = "super-combat-v1";
    public static final String DEFAULT_EXPIRY_FILE = "expiry.txt";
    public static final String ALT_EXPIRY_FILE = "expiry7d.txt";

    private static final Pattern RELEASE_DRONE_PATTERN = Pattern.compile("drone-v[1-9][0-9]*");
    private static final Pattern CACHE_REVISION_PATTERN = Pattern.compile("[0-9]{0,6}");
    private static final Pattern VARIANT_DRONE_PATTERN = Pattern.compile("[1-5]");
    private static final Pattern VARIANT_COMBAT_PATTERN = Pattern.compile("(?:horizontal|vertical)-[1-5]");
    private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("[a-f0-9]{64}");
    private static final Pattern FILE_SIZE_PATTERN = Pattern.compile("[1-9][0-9]{0,7}");

    private final Path moduleDir;
    private final Path sharedDir;
    private final Path targetDir;
    private final Path stateDir;
    private final Path variantFile;
    private final Path activeFile;
    private final Path serviceLockFile;
    private final Path patchLockFile;
    private final Path targetsDir;

    private final String mode;
    private final boolean combatMode;
    private final boolean multiPackage;
    private final String variantRegex;
    private final String ownershipPrefix;
    private final String releaseTag;
    private final String cacheKey;
    private final String expiryFile;
    private final Properties properties;

    public static final class AssetMetadata {
        private final String sha256;
        private final long sizeBytes;

        public AssetMetadata(String sha256, long sizeBytes) {
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
        }

        public String getSha256() {
            return sha256;
        }

        public long getSizeBytes() {
            return sizeBytes;
        }
    }

    private PluginConfig(
            Path moduleDir,
            Path sharedDir,
            Path targetDir,
            String mode,
            Properties properties,
            String releaseTag,
            String cacheKey,
            String expiryFile,
            boolean multiPackage) {
        this.moduleDir = moduleDir;
        this.sharedDir = sharedDir;
        this.targetDir = targetDir;
        this.mode = mode;
        this.combatMode = MODE_COMBAT.equals(mode);
        this.multiPackage = multiPackage;
        this.properties = properties;
        this.releaseTag = releaseTag;
        this.cacheKey = cacheKey;
        this.expiryFile = expiryFile;

        this.variantRegex = this.combatMode ? VARIANT_COMBAT_PATTERN.pattern() : VARIANT_DRONE_PATTERN.pattern();
        this.ownershipPrefix = this.combatMode ? (RELEASE_COMBAT + ":") : ("drone-" + mode + "-");

        this.variantFile = moduleDir.resolve(".state/variant");
        this.stateDir = this.variantFile.getParent();
        this.activeFile = sharedDir.resolve("active");
        this.serviceLockFile = sharedDir.resolve(mode + ".service");
        this.patchLockFile = sharedDir.resolve("patch.lock");
        this.targetsDir = sharedDir.resolve(mode + ".targets");
    }

    public static PluginConfig load(Path moduleDir, Path sharedDir, Path targetDir, String mode) throws IOException {
        if (moduleDir == null || sharedDir == null || targetDir == null) {
            throw new IOException("Direktori konfigurasi plugin tidak boleh kosong.");
        }
        if (mode == null || !mode.matches("horizontal|vertical|combat")) {
            throw new IOException("Mode plugin tidak valid: " + mode);
        }

        Path stateDir = moduleDir.resolve(".state");
        Files.createDirectories(stateDir);
        Files.createDirectories(sharedDir);

        Properties props = new Properties();
        Path assetsPropsFile = moduleDir.resolve("assets.properties");
        try (InputStream in = Files.newInputStream(assetsPropsFile)) {
            props.load(in);
        }

        boolean isCombat = MODE_COMBAT.equals(mode);
        String release = props.getProperty("release", "");
        if (isCombat) {
            if (!RELEASE_COMBAT.equals(release)) {
                throw new IOException("Tag rilis plugin tidak valid.");
            }
        } else {
            if (!RELEASE_DRONE_PATTERN.matcher(release).matches()) {
                throw new IOException("Tag rilis plugin tidak valid.");
            }
        }

        String cacheRev = props.getProperty("cacheRevision", "");
        if (!CACHE_REVISION_PATTERN.matcher(cacheRev).matches()) {
            throw new IOException("Revisi cache tidak valid.");
        }
        String cacheKey = cacheRev.isEmpty() ? release : (release + "-r" + cacheRev);

        String expiryFile = props.getProperty("expiryFile", DEFAULT_EXPIRY_FILE);
        if (!DEFAULT_EXPIRY_FILE.equals(expiryFile) && !ALT_EXPIRY_FILE.equals(expiryFile)) {
            throw new IOException("File kedaluwarsa tidak valid: " + expiryFile);
        }

        boolean multiPackage = !isCombat && "true".equals(props.getProperty("multiPackage"));

        return new PluginConfig(
                moduleDir,
                sharedDir,
                targetDir,
                mode,
                props,
                release,
                cacheKey,
                expiryFile,
                multiPackage);
    }

    public AssetMetadata getAssetMetadata(String variant) throws IOException {
        if (!isValidVariant(variant)) {
            throw new IOException("Pilihan preset tidak valid: " + variant);
        }
        String raw = properties.getProperty(variant, "");
        String[] parts = raw.trim().split("\\s+");
        if (parts.length != 2
                || !SHA256_HEX_PATTERN.matcher(parts[0]).matches()
                || !FILE_SIZE_PATTERN.matcher(parts[1]).matches()) {
            throw new IOException("Metadata aset untuk varian " + variant + " tidak valid.");
        }
        return new AssetMetadata(parts[0], Long.parseLong(parts[1]));
    }

    public boolean isValidVariant(String variant) {
        return variant != null && variant.matches(variantRegex);
    }

    public String resolveZipFileName(String variant) throws IOException {
        if (!isValidVariant(variant)) {
            throw new IOException("Pilihan preset tidak valid: " + variant);
        }
        String prefix = combatMode ? "drone-" : ownershipPrefix;
        return prefix + variant + ".zip";
    }

    public String resolveStatusToken(String zipFileName) {
        return combatMode ? (ownershipPrefix + zipFileName) : zipFileName;
    }

    public String extractZipNameFromStatus(String statusZipToken) throws IOException {
        if (statusZipToken == null) {
            throw new IOException("Status patch plugin tidak valid.");
        }
        String prefix = combatMode ? (ownershipPrefix + "drone-") : ownershipPrefix;
        if (statusZipToken.matches(Pattern.quote(prefix) + variantRegex + "\\.zip")) {
            return combatMode ? statusZipToken.substring(ownershipPrefix.length()) : statusZipToken;
        }
        throw new IOException("Status patch plugin tidak valid.");
    }

    public Path resolveCacheFile(String zipFileName) {
        return stateDir.resolve(cacheKey).resolve(zipFileName);
    }

    public Path getModuleDir() { return moduleDir; }
    public Path getSharedDir() { return sharedDir; }
    public Path getTargetDir() { return targetDir; }
    public Path getStateDir() { return stateDir; }
    public Path getVariantFile() { return variantFile; }
    public Path getActiveFile() { return activeFile; }
    public Path getServiceLockFile() { return serviceLockFile; }
    public Path getPatchLockFile() { return patchLockFile; }
    public Path getTargetsDir() { return targetsDir; }
    public String getMode() { return mode; }
    public boolean isCombatMode() { return combatMode; }
    public boolean isMultiPackage() { return multiPackage; }
    public String getVariantRegex() { return variantRegex; }
    public String getOwnershipPrefix() { return ownershipPrefix; }
    public String getReleaseTag() { return releaseTag; }
    public String getCacheKey() { return cacheKey; }
    public String getExpiryFile() { return expiryFile; }
}
