package io.jgw.jenkins;

import com.sun.net.httpserver.HttpExchange;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Fake {@code logText/progressiveText} endpoints that behave like Jenkins 2.580 (see API-NOTES.md). */
final class ConsoleFakes {

    static final String ESC = "\u001B";
    static final String NOTE = ESC + "[8mha:////4G0el+rdR/JNgGwvu/AAAAlx+LCAAAAAAAAP9b85aBtbiIQTGjNKU4P08vOT+vOD8nVc83PyU1x6OyILUoJzMv2y+/JJUBAhiZGBgqihhk0NSjKDWzXb3RdlLBUSYGJk8GtpzUvPSSDB8G5tK8kqJSEAAOGZZZbQAAAA==" + ESC + "[0m";

    private ConsoleFakes() {
    }

    /** Jenkins' LF -> CRLF conversion. */
    static byte[] crlf(byte[] raw, int from) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + raw.length / 10);
        for (int i = from; i < raw.length; i++) {
            if (raw[i] == '\n' && (i == 0 || raw[i - 1] != '\r')) {
                out.write('\r');
            }
            out.write(raw[i]);
        }
        return out.toByteArray();
    }

    static long start(HttpExchange ex) {
        String q = ex.getRequestURI().getRawQuery();
        if (q != null) {
            for (String p : q.split("&")) {
                if (p.startsWith("start=")) {
                    return Long.parseLong(p.substring(6));
                }
            }
        }
        return 0;
    }

    /** Serves a fixed raw log. {@code start > size} restarts at 0, like Jenkins. */
    static FakeJenkins.Handler fixed(String rawLog, boolean running) {
        return fixed(rawLog.getBytes(StandardCharsets.UTF_8), running);
    }

    /** Serves fixed raw bytes (which may end inside a UTF-8 sequence). */
    static FakeJenkins.Handler fixed(byte[] raw, boolean running) {
        return ex -> {
            long start = start(ex);
            if (start > raw.length) {
                start = 0;
            }
            byte[] body = crlf(raw, (int) start);
            ex.getResponseHeaders().set("Content-Type", "text/plain;charset=utf-8");
            ex.getResponseHeaders().set("X-Text-Size", Integer.toString(raw.length));
            ex.getResponseHeaders().set("X-Jenkins", "2.580.2");
            if (running) {
                ex.getResponseHeaders().set("X-More-Data", "true");
            }
            if (ex.getRequestMethod().equals("HEAD") || body.length == 0) {
                ex.sendResponseHeaders(200, -1);
                return;
            }
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(body);
            }
        };
    }

    static void register(FakeJenkins j, String buildPath, FakeJenkins.Handler h) {
        j.on("GET", buildPath + "/logText/progressiveText", h);
        j.on("HEAD", buildPath + "/logText/progressiveText", h);
    }

    /**
     * A synthetic log of {@code lines} lines of exactly 100 raw bytes ({@code %09d} counter + filler + LF), with
     * {@code NEEDLE: middle of the big log} in the middle line and {@code BIG-LOG DONE} as the last line. Generated
     * on the fly and streamed chunked (no Content-Length), like Jenkins does for large logs.
     */
    static FakeJenkins.Handler synthetic(long lines) {
        long size = lines * 100;
        return ex -> {
            long start = start(ex);
            if (start > size) {
                start = 0;
            }
            ex.getResponseHeaders().set("Content-Type", "text/plain;charset=utf-8");
            ex.getResponseHeaders().set("X-Text-Size", Long.toString(size));
            if (ex.getRequestMethod().equals("HEAD")) {
                ex.sendResponseHeaders(200, -1);
                return;
            }
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = new BufferedOutputStream(ex.getResponseBody(), 1 << 16)) {
                long first = start / 100;
                int skip = (int) (start % 100);
                for (long l = first; l < lines; l++) {
                    byte[] line = line(l + 1, lines);
                    if (skip < 99) {
                        out.write(line, skip, 99 - skip);
                    }
                    out.write('\r');
                    out.write('\n');
                    skip = 0;
                }
            }
        };
    }

    /** Raw line {@code n} (1-based) without LF: 99 bytes. */
    static byte[] line(long n, long lines) {
        String text;
        if (n == lines) {
            text = String.format("%09d BIG-LOG DONE", n);
        } else if (n == lines / 2) {
            text = String.format("%09d NEEDLE: middle of the big log", n);
        } else {
            text = String.format("%09d filler", n);
        }
        StringBuilder sb = new StringBuilder(text);
        while (sb.length() < 99) {
            sb.append('.');
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }
}
