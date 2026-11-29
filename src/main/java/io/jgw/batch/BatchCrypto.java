package io.jgw.batch;

import io.jgw.core.ParamDefinition;
import io.jgw.core.ParamKind;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Encryption of the parameter data of batch runs: AES-256-GCM with the vault's batch key, a random 96-bit nonce
 * per blob and a 128-bit tag.
 *
 * <p>Blob layout: {@code [version=1][nonce 12][ciphertext||tag]}. The AAD is
 * {@code "jgw/batch-run/v2" NUL kind NUL batch(i64) len(i32) batch-id position(i32) len(i32) job-full-name(UTF-8)}
 * with kind {@code values} or {@code definitions}. Binding the batch number, the random batch id, the position and the
 * job name means that an edited {@code job} column, a blob moved to another column, or a blob copied to another
 * batch (also an earlier batch with the same number) or position fails authentication: the run is then damaged.
 *
 * <p><b>Row seals</b> (decision H15). All columns of a batch row and of each run row (for a run row also its two
 * encrypted blobs, as stored) are authenticated with the
 * same key and blob format over an empty plaintext (a GMAC), with the AAD {@code purpose NUL content}:
 * {@value #HEADER_PURPOSE} for a batch row, {@value #RUN_STATE_PURPOSE} for a run row. The content is built by
 * {@code BatchStore} from the stored values exactly as read (see {@link #column}); the columns added in version 4
 * of {@code batches.db} are appended only when not NULL (see {@link #optionalColumn}).
 *
 * <p><b>Jenkins connection of a delayed batch</b> (decision H21). A launched batch with a delay between its runs is bound
 * to the Jenkins connection it was launched with by a seal of the same kind with the purpose {@value #JENKINS_PURPOSE}
 * over {@link #jenkinsContent}: the batch number, the random batch id, the connection URL and the Jenkins user name.
 * The seal verifies only for exactly these values, so a later connection with another URL or user name, a seal copied
 * from another batch, and an edited seal all fail.
 *
 * <p>Plaintexts are UTF-8 JSON built from explicit fields: values {@code {"NAME":"value",...}} sorted by name;
 * definitions {@code [{"name","type","default","choices","description"}]}.
 *
 * <p><b>Template tags.</b> A template is authenticated with the same key and the same blob format, but with an empty
 * plaintext (AES-GCM over no data, i.e. a GMAC) and its own AAD:
 * {@code "jgw/batch-template/v1" NUL "template" NUL id(i64) name created(i64) description clonedFrom clonedFromName
 * count(i32) (position(i32) job)*}, each text as {@code len(i32) UTF-8} and each nullable field preceded by a
 * presence byte. The purpose string differs from the run AAD's, so a run blob can never pass as a template tag or the
 * other way round. Binding the id, every stored column, the number of items and each position with its job means
 * that an edited, moved, added, removed or copied item, an edited name or description, and a tag copied from another
 * template all fail authentication (see {@link #templateAad}).
 */
final class BatchCrypto {

    static final byte VERSION = 1;
    static final String PURPOSE = "jgw/batch-run/v2";
    static final String TEMPLATE_PURPOSE = "jgw/batch-template/v1";
    static final String HEADER_PURPOSE = "jgw/batch-header/v1";
    static final String RUN_STATE_PURPOSE = "jgw/batch-run-state/v1";
    static final String JENKINS_PURPOSE = "jgw/batch-jenkins/v1";
    static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    /** Upper bound of one plaintext (and so of one blob), far above any real parameter set. */
    static final int MAX_PLAINTEXT_BYTES = 4 * 1024 * 1024;
    private static final int MAX_ENTRIES = 1000;
    private static final Set<String> DEFINITION_KEYS = Set.of("name", "type", "default", "choices", "description");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    enum Kind {
        VALUES("values"), DEFINITIONS("definitions"), TEMPLATE("template");

        final String label;

        Kind(String label) {
            this.label = label;
        }
    }

    private BatchCrypto() {
    }

    static byte[] aad(Kind kind, long batch, byte[] batchId, int position, String job) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(96 + job.length());
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.write(PURPOSE.getBytes(StandardCharsets.UTF_8));
            out.writeByte(0);
            out.write(kind.label.getBytes(StandardCharsets.UTF_8));
            out.writeByte(0);
            out.writeLong(batch);
            out.writeInt(batchId.length);
            out.write(batchId);
            out.writeInt(position);
            byte[] j = job.getBytes(StandardCharsets.UTF_8);
            out.writeInt(j.length);
            out.write(j);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    static byte[] encrypt(SecretKey key, Kind kind, long batch, byte[] batchId, int position, String job,
                          byte[] plaintext) {
        if (kind == Kind.TEMPLATE) {
            throw new IllegalArgumentException("templates are sealed with sealTemplate");
        }
        return encrypt(key, aad(kind, batch, batchId, position, job), plaintext);
    }

    private static byte[] encrypt(SecretKey key, byte[] aad, byte[] plaintext) {
        if (plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new IllegalArgumentException("run data too large");
        }
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, requireKey(key), new GCMParameterSpec(TAG_BITS, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(plaintext);
            byte[] blob = new byte[1 + NONCE_BYTES + ct.length];
            blob[0] = VERSION;
            System.arraycopy(nonce, 0, blob, 1, NONCE_BYTES);
            System.arraycopy(ct, 0, blob, 1 + NONCE_BYTES, ct.length);
            return blob;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM unavailable", e);
        }
    }

    /** @throws GeneralSecurityException if the blob is malformed or does not authenticate for this AAD */
    static byte[] decrypt(SecretKey key, Kind kind, long batch, byte[] batchId, int position, String job, byte[] blob)
            throws GeneralSecurityException {
        if (kind == Kind.TEMPLATE) {
            throw new GeneralSecurityException("templates are checked with verifyTemplate");
        }
        return decrypt(key, aad(kind, batch, batchId, position, job), blob);
    }

    // ------------------------------------------------------------------ row seals

    /**
     * Appends one stored column value to the content of a row seal: a type byte ({@code 0} NULL, {@code 1} integer,
     * {@code 2} text, {@code 3} blob, {@code 4} real) and the value ({@code i64}; {@code len(i32)} and the bytes, text
     * as UTF-8; the IEEE bits as {@code i64}). The type is part of the content, so a value stored with another type
     * fails too.
     *
     * @throws IllegalArgumentException for any other value type
     */
    static void column(DataOutputStream out, Object value) throws IOException {
        switch (value) {
            case null -> out.writeByte(0);
            case Integer i -> {
                out.writeByte(1);
                out.writeLong(i);
            }
            case Long l -> {
                out.writeByte(1);
                out.writeLong(l);
            }
            case String t -> {
                out.writeByte(2);
                writeText(out, t);
            }
            case byte[] b -> {
                out.writeByte(3);
                out.writeInt(b.length);
                out.write(b);
            }
            case Double d -> {
                out.writeByte(4);
                out.writeLong(Double.doubleToRawLongBits(d));
            }
            case Float f -> {
                out.writeByte(4);
                out.writeLong(Double.doubleToRawLongBits(f));
            }
            default -> throw new IllegalArgumentException("unexpected column type");
        }
    }

    /** Type byte of an optional column ({@link #optionalColumn}); never used by {@link #column}. */
    static final int OPTIONAL_COLUMN_TAG = 5;

    /**
     * Appends a column added in {@code batches.db} version 4 to the content of a row seal, <b>only when its value is
     * not NULL</b>: the tag byte {@value #OPTIONAL_COLUMN_TAG}, the column name as {@code len(i32) UTF-8}, and the value
     * as in {@link #column} (type byte and value). A NULL value appends nothing, so a row without values in the new
     * columns has exactly its version 3 content and its version 3 seal still verifies.
     *
     * <p>Why no version 3 content equals a content with an extension: the version 3 content is
     * {@code [len(i32) batch-id] count(i32) column*count}, and every column is self-delimiting (a type byte, then a fixed
     * 8 bytes or a length prefix and that many bytes). Read from its start, a content therefore ends after exactly
     * {@code count} columns; no valid version 3 content is a proper prefix of another one. A content with an
     * extension is a complete version 3 content followed by at least one more byte, so it cannot be equal to any
     * version 3 content. The extensions follow in a fixed order, each starting with its own tag and name, so two
     * different sets of present values never give the same bytes either. The tag {@value #OPTIONAL_COLUMN_TAG} is no
     * column type, so the bytes cannot be read as one more column.
     *
     * @throws IllegalArgumentException for a value type {@link #column} does not accept
     */
    static void optionalColumn(DataOutputStream out, String name, Object value) throws IOException {
        if (value == null) {
            return;
        }
        out.writeByte(OPTIONAL_COLUMN_TAG);
        writeText(out, name);
        column(out, value);
    }

    private static byte[] sealAad(String purpose, byte[] content) {
        byte[] p = purpose.getBytes(StandardCharsets.UTF_8);
        byte[] aad = new byte[p.length + 1 + content.length];
        System.arraycopy(p, 0, aad, 0, p.length);
        System.arraycopy(content, 0, aad, p.length + 1, content.length);
        return aad;
    }

    /** A fresh seal of {@code content}: a blob over an empty plaintext with the AAD {@code purpose NUL content}. */
    static byte[] seal(SecretKey key, String purpose, byte[] content) {
        return encrypt(key, sealAad(purpose, content), new byte[0]);
    }

    /** @return {@code true} only if {@code seal} authenticates {@code content} for {@code purpose}; never throws */
    static boolean verifySeal(SecretKey key, String purpose, byte[] content, byte[] seal) {
        try {
            return decrypt(key, sealAad(purpose, content), seal).length == 0;
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    private static byte[] decrypt(SecretKey key, byte[] aad, byte[] blob) throws GeneralSecurityException {
        if (blob == null || blob.length < 1 + NONCE_BYTES + TAG_BITS / 8 || blob[0] != VERSION
                || blob.length > 1 + NONCE_BYTES + MAX_PLAINTEXT_BYTES + TAG_BITS / 8) {
            throw new GeneralSecurityException("malformed run data");
        }
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, requireKey(key),
                new GCMParameterSpec(TAG_BITS, Arrays.copyOfRange(blob, 1, 1 + NONCE_BYTES)));
        c.updateAAD(aad);
        return c.doFinal(blob, 1 + NONCE_BYTES, blob.length - 1 - NONCE_BYTES);
    }

    /**
     * The content of the Jenkins connection seal of a batch: {@code batch(i64) len(i32) batch-id len(i32) url
     * len(i32) username}, texts as UTF-8.
     */
    static byte[] jenkinsContent(long batch, byte[] batchId, String url, String username) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64 + url.length() + username.length());
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.writeLong(batch);
            out.writeInt(batchId.length);
            out.write(batchId);
            writeText(out, url);
            writeText(out, username);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    // ------------------------------------------------------------------ template tags

    /**
     * The stored columns of a template exactly as they are in {@code batches.db}, the input of its tag.
     *
     * @param id             template id
     * @param name           {@code template.name}
     * @param description    {@code template.description}, or {@code null}
     * @param clonedFrom     {@code template.cloned_from}, or {@code null}
     * @param clonedFromName {@code template.cloned_from_name}, or {@code null}
     * @param createdMs      {@code template.created_ms}
     * @param jobs           {@code template_item.job} by position 1..n
     */
    record TemplateFields(long id, String name, String description, Long clonedFrom, String clonedFromName,
                          long createdMs, List<String> jobs) {
        TemplateFields {
            java.util.Objects.requireNonNull(name, "name");
            jobs = List.copyOf(jobs);
        }
    }

    /** The AAD of a template tag (see the class comment). */
    static byte[] templateAad(TemplateFields t) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
        try (DataOutputStream out = new DataOutputStream(bos)) {
            out.write(TEMPLATE_PURPOSE.getBytes(StandardCharsets.UTF_8));
            out.writeByte(0);
            out.write(Kind.TEMPLATE.label.getBytes(StandardCharsets.UTF_8));
            out.writeByte(0);
            out.writeLong(t.id());
            writeText(out, t.name());
            out.writeLong(t.createdMs());
            writeOptionalText(out, t.description());
            if (t.clonedFrom() == null) {
                out.writeByte(0);
            } else {
                out.writeByte(1);
                out.writeLong(t.clonedFrom());
            }
            writeOptionalText(out, t.clonedFromName());
            out.writeInt(t.jobs().size());
            int position = 0;
            for (String job : t.jobs()) {
                out.writeInt(++position);
                writeText(out, job);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bos.toByteArray();
    }

    private static void writeOptionalText(DataOutputStream out, String s) throws IOException {
        if (s == null) {
            out.writeByte(0);
        } else {
            out.writeByte(1);
            writeText(out, s);
        }
    }

    private static void writeText(DataOutputStream out, String s) throws IOException {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.writeInt(b.length);
        out.write(b);
    }

    /** A fresh tag for the template: a blob over an empty plaintext with {@link #templateAad}. */
    static byte[] sealTemplate(SecretKey key, TemplateFields t) {
        return encrypt(key, templateAad(t), new byte[0]);
    }

    /**
     * @return {@code true} only if {@code tag} authenticates exactly these stored columns under {@code key}; never
     *         throws for a bad tag
     */
    static boolean verifyTemplate(SecretKey key, TemplateFields t, byte[] tag) {
        try {
            return decrypt(key, templateAad(t), tag).length == 0;
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    private static SecretKey requireKey(SecretKey key) throws java.security.InvalidKeyException {
        byte[] encoded = key == null ? null : key.getEncoded();
        if (encoded == null || encoded.length != KEY_BYTES || !"AES".equalsIgnoreCase(key.getAlgorithm())) {
            throw new java.security.InvalidKeyException("batch key must be a 256-bit AES key");
        }
        Arrays.fill(encoded, (byte) 0);
        return key;
    }

    // ------------------------------------------------------------------ plaintext encoding

    static byte[] encodeValues(Map<String, String> values) {
        ObjectNode o = MAPPER.createObjectNode();
        for (Map.Entry<String, String> e : new TreeMap<>(values).entrySet()) {
            if (e.getKey() == null || e.getKey().isEmpty() || e.getValue() == null) {
                throw new IllegalArgumentException("parameter names and values must not be empty or null");
            }
            o.put(e.getKey(), e.getValue());
        }
        return MAPPER.writeValueAsBytes(o);
    }

    /** @throws IllegalArgumentException if the plaintext is not a values document */
    static Map<String, String> decodeValues(byte[] json) {
        JsonNode root = MAPPER.readTree(json);
        if (root == null || !root.isObject() || root.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("bad values document");
        }
        Map<String, String> out = new TreeMap<>();
        for (Map.Entry<String, JsonNode> e : root.properties()) {
            if (e.getKey().isEmpty() || !e.getValue().isString()) {
                throw new IllegalArgumentException("bad values document");
            }
            out.put(e.getKey(), e.getValue().stringValue());
        }
        return out;
    }

    static byte[] encodeDefinitions(List<ParamDefinition> definitions) {
        ArrayNode a = MAPPER.createArrayNode();
        for (ParamDefinition d : definitions) {
            ObjectNode o = a.addObject();
            o.put("name", d.name());
            o.put("type", d.type().label());
            if (d.defaultValue() == null) {
                o.putNull("default");
            } else {
                o.put("default", d.defaultValue());
            }
            ArrayNode choices = o.putArray("choices");
            d.choices().forEach(choices::add);
            if (d.description() == null) {
                o.putNull("description");
            } else {
                o.put("description", d.description());
            }
        }
        return MAPPER.writeValueAsBytes(a);
    }

    /** @throws IllegalArgumentException if the plaintext is not a definitions document */
    static List<ParamDefinition> decodeDefinitions(byte[] json) {
        JsonNode root = MAPPER.readTree(json);
        if (root == null || !root.isArray() || root.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("bad definitions document");
        }
        List<ParamDefinition> out = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (JsonNode d : root) {
            if (!d.isObject()) {
                throw new IllegalArgumentException("bad definitions document");
            }
            for (Map.Entry<String, JsonNode> e : d.properties()) {
                if (!DEFINITION_KEYS.contains(e.getKey())) {
                    throw new IllegalArgumentException("bad definitions document");
                }
            }
            String name = text(d.get("name"), false);
            if (!names.add(name)) {
                throw new IllegalArgumentException("duplicate parameter definition");
            }
            ParamKind type = ParamKind.ofLabel(text(d.get("type"), false));
            JsonNode choicesNode = d.get("choices");
            List<String> choices = new ArrayList<>();
            if (choicesNode != null && !choicesNode.isNull()) {
                if (!choicesNode.isArray() || choicesNode.size() > MAX_ENTRIES) {
                    throw new IllegalArgumentException("bad definitions document");
                }
                for (JsonNode c : choicesNode) {
                    choices.add(text(c, false));
                }
            }
            out.add(new ParamDefinition(name, type, text(d.get("default"), true), choices,
                    text(d.get("description"), true)));
        }
        return out;
    }

    private static String text(JsonNode n, boolean nullable) {
        if (n == null || n.isNull()) {
            if (nullable) {
                return null;
            }
            throw new IllegalArgumentException("bad definitions document");
        }
        if (!n.isString()) {
            throw new IllegalArgumentException("bad definitions document");
        }
        return n.stringValue();
    }
}
