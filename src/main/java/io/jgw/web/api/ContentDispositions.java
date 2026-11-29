package io.jgw.web.api;

import java.nio.charset.StandardCharsets;

/**
 * Builds a safe {@code Content-Disposition: attachment} header value from an untrusted file name (it comes from
 * Jenkins): RFC 6266 with an ASCII-only quoted {@code filename} fallback and an RFC 5987 {@code filename*}
 * ({@code UTF-8''...}) parameter. The result never contains control characters (no header injection), quotes,
 * backslashes or path separators inside the name, and is bounded in length.
 */
public final class ContentDispositions {

    static final String DEFAULT_NAME = "artifact";
    static final int MAX_NAME_CHARS = 200;

    private ContentDispositions() {
    }

    /** {@code attachment; filename="<ascii>"; filename*=UTF-8''<pct-encoded>}. */
    public static String attachment(String untrustedName) {
        String name = cleanName(untrustedName);
        String ascii = asciiFallback(name);
        String encoded = rfc5987(name);
        if (encoded.equals(ascii)) {
            return "attachment; filename=\"" + ascii + "\"";
        }
        return "attachment; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
    }

    /**
     * Last path component, without control/format characters, quotes, backslashes or separators; trimmed; never
     * empty, never {@code .} or {@code ..}; at most {@value #MAX_NAME_CHARS} code points.
     */
    static String cleanName(String untrusted) {
        if (untrusted == null) {
            return DEFAULT_NAME;
        }
        String s = untrusted;
        int cut = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (cut >= 0) {
            s = s.substring(cut + 1);
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (int i = 0; i < s.length() && count < MAX_NAME_CHARS; ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE
                    || type == Character.UNASSIGNED || type == Character.PRIVATE_USE) {
                continue;
            }
            if (cp == '"' || cp == '\\' || cp == '/' || cp == ';' || cp == '%' || cp == '*' || cp == '?'
                    || cp == ':' || cp == '<' || cp == '>' || cp == '|') {
                sb.append('_');
            } else {
                sb.appendCodePoint(Character.isWhitespace(cp) ? ' ' : cp);
            }
            count++;
        }
        String result = sb.toString().strip();
        while (result.startsWith(".")) {
            result = result.substring(1);
        }
        return result.isBlank() ? DEFAULT_NAME : result;
    }

    /** Printable ASCII only; everything else becomes {@code _}. */
    static String asciiFallback(String name) {
        StringBuilder sb = new StringBuilder(name.length());
        name.codePoints().forEach(cp -> sb.append(cp >= 0x20 && cp < 0x7F ? (char) cp : '_'));
        return sb.toString();
    }

    /** RFC 5987 {@code value-chars}: attr-char kept, every other UTF-8 byte percent-encoded. */
    static String rfc5987(String name) {
        StringBuilder sb = new StringBuilder();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xFF;
            boolean attrChar = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "!#$&+-.^_`|~".indexOf(c) >= 0;
            if (attrChar) {
                sb.append((char) c);
            } else {
                sb.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return sb.toString();
    }
}
