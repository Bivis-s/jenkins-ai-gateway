package io.jgw.history;

import io.jgw.core.JournalEntry;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Encryption of {@link JournalEntry.Sensitive} details: AES-256-GCM, a random 96-bit nonce per record, 128-bit
 * tag. The AAD binds the format version, the purpose string and the row's identifying columns (time, request id,
 * source, operation, job, build, batch), so a blob copied into another row, or a row whose metadata was edited, fails
 * authentication.
 *
 * <p>Blob layout: {@code [version = 2][nonce 12][ciphertext||tag]}; no other version is read. Plaintext layout
 * (big-endian): {@code [hasQueueId u8][queueId i64][count i32] then count x ([len i32][name utf8][len i32][value
 * utf8])}, then {@code [hasDocument u8][len i32][document utf8]} (the JSON document of a batch event).
 */
final class DetailsCodec {

    static final byte FORMAT_V2 = 2;
    /** The details format of pre-release builds (decision E21): recognized only to report it, never read. */
    static final byte FORMAT_PRE_RELEASE = 1;
    static final String PURPOSE_V2 = "jgw/journal-details/v2";
    static final String TRUNCATED_DOCUMENT = "{\"truncated\":true}";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int MAX_PLAINTEXT = 4 * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Decoded details. */
    record Decoded(Map<String, String> parameters, Long queueId, String document) {
    }

    private DetailsCodec() {
    }

    /** {@code true} if there is anything worth storing. */
    static boolean hasContent(JournalEntry.Sensitive s) {
        return s != null && (!s.parameters().isEmpty() || s.queueId() != null || s.document() != null);
    }

    /** AAD of the given format (only {@link #FORMAT_V2} authenticates); it binds the batch number too. */
    static byte[] aad(byte format, long timeMs, String requestId, String source, String operation, String job,
                      String build, Long batch) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeByte(format);
            writeString(out, PURPOSE_V2);
            out.writeLong(timeMs);
            for (String s : new String[] {requestId, source, operation, job, build}) {
                if (s == null) {
                    out.writeByte(0);
                } else {
                    out.writeByte(1);
                    writeString(out, s);
                }
            }
            out.writeByte(batch == null ? 0 : 1);
            out.writeLong(batch == null ? 0L : batch);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    /** Whether a stored blob is in the details format of a pre-release build (not read, not a sign of tampering). */
    static boolean preRelease(byte[] blob) {
        return blob != null && blob.length > 0 && blob[0] == FORMAT_PRE_RELEASE;
    }

    /** The format byte of a stored blob, or 0 if it is not one this gateway writes. */
    static byte format(byte[] blob) {
        return blob == null || blob.length == 0 || blob[0] != FORMAT_V2 ? 0 : FORMAT_V2;
    }

    /**
     * Sanitizes, encodes and encrypts in format 2 ({@code aad} must be a format-2 AAD, see {@link #aad(byte, long,
     * String, String, String, String, String, Long)}). Throws on any crypto failure (e.g. a key destroyed by a vault
     * lock).
     */
    static byte[] encrypt(SecretKey key, JournalEntry.Sensitive s, byte[] aad) throws GeneralSecurityException {
        byte[] plain = encode(s);
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            RANDOM.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(plain);
            byte[] blob = new byte[1 + NONCE_BYTES + ct.length];
            blob[0] = FORMAT_V2;
            System.arraycopy(nonce, 0, blob, 1, NONCE_BYTES);
            System.arraycopy(ct, 0, blob, 1 + NONCE_BYTES, ct.length);
            return blob;
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** @throws GeneralSecurityException on authentication failure or any format problem */
    static Decoded decrypt(SecretKey key, byte[] blob, byte[] aad) throws GeneralSecurityException {
        if (blob == null || blob.length < 1 + NONCE_BYTES + TAG_BITS / 8 || format(blob) == 0 || aad.length == 0
                || aad[0] != blob[0]) {
            throw new GeneralSecurityException("Unknown journal details format");
        }
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, blob, 1, NONCE_BYTES));
        c.updateAAD(aad);
        byte[] plain = c.doFinal(blob, 1 + NONCE_BYTES, blob.length - 1 - NONCE_BYTES);
        try {
            return decode(plain);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static byte[] encode(JournalEntry.Sensitive s) {
        Map<String, String> sorted = new TreeMap<>();
        for (Map.Entry<String, String> e : s.parameters().entrySet()) {
            if (sorted.size() >= TextSanitizer.MAX_PARAMS) {
                break;
            }
            String name = TextSanitizer.clean(e.getKey(), TextSanitizer.MAX_PARAM_NAME);
            // Values keep line breaks (multi-line text parameters) but still lose other controls and tokens.
            String value = TextSanitizer.clean(e.getValue() == null ? "" : e.getValue(),
                    TextSanitizer.MAX_PARAM_VALUE, true);
            sorted.put(name, value);
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeByte(s.queueId() == null ? 0 : 1);
            out.writeLong(s.queueId() == null ? 0L : s.queueId());
            out.writeInt(sorted.size());
            for (Map.Entry<String, String> e : sorted.entrySet()) {
                writeString(out, e.getKey());
                writeString(out, e.getValue());
            }
            String document = document(s.document());
            out.writeByte(document == null ? 0 : 1);
            writeString(out, document == null ? "" : document);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    /** The document to store: {@code null} stays {@code null}; one over the size limit becomes a truncation marker. */
    static String document(String document) {
        if (document == null) {
            return null;
        }
        return document.getBytes(StandardCharsets.UTF_8).length > JournalEntry.Sensitive.MAX_DOCUMENT_BYTES
                ? TRUNCATED_DOCUMENT : document;
    }

    private static Decoded decode(byte[] plain) throws GeneralSecurityException {
        if (plain.length > MAX_PLAINTEXT) {
            throw new GeneralSecurityException("Journal details too large");
        }
        try (DataInputStream in = new DataInputStream(new java.io.ByteArrayInputStream(plain))) {
            boolean hasQueue = in.readByte() != 0;
            long queueId = in.readLong();
            int count = in.readInt();
            if (count < 0 || count > TextSanitizer.MAX_PARAMS) {
                throw new GeneralSecurityException("Bad journal details");
            }
            Map<String, String> params = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                params.put(readString(in), readString(in));
            }
            boolean hasDocument = in.readByte() != 0;
            String text = readString(in);
            String document = hasDocument ? text : null;
            if (in.available() != 0) {
                throw new GeneralSecurityException("Bad journal details");
            }
            return new Decoded(Collections.unmodifiableMap(params), hasQueue ? queueId : null, document);
        } catch (IOException e) {
            throw new GeneralSecurityException("Bad journal details", e);
        }
    }

    private static void writeString(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0 || len > in.available()) {
            throw new IOException("Bad length");
        }
        return new String(in.readNBytes(len), StandardCharsets.UTF_8);
    }
}
