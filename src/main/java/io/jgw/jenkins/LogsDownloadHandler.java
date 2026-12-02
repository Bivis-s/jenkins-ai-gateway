package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.LogStream;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.TwoPassLog;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * {@code logs.download}: the complete console log of one build in one response, raw, as a file attachment (decision
 * D11). The log is read twice from {@code consoleText} with {@link TwoPassLog}, exactly as the batch archive reads it
 * (D9):
 *
 * <ol>
 *   <li>the job ({@code fullName} verified, B3) and the build are resolved to a number; the two reads use that
 *       number, so an alias cannot move to another build in between;</li>
 *   <li>Jenkins is asked whether it still writes the log ({@link Jobs#logStillWritten}, a {@code HEAD} without body);
 *       if so, the last {@link io.jgw.core.SecretLeakDetector#holdBackBytes()} bytes of the first read are scanned but
 *       not counted, so the file ends before a secret the build may be printing at that moment (decision D12). The
 *       question comes before the first read: a build that finishes in between is still held back, which is
 *       safe;</li>
 *   <li>first read, inside the handler: scan for gateway secrets and count the bytes, nothing is returned. A secret
 *       fails the call with {@link GatewayException#secretInResponse()} (the same answer as every withheld
 *       response, C16); a log larger than the artifact size limit fails with {@code LIMIT_EXCEEDED}. Both happen
 *       before the second read and before any byte of the response;</li>
 *   <li>second read, while the response is written: exactly the counted bytes ({@code Content-Length}), scanned
 *       again. A secret now (the log changed between the reads) or a log shorter than counted fails the transfer;
 *       once bytes have reached the client the web layer cuts the connection.</li>
 * </ol>
 * The bytes are passed on unchanged (no ANSI or control character removal, no line cutting). The response carries
 * no Jenkins header; its file name is built here from the validated job name and the build number only. The whole
 * call is bounded by the artifact download time and holds a download slot (both set by the web layer for a
 * {@code BINARY} operation); no redirect is followed for {@code consoleText}.
 */
@Component
public class LogsDownloadHandler extends JenkinsOperationHandler {

    /** Read buffer of both passes. */
    static final int BUFFER = 64 * 1024;
    /** Longest part of the file name taken from the job name. */
    static final int MAX_JOB_NAME_CHARS = 150;
    static final String FILE_SUFFIX = "_console.log";

    public LogsDownloadHandler(JenkinsClientFactory clients) {
        super("logs.download", clients);
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context, JenkinsSession s) {
        JobName job = request.job().orElseThrow();
        BuildRef ref = request.build().orElse(BuildRef.ofAlias(BuildRef.Alias.lastBuild));
        int number = Jobs.resolve(s, job, ref, null).number();
        long max = context.limits().artifactMaxBytes();
        byte[] buf = new byte[BUFFER];

        // asked before the first read (D12): a build that finishes in between is still held back
        int holdBack = Jobs.logStillWritten(s, job, number) ? s.holdBackBytes() : 0;
        TwoPassLog.Count count;
        UpstreamResponse first = Jobs.openConsoleText(s, job, number);
        try {
            count = TwoPassLog.count(first.body(), s.newScanner(), max, holdBack, buf);
        } catch (IOException e) {
            throw first.failure(e);
        } finally {
            first.close();
        }
        switch (count.outcome()) {
            case SECRET -> throw JenkinsSession.secretFound();
            case TOO_LARGE -> throw new GatewayException(ErrorCode.LIMIT_EXCEEDED,
                    "The build log is larger than the gateway's artifact size limit.", null,
                    "Use logs.get with grep or tailLines to read the part you need, or ask the administrator to raise "
                            + "the artifact size limit.");
            case COMPLETE -> {
                // passed on below
            }
        }
        long counted = count.bytes();
        return new OperationResult.StreamResult("application/octet-stream", Map.of(), fileName(job, number), counted,
                out -> copy(s, job, number, counted, buf, out));
    }

    /** Second read: exactly {@code counted} bytes, scanned again. */
    private static void copy(JenkinsSession s, JobName job, int number, long counted, byte[] buf, OutputStream out)
            throws IOException {
        if (counted == 0) {
            return; // nothing to send: the second request is not needed
        }
        UpstreamResponse second = Jobs.openConsoleText(s, job, number);
        try {
            long copied = TwoPassLog.copy(second.body(), counted, s.newScanner(), out, buf);
            if (copied != counted) {
                throw new IOException("The build log was shorter in the second read.");
            }
        } catch (LogStream.SecretFound e) {
            // the log changed between the two reads: withheld like every response with a secret
            throw JenkinsSession.secretFound();
        } finally {
            second.close();
        }
    }

    /**
     * {@code <job>_<number>_console.log}: the job's full name with {@code /} replaced by {@code __} and every character
     * other than {@code A-Z a-z 0-9 . _ + -} by {@code _}, at most {@value #MAX_JOB_NAME_CHARS} characters of it. Built
     * only from the validated job name and the build number, never from Jenkins response headers.
     */
    static String fileName(JobName job, int number) {
        String s = job.fullName().replace("/", "__");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < MAX_JOB_NAME_CHARS; ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            boolean keep = (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || (cp >= '0' && cp <= '9')
                    || cp == '.' || cp == '_' || cp == '+' || cp == '-';
            sb.append(keep ? (char) cp : '_');
        }
        while (!sb.isEmpty() && sb.charAt(0) == '.') {
            sb.setCharAt(0, '_');
        }
        return sb + "_" + number + FILE_SUFFIX;
    }
}
