package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.GatewayHeaders;
import io.jgw.core.JobName;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * {@code artifacts.download}. The requested {@code path} must be <b>exactly equal</b> ({@link String#equals}) to a
 * {@code relativePath} of the build's artifact list, which the gateway fetches itself; no decoding or
 * normalisation is applied to the agent's input. The URL is built from the Jenkins-provided relativePath by
 * percent-encoding each segment, and relativePaths with empty, {@code .} or {@code ..} segments, backslashes or
 * control characters are refused. At most three redirects are followed, only within the configured origin and only
 * below the same build's {@code /artifact/} path (redirects to other origins, e.g. external artifact storage, or to
 * other paths fail with {@code UPSTREAM_ERROR}; the Authorization header never goes there).
 *
 * <p>Size: if {@code Content-Length} exceeds the limit, {@code LIMIT_EXCEEDED} before streaming; otherwise the
 * stream fails (the web layer aborts the connection) as soon as the limit is exceeded, or when the download
 * deadline ({@code artifactDownloadTimeout}, the operation's deadline) is reached. Binary content is not scanned
 * for secrets (decision D4).
 */
@Component
public class ArtifactsDownloadHandler extends JenkinsOperationHandler {

    private static final String NOT_IN_LIST = "The path is not an artifact of this build.";

    public ArtifactsDownloadHandler(JenkinsClientFactory clients) {
        super("artifacts.download", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        String path = request.params().string("path").orElseThrow();
        Jobs.ResolvedBuild rb = Jobs.resolve(s, job, ref, "artifacts[relativePath,fileName]");
        List<ArtifactsListHandler.Artifact> artifacts = ArtifactsListHandler.artifacts(rb.build());
        ArtifactsListHandler.Artifact match = null;
        for (ArtifactsListHandler.Artifact a : artifacts) {
            if (a.relativePath().equals(path)) {
                match = a;
                break;
            }
        }
        if (match == null) {
            throw new GatewayException(ErrorCode.NOT_FOUND, NOT_IN_LIST, "path",
                    "Use a relativePath exactly as returned by artifacts.list for the same build number.");
        }
        long max = context.limits().artifactMaxBytes();
        UpstreamResponse r = open(s, job, rb.number(), match.relativePath());
        long length = r.contentLength();
        if (length > max) {
            r.close();
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, "The artifact is larger than the gateway's artifact size limit.",
                    "path", "Ask the administrator to raise the artifact size limit, or fetch a smaller artifact.");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        if (length >= 0) {
            headers.put(GatewayHeaders.ARTIFACT_SIZE, Long.toString(length));
        }
        String fileName = match.fileName();
        return new OperationResult.StreamResult("application/octet-stream", headers, fileName, length,
                out -> copy(r, out, max, length));
    }

    private static void copy(UpstreamResponse r, java.io.OutputStream out, long max, long announced) throws IOException {
        try (r) {
            InputStream in = r.body();
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (total + n > max) {
                    out.write(buf, 0, (int) (max - total));
                    throw new IOException("artifact size limit reached");
                }
                out.write(buf, 0, n);
                total += n;
            }
            if (announced >= 0 && total != announced) {
                throw new IOException("artifact transfer incomplete");
            }
        }
    }

    /**
     * Opens one artifact of a build: {@code relativePath} must come from Jenkins' own artifact list of that build (the
     * caller checks); the URL is built from it segment by segment, and redirects are followed only within the
     * configured origin and below the build's {@code /artifact/} path. 404 is {@code NOT_FOUND}. The caller closes the
     * response.
     */
    static UpstreamResponse open(JenkinsSession s, JobName job, int number, String relativePath) {
        String artifactRoot = Jobs.buildPath(job, number) + "/artifact/";
        String urlPath = Jobs.buildPath(job, number) + "/artifact" + encodeRelativePath(relativePath);
        return s.openOkWithin(urlPath, "application/octet-stream", NOT_IN_LIST, artifactRoot);
    }

    /** {@code /seg1/seg2/...} with every segment percent-encoded; refuses dangerous relativePaths. */
    static String encodeRelativePath(String relativePath) {
        StringBuilder sb = new StringBuilder();
        for (String seg : relativePath.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..") || seg.indexOf('\\') >= 0
                    || seg.chars().anyMatch(c -> c < 0x20 || c == 0x7F)) {
                throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, "The artifact path reported by Jenkins is not supported.",
                        "path", null);
            }
            sb.append('/').append(JobName.encodePathSegment(seg));
        }
        return sb.toString();
    }
}
