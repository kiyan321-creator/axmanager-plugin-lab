import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

public final class ExpiryValidator {

    public static final int MAX_EXPIRY_BYTES = 128;
    public static final ZoneOffset DISPLAY_OFFSET = ZoneOffset.ofHours(8);
    public static final DateTimeFormatter DISPLAY_FORMATTER =
            DateTimeFormatter.ofPattern("dd-MM-uuuu HH:mm 'WITA'", Locale.ROOT).withZone(DISPLAY_OFFSET);

    private static final String DATE_ONLY_REGEX = "[0-9]{4}-[0-9]{2}-[0-9]{2}";

    private ExpiryValidator() {
    }

    public static Instant readFromStream(InputStream input) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[MAX_EXPIRY_BYTES + 1];
        int read;
        while ((read = input.read(chunk)) != -1) {
            if (buffer.size() + read > MAX_EXPIRY_BYTES) {
                throw new IOException("Isi file kedaluwarsa melebihi batas " + MAX_EXPIRY_BYTES + " byte.");
            }
            buffer.write(chunk, 0, read);
        }
        String text = new String(buffer.toByteArray(), StandardCharsets.UTF_8).trim();
        return parse(text);
    }

    public static Instant parse(String rawText) throws IOException {
        if (rawText == null || rawText.trim().isEmpty()) {
            throw new IOException("Tanggal kedaluwarsa kosong.");
        }
        String value = rawText.trim();
        try {
            if (value.matches(DATE_ONLY_REGEX)) {
                return LocalDate.parse(value).plusDays(1L).atStartOfDay().toInstant(DISPLAY_OFFSET);
            }
            return OffsetDateTime.parse(value).toInstant();
        } catch (DateTimeException ex) {
            throw new IOException("Format tanggal kedaluwarsa tidak valid: " + value, ex);
        }
    }

    public static void ensureNotExpired(Instant expiry) throws IOException {
        ensureNotExpired(expiry, Instant.now());
    }

    public static void ensureNotExpired(Instant expiry, Instant now) throws IOException {
        if (expiry == null || now == null) {
            throw new IOException("Waktu pemeriksaan kedaluwarsa tidak valid.");
        }
        if (!now.isBefore(expiry)) {
            throw new IOException("Sudah kedaluwarsa sejak " + formatDisplay(expiry) + ".");
        }
    }

    public static String formatDisplay(Instant instant) {
        return DISPLAY_FORMATTER.format(instant);
    }
}
