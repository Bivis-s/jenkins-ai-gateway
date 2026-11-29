package io.jgw.web.api;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Minimal HTTP/1.1 client over raw sockets: sends the request line, headers and body exactly as given (no
 * normalization of the path, any Host header), reads until the server closes the connection, and reports
 * whether the body was complete (a cut chunked body or a short Content-Length means the server aborted).
 */
public final class RawHttp {

    public static final String HOST = "Host: 127.0.0.1:8090";

    private final int port;

    public RawHttp(int port) {
        this.port = port;
    }

    public record Response(int status, Map<String, List<String>> headers, byte[] bodyBytes, boolean complete) {
        public String header(String name) {
            List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
            return v == null ? null : String.join(", ", v);
        }

        public String body() {
            return new String(bodyBytes, StandardCharsets.UTF_8);
        }

        public String raw() {
            return status + " " + headers + "\n" + body();
        }
    }

    public Response get(String target, String... headers) {
        return send("GET", target, null, headers);
    }

    public Response send(String method, String target, byte[] body, String... headers) {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(30_000);
            StringBuilder req = new StringBuilder(method).append(' ').append(target).append(" HTTP/1.1\r\n");
            boolean hasHost = false;
            for (String h : headers) {
                hasHost |= h.regionMatches(true, 0, "Host:", 0, 5);
                req.append(h).append("\r\n");
            }
            if (!hasHost) {
                req.append(HOST).append("\r\n");
            }
            if (body != null) {
                req.append("Content-Length: ").append(body.length).append("\r\n");
            }
            req.append("Connection: close\r\n\r\n");
            OutputStream out = socket.getOutputStream();
            out.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            if (body != null) {
                try {
                    out.write(body);
                } catch (SocketException ignored) {
                    // the server may answer before reading a large body
                }
            }
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            try {
                in.transferTo(buf);
            } catch (SocketException ignored) {
                // connection reset: the server aborted; parse what arrived
            }
            return parse(buf.toByteArray());
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public String auth(String token) {
        return "Authorization: Bearer " + token;
    }

    static Response parse(byte[] raw) {
        int split = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1), 0);
        if (split < 0) {
            throw new IllegalStateException("No HTTP response head: " + new String(raw, StandardCharsets.ISO_8859_1));
        }
        String head = new String(raw, 0, split, StandardCharsets.ISO_8859_1);
        byte[] rest = java.util.Arrays.copyOfRange(raw, split + 4, raw.length);
        String[] lines = head.split("\r\n");
        int status = Integer.parseInt(lines[0].split(" ")[1]);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            headers.computeIfAbsent(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                    .add(lines[i].substring(c + 1).trim());
        }
        List<String> te = headers.getOrDefault("transfer-encoding", List.of());
        if (te.stream().anyMatch(v -> v.equalsIgnoreCase("chunked"))) {
            return dechunk(status, headers, rest);
        }
        List<String> cl = headers.get("content-length");
        boolean complete = cl == null || Long.parseLong(cl.getFirst()) == rest.length;
        return new Response(status, headers, rest, complete);
    }

    private static Response dechunk(int status, Map<String, List<String>> headers, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int pos = 0;
        while (true) {
            int eol = indexOf(body, "\r\n".getBytes(StandardCharsets.ISO_8859_1), pos);
            if (eol < 0) {
                return new Response(status, headers, out.toByteArray(), false);
            }
            int size = Integer.parseInt(new String(body, pos, eol - pos, StandardCharsets.ISO_8859_1).trim(), 16);
            if (size == 0) {
                return new Response(status, headers, out.toByteArray(), true);
            }
            if (eol + 2 + size > body.length) {
                out.write(body, eol + 2, body.length - eol - 2);
                return new Response(status, headers, out.toByteArray(), false);
            }
            out.write(body, eol + 2, size);
            pos = eol + 2 + size + 2;
        }
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = from; i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
