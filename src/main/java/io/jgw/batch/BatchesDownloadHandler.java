package io.jgw.batch;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JournalEntry;
import io.jgw.core.JournalNotes;
import io.jgw.core.OperationContext;
import io.jgw.core.OperationRequest;
import io.jgw.core.OperationResult;
import io.jgw.core.ValidatedParams;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * {@code batches.download}: the archive of the admin UI ({@link ArchiveService}) for a batch the agent may see. The
 * API pipeline already holds the download slot of this call. Everything that can be refused is checked before the
 * first byte; the journal record of the call gets the file count, bytes, skipped files and whether it was aborted.
 * The archive never holds more than the agent's per-build operations would give it: logs only while {@code logs.get}
 * is enabled, artifacts only while {@code artifacts.download} is (otherwise they are listed in the manifest as
 * skipped; when nothing selected remains, the call fails with {@code INVALID_ARGUMENT}). A batch name that contains
 * a secret is left out of the file and folder names.
 */
@Component
public class BatchesDownloadHandler extends BatchOperationHandler {

    static final String ID = "batches.download";
    /** The per-build operation whose switch also decides whether the archive may contain logs. */
    static final String LOGS_OPERATION = "logs.get";
    /** The per-build operation whose switch also decides whether the archive may contain artifacts. */
    static final String ARTIFACTS_OPERATION = "artifacts.download";

    private final ArchiveService archives;
    private final BatchJournal journal;

    public BatchesDownloadHandler(BatchStore store, ArchiveService archives, BatchJournal journal) {
        super(ID, store);
        this.archives = archives;
        this.journal = journal;
    }

    @Override
    OperationResult run(OperationRequest request, OperationContext context) {
        ValidatedParams p = request.params();
        long number = p.integer("batch").orElseThrow();
        // one read: the runs checked here are the runs whose builds the archive reads, whatever is stored meanwhile
        BatchStore.AuthenticatedBatch source = requireVisible(number, context.allowlist());
        BatchRecord b = source.batch();
        if (b.isDraft()) {
            throw GatewayException.invalidArgument("batch", "Batch #" + number + " is a draft and has no builds.");
        }
        Set<Integer> existing = source.runs().stream().map(RunRecord::position).collect(Collectors.toSet());
        List<Integer> positions = new ArrayList<>();
        for (Long run : p.<Long>list("run")) {
            if (!existing.contains(run.intValue())) {
                throw GatewayException.invalidArgument("run", "The batch has no run " + run + ".");
            }
            positions.add(run.intValue());
        }
        if (positions.isEmpty()) {
            positions.addAll(existing.stream().sorted().toList());
        }
        boolean logsAllowed = context.operationEnabled(LOGS_OPERATION);
        boolean artifactsAllowed = context.operationEnabled(ARTIFACTS_OPERATION);
        boolean logs = p.bool("logs");
        List<String> artifacts = p.<String>list("artifact");
        if ((!logs || !logsAllowed) && (artifacts.isEmpty() || !artifactsAllowed)) {
            throw GatewayException.invalidArgument(logs ? "logs" : "artifact", "Nothing to download: "
                    + (logs ? "logs need " + LOGS_OPERATION + (artifacts.isEmpty() ? "" : " and artifacts need "
                    + ARTIFACTS_OPERATION) : "artifacts need " + ARTIFACTS_OPERATION)
                    + ", which the administrator has not enabled.");
        }
        Selection selection = Selection.uniform(logs, artifacts, positions);
        JournalNotes notes = context.notes();
        notes.batch(number);
        return new OperationResult.StreamResult("application/zip", Map.of(),
                ArchiveService.fileName(b, context.leakDetector()), -1, out -> {
            try {
                ArchiveResult r = archives.write(source, selection, out, ArchiveService.DownloadSlot.HELD_BY_CALLER,
                        logsAllowed, artifactsAllowed);
                record(notes, b, r);
            } catch (ArchiveService.Aborted a) {
                record(notes, b, a.result());
                ErrorCode code = a.result().abortCode() == null ? ErrorCode.UPSTREAM_ERROR : a.result().abortCode();
                // the connection is cut; the code is what the journal records
                throw new GatewayException(code, "The archive download was aborted.", null, null, a);
            }
        });
    }

    private void record(JournalNotes notes, BatchRecord b, ArchiveResult r) {
        notes.secretHits(r.secretHits());
        try {
            notes.details(new JournalEntry.Sensitive(Map.of(), null, journal.downloadDocument(b, r)));
        } catch (RuntimeException e) {
            // the record of the call is written without details
        }
    }
}
