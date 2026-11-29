package io.jgw.vault;

import java.io.ByteArrayOutputStream;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;

/**
 * Binary vault file format, version 1 (all integers big-endian):
 *
 * <pre>
 * header prefix:  magic "JGWVAULT" (8) | formatVersion u16 = 1 | kdfAlgorithm u8 = 1 (Argon2id v1.3)
 *                 | memoryKiB u32 | iterations u32 | parallelism u8 | saltLength u8 (16..64) | salt
 * key block:      wrapNonce (12) | wrappedKeyLength u16 (= 48) | wrappedKey (AES-256-GCM(KEK, dataKey) incl. tag)
 * payload block:  payloadNonce (12) | payloadLength u32 | payload (AES-256-GCM(dataKey, JSON) incl. tag)
 * </pre>
 *
 * AAD of the key wrap: {@value #PURPOSE_KEY_WRAP} + NUL + header prefix. AAD of the payload:
 * {@value #PURPOSE_PAYLOAD} + NUL + header prefix + key block. So the version, KDF parameters, salt and wrapped
 * key are all authenticated; flipping any of them makes unwrap or payload decryption fail. Nothing after the
 * payload is allowed.
 */
final class VaultFile {

    static final byte[] MAGIC = "JGWVAULT".getBytes(StandardCharsets.US_ASCII);
    static final int FORMAT_VERSION = 1;
    static final int KDF_ARGON2ID = 1;
    static final String PURPOSE_KEY_WRAP = "jgw-vault/v1/data-key";
    static final String PURPOSE_PAYLOAD = "jgw-vault/v1/payload";
    static final int MIN_SALT = 16;
    static final int MAX_SALT = 64;
    static final int WRAPPED_KEY_LENGTH = VaultCrypto.KEY_BYTES + VaultCrypto.TAG_BYTES;
    static final int MAX_PAYLOAD = 16 * 1024 * 1024;
    /**
     * Largest file the format allows (header well below 1 KiB + {@link #MAX_PAYLOAD}). The file is read with this
     * cap ({@link DataDirectory#read(String, int)}), so a huge or endless {@code vault.bin} blocks the vault
     * instead of exhausting memory.
     */
    static final int MAX_FILE_BYTES = MAX_PAYLOAD + 1024;

    /** Thrown for any structural problem; carries the block reason. */
    static final class FormatException extends Exception {
        private final BlockReason reason;

        FormatException(BlockReason reason, String message) {
            super(message);
            this.reason = reason;
        }

        BlockReason reason() {
            return reason;
        }
    }

    /** Everything before the payload block. Not secret. */
    record Header(KdfParams kdf, byte[] salt, byte[] wrapNonce, byte[] wrappedKey) {

        Header {
            Objects.requireNonNull(kdf);
            salt = salt.clone();
            wrapNonce = wrapNonce.clone();
            wrappedKey = wrappedKey.clone();
        }

        byte[] prefixBytes() {
            ByteBuffer b = ByteBuffer.allocate(MAGIC.length + 2 + 1 + 4 + 4 + 1 + 1 + salt.length).order(ByteOrder.BIG_ENDIAN);
            b.put(MAGIC).putShort((short) FORMAT_VERSION).put((byte) KDF_ARGON2ID)
                    .putInt(kdf.memoryKiB()).putInt(kdf.iterations()).put((byte) kdf.parallelism())
                    .put((byte) salt.length).put(salt);
            return b.array();
        }

        byte[] keyBlockBytes() {
            ByteBuffer b = ByteBuffer.allocate(VaultCrypto.NONCE_BYTES + 2 + wrappedKey.length);
            b.put(wrapNonce).putShort((short) wrappedKey.length).put(wrappedKey);
            return b.array();
        }

        byte[] keyWrapAad() {
            return concat(purpose(PURPOSE_KEY_WRAP), prefixBytes());
        }

        byte[] payloadAad() {
            return concat(purpose(PURPOSE_PAYLOAD), prefixBytes(), keyBlockBytes());
        }

        /** AAD for wrapping a key under the given (not yet known) prefix: used when building a new header. */
        static byte[] keyWrapAad(KdfParams kdf, byte[] salt) {
            return new Header(kdf, salt, new byte[VaultCrypto.NONCE_BYTES], new byte[0]).keyWrapAad();
        }

        @Override
        public String toString() {
            return "Header[kdf=" + kdf + "]";
        }
    }

    /** A parsed file. */
    record Parsed(Header header, byte[] payloadNonce, byte[] payloadCiphertext) {
        @Override
        public String toString() {
            return "Parsed[" + header + ", payloadLength=" + payloadCiphertext.length + "]";
        }
    }

    private VaultFile() {
    }

    static byte[] encode(Header h, byte[] payloadNonce, byte[] payloadCiphertext) {
        if (payloadNonce.length != VaultCrypto.NONCE_BYTES || payloadCiphertext.length > MAX_PAYLOAD) {
            throw new IllegalArgumentException("bad payload block");
        }
        ByteBuffer tail = ByteBuffer.allocate(VaultCrypto.NONCE_BYTES + 4 + payloadCiphertext.length);
        tail.put(payloadNonce).putInt(payloadCiphertext.length).put(payloadCiphertext);
        return concat(h.prefixBytes(), h.keyBlockBytes(), tail.array());
    }

    static Parsed parse(byte[] file, KdfPolicy policy) throws FormatException {
        ByteBuffer b = ByteBuffer.wrap(file).order(ByteOrder.BIG_ENDIAN);
        try {
            byte[] magic = new byte[MAGIC.length];
            b.get(magic);
            if (!Arrays.equals(magic, MAGIC)) {
                throw new FormatException(BlockReason.MALFORMED_FILE, "not a vault file");
            }
            int version = Short.toUnsignedInt(b.getShort());
            if (version != FORMAT_VERSION) {
                throw new FormatException(BlockReason.UNSUPPORTED_FORMAT_VERSION, "unsupported vault format version");
            }
            int alg = Byte.toUnsignedInt(b.get());
            if (alg != KDF_ARGON2ID) {
                throw new FormatException(BlockReason.MALFORMED_FILE, "unknown KDF algorithm");
            }
            long memory = Integer.toUnsignedLong(b.getInt());
            long iterations = Integer.toUnsignedLong(b.getInt());
            int parallelism = Byte.toUnsignedInt(b.get());
            if (!policy.accepts(memory, iterations, parallelism)) {
                throw new FormatException(BlockReason.KDF_PARAMS_OUT_OF_BOUNDS, "KDF parameters out of bounds");
            }
            int saltLength = Byte.toUnsignedInt(b.get());
            if (saltLength < MIN_SALT || saltLength > MAX_SALT) {
                throw new FormatException(BlockReason.MALFORMED_FILE, "bad salt length");
            }
            byte[] salt = new byte[saltLength];
            b.get(salt);
            byte[] wrapNonce = new byte[VaultCrypto.NONCE_BYTES];
            b.get(wrapNonce);
            int wrappedLength = Short.toUnsignedInt(b.getShort());
            if (wrappedLength != WRAPPED_KEY_LENGTH) {
                throw new FormatException(BlockReason.MALFORMED_FILE, "bad wrapped key length");
            }
            byte[] wrapped = new byte[wrappedLength];
            b.get(wrapped);
            byte[] payloadNonce = new byte[VaultCrypto.NONCE_BYTES];
            b.get(payloadNonce);
            long payloadLength = Integer.toUnsignedLong(b.getInt());
            if (payloadLength < VaultCrypto.TAG_BYTES || payloadLength > MAX_PAYLOAD || payloadLength != b.remaining()) {
                throw new FormatException(BlockReason.MALFORMED_FILE, "bad payload length");
            }
            byte[] payload = new byte[(int) payloadLength];
            b.get(payload);
            KdfParams kdf = new KdfParams((int) memory, (int) iterations, parallelism);
            return new Parsed(new Header(kdf, salt, wrapNonce, wrapped), payloadNonce, payload);
        } catch (BufferUnderflowException e) {
            throw new FormatException(BlockReason.MALFORMED_FILE, "truncated vault file");
        }
    }

    static byte[] purpose(String purpose) {
        byte[] p = purpose.getBytes(StandardCharsets.US_ASCII);
        return Arrays.copyOf(p, p.length + 1); // NUL separator
    }

    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] p : parts) {
            out.writeBytes(p);
        }
        return out.toByteArray();
    }
}
