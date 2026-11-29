package io.jgw.batch;

/** Cleaning of free text stored in or read from {@code batches.db}: control and format characters removed, length cut. */
final class BatchText {

    private BatchText() {
    }

    /**
     * Removes control and format characters (also line breaks) and cuts to {@code max} characters without
     * splitting a surrogate pair. {@code null} stays {@code null}.
     */
    static String clean(String s, int max) {
        if (s == null) {
            return null;
        }
        StringBuilder b = new StringBuilder(Math.min(s.length(), max));
        for (int i = 0; i < s.length() && b.length() < max; ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.FORMAT || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR || type == Character.SURROGATE) {
                continue;
            }
            if (b.length() + Character.charCount(cp) > max) {
                break;
            }
            b.appendCodePoint(cp);
        }
        return b.toString();
    }
}
