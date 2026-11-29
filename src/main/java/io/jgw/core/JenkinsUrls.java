package io.jgw.core;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Pure parsing of Jenkins web URLs into a job and build ({@code jobs.resolve}) and of Jenkins
 * {@code task.url}/{@code url} fields ({@code queue.get}). Never performs network access.
 */
public final class JenkinsUrls {

    /** Result of {@link #resolve}. {@code build} is empty when the URL points at the job itself. */
    public record Resolved(JobName job, Optional<BuildRef> build) {
    }

    private JenkinsUrls() {
    }

    /**
     * Resolves a Jenkins URL against the configured endpoint.
     * <ol>
     *   <li>The URL must be absolute, without user-info, and {@link JenkinsEndpoint#isSameOrigin same origin}
     *       as the endpoint; its raw path must start with the endpoint base path.</li>
     *   <li>After the base path, one or more {@code job/<segment>} pairs are collected; any number of
     *       {@code view/<name>} pairs directly before a {@code job} pair (at the start or between job pairs, as in
     *       {@code /job/folder/view/All/job/x/}) are skipped. Each segment is percent-decoded exactly once (strict UTF-8;
     *       malformed escapes are rejected) and the result is validated by {@link JobName}.</li>
     *   <li>An optional next segment that is a build number or alias becomes the build; the rest of the path,
     *       the query and the fragment are ignored.</li>
     * </ol>
     *
     * @param field request field name for errors (e.g. {@code "url"})
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} for any URL that does not satisfy the rules
     */
    public static Resolved resolve(JenkinsEndpoint endpoint, String url, String field) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException | NullPointerException e) {
            throw GatewayException.invalidArgument(field, "Not a valid URL.");
        }
        if (!endpoint.isSameOrigin(uri)) {
            throw GatewayException.invalidArgument(field,
                    "The URL does not belong to the Jenkins configured in the gateway (scheme, host and port must match).");
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        String base = endpoint.basePath();
        if (!path.startsWith(base + "/")) {
            throw GatewayException.invalidArgument(field, "The URL is not under the configured Jenkins base path.");
        }
        return resolvePath(path.substring(base.length()), field);
    }

    /**
     * Resolves a raw (still percent-encoded) path relative to the Jenkins base, e.g.
     * {@code /job/a/job/b/42/console}. Same rules as {@link #resolve} steps 2-3.
     */
    public static Resolved resolvePath(String rawRelativePath, String field) {
        String[] parts = rawRelativePath.split("/", -1);
        List<String> segments = new ArrayList<>();
        int i = 1; // parts[0] is "" because the path starts with '/'
        if (parts.length == 0 || !parts[0].isEmpty()) {
            throw GatewayException.invalidArgument(field, "The URL does not point to a Jenkins job.");
        }
        while (true) {
            // view/<name> pairs may precede any job/<name> pair (a folder's views: /job/f/view/All/job/x/); they are
            // skipped only when a job pair follows, so a trailing /view/<name> stays a sub-page of the job.
            int j = i;
            while (j + 1 < parts.length && parts[j].equals("view") && !parts[j + 1].isEmpty()) {
                j += 2;
            }
            if (!(j + 1 < parts.length && parts[j].equals("job"))) {
                break;
            }
            String decoded = decodeOnce(parts[j + 1], field);
            if (decoded.isEmpty()) {
                throw GatewayException.invalidArgument(field, "The URL contains an empty job segment.");
            }
            segments.add(decoded);
            i = j + 2;
        }
        if (segments.isEmpty()) {
            throw GatewayException.invalidArgument(field, "The URL does not point to a Jenkins job.");
        }
        JobName job;
        try {
            job = JobName.of(segments);
        } catch (GatewayException e) {
            throw GatewayException.invalidArgument(field, "The URL contains an invalid job name: " + e.getMessage());
        }
        Optional<BuildRef> build = Optional.empty();
        if (i < parts.length && !parts[i].isEmpty()) {
            try {
                build = Optional.of(BuildRef.parse(parts[i], field));
            } catch (GatewayException ignored) {
                // a job sub-page such as /configure or /changes: no build
            }
        }
        return new Resolved(job, build);
    }

    /** Strict single percent-decoding of one path segment as UTF-8 ({@code +} stays {@code +}). */
    static String decodeOnce(String raw, String field) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '%') {
                if (i + 2 >= raw.length()) {
                    throw GatewayException.invalidArgument(field, "The URL contains a malformed percent-escape.");
                }
                int hi = Character.digit(raw.charAt(i + 1), 16);
                int lo = Character.digit(raw.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw GatewayException.invalidArgument(field, "The URL contains a malformed percent-escape.");
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] b = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
                if (Character.isHighSurrogate(c) && i + 1 < raw.length()) {
                    b = raw.substring(i, i + 2).getBytes(StandardCharsets.UTF_8);
                    i++;
                }
                out.writeBytes(b);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray())).toString();
        } catch (CharacterCodingException e) {
            throw GatewayException.invalidArgument(field, "The URL contains invalid UTF-8 escapes.");
        }
    }
}
