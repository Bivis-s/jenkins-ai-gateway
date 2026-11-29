package io.jgw.core;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A normalized Jenkins job full name ({@code fullName}), e.g. {@code platform/payments/main} (decision B2).
 *
 * <p>Rules, applied by {@link #parse(String)}:
 * <ul>
 *   <li>split by {@code /} into 1..{@value #MAX_SEGMENTS} segments, each 1..{@value #MAX_SEGMENT_LENGTH} chars;</li>
 *   <li>forbidden: empty segments (so no leading/trailing/double slash), {@code .} and {@code ..} segments,
 *       control characters (ISO controls, Unicode format characters such as bidi overrides, line/paragraph
 *       separators), unpaired surrogates, and the characters {@code \ ? # ;};</li>
 *   <li>NO percent-decoding: {@code feature%2Flogin} is a literal segment name, exactly as Jenkins names
 *       multibranch branches; {@code %2e%2e} is a literal (harmless) name, never {@code ..};</li>
 *   <li>case-sensitive: {@code App} and {@code app} are different jobs (Jenkins semantics).</li>
 * </ul>
 * There is no other normalization (no trimming, no Unicode normalization): the string must already be the
 * exact Jenkins full name.
 *
 * <p>{@link #toJenkinsPath()} builds the URL path, percent-encoding every segment separately, so the
 * resulting path can only ever address {@code /job/<seg>/job/<seg>...} on the configured Jenkins.
 */
public final class JobName implements Comparable<JobName> {

    public static final int MAX_SEGMENTS = 20;
    public static final int MAX_SEGMENT_LENGTH = 255;

    private final List<String> segments;
    private final String fullName;

    private JobName(List<String> segments) {
        this.segments = List.copyOf(segments);
        this.fullName = String.join("/", this.segments);
    }

    /**
     * Parses and validates a job full name.
     *
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} with field {@code "job"}
     */
    public static JobName parse(String raw) {
        return parse(raw, "job");
    }

    /**
     * Parses and validates a job full name, reporting errors against the given request field.
     *
     * @throws GatewayException {@link ErrorCode#INVALID_ARGUMENT} with the given field
     */
    public static JobName parse(String raw, String field) {
        if (raw == null || raw.isEmpty()) {
            throw GatewayException.invalidArgument(field, "Job name must not be empty.");
        }
        List<String> parts = new ArrayList<>();
        int start = 0;
        while (true) {
            int slash = raw.indexOf('/', start);
            String segment = slash < 0 ? raw.substring(start) : raw.substring(start, slash);
            parts.add(validateSegment(segment, field));
            if (parts.size() > MAX_SEGMENTS) {
                throw GatewayException.invalidArgument(field,
                        "Job name has more than " + MAX_SEGMENTS + " segments.");
            }
            if (slash < 0) {
                break;
            }
            start = slash + 1;
        }
        return new JobName(parts);
    }

    /** Builds a job name from already separated segments (each validated like in {@link #parse}). */
    public static JobName of(List<String> segments) {
        Objects.requireNonNull(segments, "segments");
        if (segments.isEmpty() || segments.size() > MAX_SEGMENTS) {
            throw GatewayException.invalidArgument("job",
                    "Job name must have 1.." + MAX_SEGMENTS + " segments.");
        }
        List<String> checked = new ArrayList<>(segments.size());
        for (String s : segments) {
            checked.add(validateSegment(s, "job"));
        }
        return new JobName(checked);
    }

    /** Returns {@code true} if {@code raw} would be accepted by {@link #parse(String)}. */
    public static boolean isValid(String raw) {
        try {
            parse(raw);
            return true;
        } catch (GatewayException e) {
            return false;
        }
    }

    private static String validateSegment(String segment, String field) {
        if (segment == null || segment.isEmpty()) {
            throw GatewayException.invalidArgument(field, "Job name contains an empty segment.");
        }
        if (segment.length() > MAX_SEGMENT_LENGTH) {
            throw GatewayException.invalidArgument(field,
                    "Job name segment is longer than " + MAX_SEGMENT_LENGTH + " characters.");
        }
        if (segment.equals(".") || segment.equals("..")) {
            throw GatewayException.invalidArgument(field, "Job name must not contain '.' or '..' segments.");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '/') {
                // only reachable through of(List)/child(): parse() splits on '/'
                throw GatewayException.invalidArgument(field, "Job name segment must not contain '/'.");
            }
            if (c == '\\' || c == '?' || c == '#' || c == ';') {
                throw GatewayException.invalidArgument(field,
                        "Job name must not contain the characters \\ ? # ;");
            }
            if (Character.isISOControl(c) || c == ' ' || c == ' '
                    || Character.getType(c) == Character.FORMAT) {
                throw GatewayException.invalidArgument(field, "Job name must not contain control characters.");
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= segment.length() || !Character.isLowSurrogate(segment.charAt(i + 1))) {
                    throw GatewayException.invalidArgument(field, "Job name is not valid Unicode text.");
                }
                int cp = segment.codePointAt(i);
                if (Character.getType(cp) == Character.FORMAT) {
                    throw GatewayException.invalidArgument(field, "Job name must not contain control characters.");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw GatewayException.invalidArgument(field, "Job name is not valid Unicode text.");
            }
        }
        return segment;
    }

    /** The full name, segments joined by {@code /}; exactly the Jenkins {@code fullName}. */
    public String fullName() {
        return fullName;
    }

    /** Immutable list of segments. */
    public List<String> segments() {
        return segments;
    }

    /** Number of segments (depth); a top-level job has depth 1. */
    public int depth() {
        return segments.size();
    }

    /** Last segment (the Jenkins {@code name}). */
    public String name() {
        return segments.getLast();
    }

    /** The enclosing folder, or empty for a top-level item. */
    public Optional<JobName> parent() {
        return segments.size() == 1 ? Optional.empty() : Optional.of(new JobName(segments.subList(0, segments.size() - 1)));
    }

    /** Returns the child {@code this/segment}; the segment is validated. */
    public JobName child(String segment) {
        if (segments.size() >= MAX_SEGMENTS) {
            throw GatewayException.invalidArgument("job", "Job name has more than " + MAX_SEGMENTS + " segments.");
        }
        List<String> list = new ArrayList<>(segments);
        list.add(validateSegment(segment, "job"));
        return new JobName(list);
    }

    /** Creates a top-level item name from a single (validated) segment. */
    public static JobName topLevel(String segment) {
        return new JobName(List.of(validateSegment(segment, "job")));
    }

    /** {@code true} if this name is a strict descendant of {@code ancestor} (segment-wise, case-sensitive). */
    public boolean isDescendantOf(JobName ancestor) {
        return segments.size() > ancestor.segments.size()
                && segments.subList(0, ancestor.segments.size()).equals(ancestor.segments);
    }

    /** {@code true} if this name is a strict ancestor of {@code descendant}. */
    public boolean isAncestorOf(JobName descendant) {
        return descendant.isDescendantOf(this);
    }

    /**
     * The Jenkins URL path for this job, relative to the Jenkins base URL, e.g.
     * {@code /job/platform/job/payments/job/feature%252Flogin}. Every segment is percent-encoded separately
     * (RFC 3986 unreserved characters are kept, everything else, including {@code %}, is UTF-8
     * percent-encoded). The result never contains {@code ..}, {@code ?} or {@code #}.
     */
    public String toJenkinsPath() {
        StringBuilder sb = new StringBuilder(fullName.length() + 8 * segments.size());
        for (String s : segments) {
            sb.append("/job/").append(encodePathSegment(s));
        }
        return sb.toString();
    }

    /**
     * Percent-encodes a single URL path segment: keeps {@code A-Z a-z 0-9 - . _ ~}, encodes every other
     * UTF-8 byte as {@code %XX} (upper-case hex). Usable for any gateway-built path segment.
     */
    public static String encodePathSegment(String segment) {
        byte[] bytes = segment.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (byte b : bytes) {
            int c = b & 0xFF;
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    @Override
    public int compareTo(JobName o) {
        return fullName.compareTo(o.fullName);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof JobName other && fullName.equals(other.fullName);
    }

    @Override
    public int hashCode() {
        return fullName.hashCode();
    }

    /** Returns {@link #fullName()}. */
    @Override
    public String toString() {
        return fullName;
    }
}
