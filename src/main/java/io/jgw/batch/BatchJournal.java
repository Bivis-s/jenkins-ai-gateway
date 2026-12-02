package io.jgw.batch;

import io.jgw.core.JournalEntry;
import io.jgw.core.Limits;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Journal records of batch events. The record of a launch ({@value #LAUNCH}) carries the batch number in
 * its own column and, only encrypted, a JSON document built from explicit fields: number, name, source, template,
 * how the launch was confirmed, and per run the job, the values sent and the outcome of the trigger request. It is
 * written when every run was handled, so it holds the outcomes; for a batch with a delay between its runs it is written
 * as soon as the first run was handled, with the delay and the other runs marked as waiting (decision H22). Every later
 * send of such a batch is one {@value #RUN_SEND} record (runs ended together for one reason, such as overdue runs or a
 * changed Jenkins connection, share one), and every continuation after an unlock or restart is one {@value #RESUME}
 * record. A stop ({@value #STOP}) and the end of a batch
 * ({@value #FINISHED}, source {@code gateway}, decision H8) are one record each; tracking itself is never journaled.
 * Saving and deleting a template ({@value #TEMPLATE_CREATE}, {@value #TEMPLATE_DELETE}, decision H12) are one record
 * each, with the template name in the job column and its jobs in the encrypted document. An archive download
 * ({@value #DOWNLOAD}) is one record with counts only. A save of the job display settings ({@value #SETTINGS_DISPLAY})
 * is one record with what it hid, showed again and the home folder. Batch work of an agent is journaled once, as the record of its
 * API call: the handler puts the same documents ({@link #launchDocument}, {@link #draftDocument}, {@link #stopDocument},
 * {@link #downloadDocument}) into that record. The {@code batch} package
 * does not depend on the journal: records go to a {@link Sink} (the admin UI's journal writer). Never throws.
 */
@Component
public class BatchJournal {

    /** Operation name of a launch from the admin UI. */
    public static final String LAUNCH = "batch.launch";
    /** Operation name of a stop from the admin UI. */
    public static final String STOP = "batch.stop";
    /** Operation name of a rerun from the admin UI. */
    public static final String RERUN = "batch.rerun";
    /** Operation name of deleting a batch from the history in the admin UI. */
    public static final String DELETE = "batch.delete";
    /** Operation name of an archive download from the admin UI. */
    public static final String DOWNLOAD = "batch.download";
    /**
     * Event name of a draft saved for an agent (in the document of the agent's {@code batches.create},
     * {@code batches.rerun} or {@code batches.draft} record).
     */
    public static final String DRAFT = "batch.draft";
    /**
     * Operation name of a later send of a batch with a delay between its runs: one run sent (or not sent, with the
     * reason) by the chain after the batch's launch record, or several waiting runs ended together for one reason.
     */
    public static final String RUN_SEND = "batch.run.send";
    /** Operation name of the continuation of a batch with a delay after an unlock or a restart. */
    public static final String RESUME = "batch.resume";
    /** Operation name of the end of a batch (written by the gateway itself, source {@code gateway}). */
    public static final String FINISHED = "batch.finished";
    /** Operation name of saving a template in the admin UI. */
    public static final String TEMPLATE_CREATE = "template.create";
    /** Operation name of deleting a template in the admin UI. */
    public static final String TEMPLATE_DELETE = "template.delete";
    /** Operation name of saving the job display settings in the admin UI (one record per save). */
    public static final String SETTINGS_DISPLAY = "settings.display";

    /** Where records go; implemented outside the {@code batch} package. Implementations never throw. */
    public interface Sink {
        void record(JournalEntry entry);
    }

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Logger log = LoggerFactory.getLogger(BatchJournal.class);

    private final BatchStore store;
    private final ObjectProvider<Sink> sinks;

    public BatchJournal(BatchStore store, ObjectProvider<Sink> sinks) {
        this.store = store;
        this.sinks = sinks;
    }

    /**
     * Writes the {@value #LAUNCH} record of a batch whose runs were all handled, or, with a delay between runs, whose
     * first run was handled (the waiting runs are marked).
     */
    public void launched(long batch, Actor actor, long startNanos) {
        launched(batch, actor, startNanos, LaunchNote.NONE);
    }

    /**
     * Writes the record of a batch whose runs were all handled (with a delay between runs: whose first run was
     * handled): {@value #RERUN} for a rerun (with the source batch, the
     * kind and the changes found in Jenkins with what was done about each), else {@value #LAUNCH} (for a launched
     * draft with {@code draft: true} and the draft's original source).
     */
    public void launched(long batch, Actor actor, long startNanos, LaunchNote note) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            BatchRecord b;
            try {
                b = store.batch(batch).orElse(null);
            } catch (io.jgw.core.GatewayException e) {
                // vault locked: the record is written from the row as stored, its runs marked as not checked
                b = store.unverifiedBatch(batch).orElse(null);
            }
            if (b == null) {
                return;
            }
            LaunchNote n = note == null ? LaunchNote.NONE : note;
            String document = launchDocument(b, actor, n);
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, actor.source(), n.rerun() != null ? RERUN : LAUNCH, b.name(),
                    null, null, ms, null, new JournalEntry.Sensitive(Map.of(), null, document), batch));
        } catch (RuntimeException e) {
            log.warn("The journal record of batch #{} could not be written ({}).", batch, e.getClass().getSimpleName());
        }
    }

    /**
     * Writes one {@value #RUN_SEND} record: runs of a batch with a delay that the chain handled after the batch's launch
     * record (decision H22). The record is written after the outcome was stored, never before a POST, and it never
     * changes what is sent. Plain columns: {@code source} (who created the batch, see the caller), the job of a single
     * run (its authenticated name; for several runs the number of runs), {@code status} and {@code error} as given;
     * no request id, because no request is being answered. Encrypted document: number, name, the batch's source and
     * confirmation, the delay, {@code continued: true}, {@code resumed} for a chain continued after an unlock or a
     * restart, and per run the position, the authenticated job (or {@code damaged} / {@code integrityUnchecked}), the
     * outcome as stored, the send time, the queue id and the reason. Parameter values are not repeated: they are in the
     * launch record and never change after the launch.
     *
     * @param positions the runs this record covers, in order (one for a send, several for runs ended together)
     * @param source    the journal source: the batch's own source, or {@code gateway} (see {@code BatchLauncher})
     * @param status    {@code null} when the run was sent and Jenkins queued it, otherwise the error code
     * @param error     the reason of a run not sent or not confirmed (safe text, as stored with the run), or {@code null}
     */
    public void runsSent(long batch, List<Integer> positions, String source, io.jgw.core.ErrorCode status,
                         String error, boolean resumed, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null || positions.isEmpty()) {
                return;
            }
            BatchRecord b = batchForRecord(batch);
            if (b == null) {
                return;
            }
            Runs runs = runs(batch);
            java.util.Set<Integer> wanted = new java.util.TreeSet<>(positions);
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", RUN_SEND);
            putContinuation(d, b, resumed);
            ArrayNode list = d.putArray("runs");
            String job = null;
            for (int p : wanted) {
                RunRecord r = runs.rows().stream().filter(x -> x.position() == p).findFirst().orElse(null);
                ObjectNode n = list.addObject();
                n.put("position", p);
                if (r == null) {
                    n.put("missing", true);
                    continue;
                }
                putRun(n, runs, r, false);
                if (wanted.size() == 1 && runs.genuine().containsKey(p)) {
                    job = r.job().fullName();
                }
                n.put("outcome", r.status().name());
                if (r.sentAt() != null) {
                    n.put("sentAt", r.sentAt().toString());
                }
                if (r.queueId() != null) {
                    n.put("queueId", r.queueId());
                }
                if (r.reason() != null) {
                    n.put("reason", r.reason());
                }
            }
            String document = MAPPER.writeValueAsString(d);
            if (tooLarge(document)) {
                d.remove("runs");
                d.put("runsOmitted", true);
                ArrayNode only = d.putArray("positions");
                wanted.forEach(only::add);
                document = MAPPER.writeValueAsString(d);
            }
            String subject = wanted.size() == 1 ? job : wanted.size() + " runs";
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, source, RUN_SEND, subject, null, status, ms, error,
                    new JournalEntry.Sensitive(Map.of(), null, document), batch));
        } catch (RuntimeException e) {
            log.warn("A send record of batch #{} could not be written ({}).", batch, e.getClass().getSimpleName());
        }
    }

    /**
     * Writes the {@value #RESUME} record of a batch with a delay whose waiting runs are continued after an unlock or a
     * restart (decision H22): the waiting runs by position and job, and the runs that this recovery ended because the
     * gateway stopped while they were being sent (never sent again). Written before the continued chain sends anything.
     */
    public void resumed(long batch, List<Integer> waiting, List<Integer> endedByRecovery, String source) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            BatchRecord b = batchForRecord(batch);
            if (b == null) {
                return;
            }
            Runs runs = runs(batch);
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", RESUME);
            putContinuation(d, b, true);
            d.put("waitingRuns", waiting.size());
            ArrayNode w = d.putArray("waiting");
            ArrayNode ended = d.putArray("endedByRecovery");
            for (RunRecord r : runs.rows()) {
                if (waiting.contains(r.position())) {
                    ObjectNode n = w.addObject();
                    n.put("position", r.position());
                    putRun(n, runs, r, false);
                } else if (endedByRecovery.contains(r.position())) {
                    ObjectNode n = ended.addObject();
                    n.put("position", r.position());
                    putRun(n, runs, r, false);
                    n.put("outcome", r.status().name());
                    if (r.reason() != null) {
                        n.put("reason", r.reason());
                    }
                }
            }
            String document = MAPPER.writeValueAsString(d);
            if (tooLarge(document)) {
                d.remove("waiting");
                d.remove("endedByRecovery");
                d.put("runsOmitted", true);
                document = MAPPER.writeValueAsString(d);
            }
            String subject = waiting.size() == 1 ? "1 run waiting" : waiting.size() + " runs waiting";
            sink.record(new JournalEntry(Instant.now(), null, source, RESUME, subject, null, null, 0, null,
                    new JournalEntry.Sensitive(Map.of(), null, document), batch));
        } catch (RuntimeException e) {
            log.warn("The resume record of batch #{} could not be written ({}).", batch, e.getClass().getSimpleName());
        }
    }

    /** The batch row for a record: verified, or as stored while the vault is locked; {@code null} if there is none. */
    private BatchRecord batchForRecord(long batch) {
        try {
            return store.batch(batch).orElse(null);
        } catch (io.jgw.core.GatewayException e) {
            return store.unverifiedBatch(batch).orElse(null);
        }
    }

    /** The fields every record of a continued batch with a delay starts with. */
    private static void putContinuation(ObjectNode d, BatchRecord b, boolean resumed) {
        d.put("batch", b.number());
        d.put("name", b.name());
        d.put("source", b.source());
        d.put("confirmedBy", b.launchConfirmation());
        if (b.delaySeconds() != null) {
            d.put("delaySeconds", b.delaySeconds());
        }
        d.put("continued", true);
        d.put("resumed", resumed);
    }

    /**
     * Writes the {@value #STOP} record: which runs were removed from the queue, which builds were asked to stop,
     * which had already finished, which are left to tracking and which were skipped as damaged.
     */
    public void stopped(BatchRecord b, StopReport report, Actor actor, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            String document = stopDocument(b, report, actor);
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, actor.source(), STOP, b.name(), null, null, ms, null,
                    new JournalEntry.Sensitive(Map.of(), null, document), b.number()));
        } catch (RuntimeException e) {
            log.warn("The stop record of batch #{} could not be written ({}).", b.number(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * The encrypted document of a stop: for the admin UI's {@value #STOP} record, and for the one journal record of an
     * agent's {@code batches.stop} call.
     */
    public String stopDocument(BatchRecord b, StopReport report, Actor actor) {
        // names only from the stop's own authenticated reads (StopReport#jobs), never from the stored column
        Map<Integer, String> jobs = new java.util.HashMap<>();
        report.jobs().forEach((p, j) -> jobs.put(p, j.fullName()));
        ObjectNode d = MAPPER.createObjectNode();
        d.put("event", STOP);
        d.put("batch", b.number());
        d.put("name", b.name());
        if (actor instanceof Actor.Ui ui) {
            d.put("confirmedBy", ui.confirmedBy().label());
        }
        d.put("firstRequest", report.firstRequest());
        d.put("finishedBefore", report.finishedBefore());
        positions(d.putArray("cancelled"), report.cancelled(), jobs);
        positions(d.putArray("stopRequested"), report.stopRequested(), jobs);
        positions(d.putArray("alreadyFinished"), report.alreadyFinished(), jobs);
        positions(d.putArray("stillTracked"), report.stillTracked(), jobs);
        // damaged runs: positions only, their stored job names may be forged (decision H10)
        positions(d.putArray("damaged"), report.damaged(), Map.of());
        return MAPPER.writeValueAsString(d);
    }

    /**
     * The encrypted document of a launch or rerun, with the values sent and the run outcomes known now; smaller forms
     * (without values, then without the drift list) when it would exceed the journal's document limit.
     */
    public String launchDocument(BatchRecord b, Actor actor, LaunchNote note) {
        LaunchNote n = note == null ? LaunchNote.NONE : note;
        Runs runs = runs(b.number());
        String document = document(b, runs, actor, n, true, true);
        if (tooLarge(document)) {
            document = document(b, runs, actor, n, false, true);
        }
        if (tooLarge(document)) {
            document = document(b, runs, actor, n, false, false);
        }
        return document;
    }

    /**
     * The runs of a batch for a journal document, from one {@link BatchStore#authenticatedBatch} read: job names and
     * values only of runs that authenticate in it; the other rows by position only, marked {@code damaged}.
     * {@code checked} is {@code false} when the vault is locked (no name is written then).
     */
    private record Runs(boolean checked, List<RunRecord> rows, Map<Integer, RunValues> genuine) {
    }

    private Runs runs(long batch) {
        try {
            BatchStore.AuthenticatedBatch a = store.authenticatedBatch(batch).orElse(null);
            if (a == null) {
                return new Runs(true, List.of(), Map.of());
            }
            return new Runs(true, a.displayRows(), a.values());
        } catch (io.jgw.core.GatewayException e) {
            // vault locked: states only, no names
            return new Runs(false, store.unverifiedRuns(batch), Map.of());
        }
    }

    /** Job (and, with {@code withValues}, values) of one run, or the damaged mark; nothing when unchecked. */
    private static void putRun(ObjectNode n, Runs runs, RunRecord r, boolean withValues) {
        RunValues v = runs.genuine().get(r.position());
        if (v != null) {
            n.put("job", r.job().fullName());
            if (withValues) {
                putValues(n, v);
            }
        } else if (runs.checked()) {
            n.put("damaged", true);
        } else {
            n.put("integrityUnchecked", true);
        }
    }

    /**
     * The encrypted document of a draft saved for an agent ({@value #DRAFT}): number, name, rerun link, and per run
     * the job and the values exactly as passed.
     */
    public String draftDocument(BatchRecord b) {
        String document = draft(b, true);
        return tooLarge(document) ? draft(b, false) : document;
    }

    private String draft(BatchRecord b, boolean withValues) {
        ObjectNode d = MAPPER.createObjectNode();
        d.put("event", DRAFT);
        d.put("batch", b.number());
        d.put("name", b.name());
        d.put("source", b.source());
        if (b.isForReview()) {
            d.put("forReview", true); // sent for review with batches.draft (decision C26), not refused (C23)
        }
        if (b.rerunOf() != null) {
            d.put("rerunOf", b.rerunOf());
            d.put("rerunKind", b.rerunKind() == null ? null : b.rerunKind().label());
        }
        if (b.templateId() != null) {
            d.put("templateId", b.templateId());
            d.put("template", b.templateName());
        }
        if (!withValues) {
            d.put("valuesOmitted", true);
        }
        ArrayNode list = d.putArray("runs");
        Runs runs = runs(b.number());
        for (RunRecord r : runs.rows()) {
            ObjectNode n = list.addObject();
            n.put("position", r.position());
            putRun(n, runs, r, withValues);
        }
        return MAPPER.writeValueAsString(d);
    }

    /** The encrypted document of an archive download: counts only, no file names. */
    public String downloadDocument(BatchRecord b, ArchiveResult r) {
        ObjectNode d = MAPPER.createObjectNode();
        d.put("event", DOWNLOAD);
        d.put("batch", b.number());
        d.put("name", b.name());
        d.put("files", r.files());
        d.put("bytes", r.bytes());
        ObjectNode skipped = d.putObject("skipped");
        r.skipped().forEach((reason, count) -> skipped.put(reason.label(), count));
        d.put("aborted", r.aborted());
        if (r.aborted()) {
            d.put("abortReason", r.abortReason());
        }
        return MAPPER.writeValueAsString(d);
    }

    private static void putValues(ObjectNode n, RunValues stored) {
        ObjectNode values = n.putObject("values");
        try {
            for (Map.Entry<String, String> v : new java.util.TreeMap<>(stored.values()).entrySet()) {
                String value = v.getValue();
                values.put(v.getKey(), value.length() > Limits.TRIGGER_PARAMETER_MAX_LENGTH
                        ? value.substring(0, Limits.TRIGGER_PARAMETER_MAX_LENGTH) : value);
            }
        } catch (RuntimeException e) {
            n.remove("values");
            n.put("valuesUnavailable", true);
        }
    }

    private static void positions(ArrayNode list, List<Integer> positions, Map<Integer, String> jobs) {
        for (int p : positions) {
            ObjectNode n = list.addObject();
            n.put("position", p);
            if (jobs.containsKey(p)) {
                n.put("job", jobs.get(p));
            }
        }
    }

    /**
     * The result of the integrity check of a finished batch for its {@value #FINISHED} record, from one
     * {@link BatchStore#authenticatedBatch} read.
     *
     * @param checked      {@code false} if it could not be checked (vault locked): no job name is written then
     * @param batchDamaged the batch failed the check
     * @param damagedRuns  positions of the runs whose stored job does not authenticate
     * @param jobs         the authenticated job of every other run, by position
     */
    public record Integrity(boolean checked, boolean batchDamaged, java.util.Set<Integer> damagedRuns,
                            Map<Integer, io.jgw.core.JobName> jobs) {
        public static final Integrity UNCHECKED = new Integrity(false, false, java.util.Set.of(), Map.of());

        public Integrity {
            damagedRuns = java.util.Set.copyOf(damagedRuns);
            jobs = Map.copyOf(jobs);
        }
    }

    /**
     * Writes the {@value #FINISHED} record of a batch whose runs are all final (source {@code gateway}; one per batch,
     * written by whoever finished it): status, duration, and the status and build of every run. No parameter values.
     * Damaged data is never presented as genuine (decision H10): a batch that fails the integrity check gets
     * {@code damaged: true}; a run whose stored job does not authenticate gets {@code damaged: true} and neither a job
     * name nor a build number (both come from the edited row); when the check could not be made, the record says
     * {@code integrityUnchecked: true} and names no job. Job names come only from {@link Integrity#jobs()}.
     */
    public void finished(BatchRecord b, List<RunRecord> runs, Integrity integrity) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", FINISHED);
            d.put("batch", b.number());
            d.put("name", b.name());
            d.put("status", b.status().name());
            d.put("source", b.source());
            long ms = b.started() == null || b.finished() == null ? 0
                    : Math.max(0, b.finished().toEpochMilli() - b.started().toEpochMilli());
            d.put("durationMs", ms);
            if (!integrity.checked()) {
                d.put("integrityUnchecked", true);
            } else if (integrity.batchDamaged() || !integrity.damagedRuns().isEmpty()) {
                d.put("damaged", true);
            }
            ArrayNode list = d.putArray("runs");
            for (RunRecord r : runs) {
                ObjectNode n = list.addObject();
                n.put("position", r.position());
                io.jgw.core.JobName job = integrity.jobs().get(r.position());
                boolean damaged = integrity.checked()
                        && (integrity.damagedRuns().contains(r.position()) || job == null);
                if (damaged) {
                    n.put("damaged", true);
                } else if (integrity.checked()) {
                    n.put("job", job.fullName());
                }
                n.put("status", r.status().name());
                if (r.build() != null && !damaged) {
                    n.put("build", r.build());
                }
                if (r.mergedWith() != null) {
                    n.put("mergedWith", r.mergedWith());
                }
            }
            String document = MAPPER.writeValueAsString(d);
            if (document.getBytes(StandardCharsets.UTF_8).length > JournalEntry.Sensitive.MAX_DOCUMENT_BYTES) {
                d.remove("runs");
                d.put("runsOmitted", true);
                document = MAPPER.writeValueAsString(d);
            }
            sink.record(new JournalEntry(Instant.now(), null, JournalEntry.SOURCE_GATEWAY, FINISHED, b.name(), null,
                    null, ms, null, new JournalEntry.Sensitive(Map.of(), null, document), b.number()));
        } catch (RuntimeException e) {
            log.warn("The finish record of batch #{} could not be written ({}).", b.number(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Writes the {@value #DOWNLOAD} record of one archive download from the admin UI (an agent download is the record
     * of its API call): files written, their bytes, skipped files by
     * reason, and whether (and why) it was aborted. No file names.
     */
    public void downloaded(BatchRecord b, ArchiveResult r, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, BatchStore.UI_SOURCE, DOWNLOAD, b.name(), null,
                    r.aborted() ? r.abortCode() : null, ms, r.aborted() ? "The archive download was aborted: "
                    + r.abortReason() : null, new JournalEntry.Sensitive(Map.of(), null, downloadDocument(b, r)),
                    b.number()));
        } catch (RuntimeException e) {
            log.warn("The download record of batch #{} could not be written ({}).", b.number(),
                    e.getClass().getSimpleName());
        }
    }

    private static boolean tooLarge(String document) {
        return document.getBytes(StandardCharsets.UTF_8).length > JournalEntry.Sensitive.MAX_DOCUMENT_BYTES;
    }

    /**
     * Writes the {@value #DELETE} record of a batch deleted from the history: its number and name (the builds in
     * Jenkins are not touched).
     */
    public void deleted(BatchRecord b, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", DELETE);
            d.put("batch", b.number());
            d.put("name", b.name());
            d.put("status", b.status().name());
            d.put("source", b.source());
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, BatchStore.UI_SOURCE, DELETE, b.name(), null, null, ms,
                    null, new JournalEntry.Sensitive(Map.of(), null, MAPPER.writeValueAsString(d)), b.number()));
        } catch (RuntimeException e) {
            log.warn("The delete record of batch #{} could not be written ({}).", b.number(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Writes the {@value #TEMPLATE_CREATE} record of a saved template: id, name, jobs and the template it was cloned
     * from. Templates hold no parameter values.
     */
    public void templateCreated(TemplateRecord t, long startNanos) {
        template(TEMPLATE_CREATE, t, startNanos);
    }

    /** Writes the {@value #TEMPLATE_DELETE} record of a deleted template (the same fields as when it was saved). */
    public void templateDeleted(TemplateRecord t, long startNanos) {
        template(TEMPLATE_DELETE, t, startNanos);
    }

    /**
     * Writes the {@value #TEMPLATE_DELETE} record of a deleted template that had failed the integrity check: its id,
     * its stored (untrusted) name and {@code damaged: true}, no job names.
     */
    public void damagedTemplateDeleted(BatchStore.DamagedTemplate t, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", TEMPLATE_DELETE);
            d.put("template", t.id());
            d.put("name", t.name());
            d.put("damaged", true);
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, BatchStore.UI_SOURCE, TEMPLATE_DELETE, t.name(), null,
                    null, ms, null, new JournalEntry.Sensitive(Map.of(), null, MAPPER.writeValueAsString(d)), null));
        } catch (RuntimeException e) {
            log.warn("The {} record of template {} could not be written ({}).", TEMPLATE_DELETE, t.id(),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Writes the {@value #SETTINGS_DISPLAY} record of one save of the job display settings (or the removal of one
     * setting): a summary in the subject column and, encrypted, the items hidden and shown again and the home folder
     * before and after. Display settings grant nothing; the record is ordinary.
     */
    public void displaySaved(DisplayChange change, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", SETTINGS_DISPLAY);
            if (change.removed() != null) {
                d.put("removed", change.removed());
            } else {
                ArrayNode hidden = d.putArray("hidden");
                change.hidden().forEach(hidden::add);
                ArrayNode shown = d.putArray("shown");
                change.shown().forEach(shown::add);
                d.put("homeBefore", change.homeBefore());
                d.put("homeAfter", change.homeAfter());
            }
            String document = MAPPER.writeValueAsString(d);
            if (tooLarge(document)) {
                d.remove("hidden");
                d.remove("shown");
                d.put("hiddenCount", change.hidden().size());
                d.put("shownCount", change.shown().size());
                document = MAPPER.writeValueAsString(d);
            }
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, BatchStore.UI_SOURCE, SETTINGS_DISPLAY, change.summary(),
                    null, null, ms, null, new JournalEntry.Sensitive(Map.of(), null, document), null));
        } catch (RuntimeException e) {
            log.warn("The job display record could not be written ({}).", e.getClass().getSimpleName());
        }
    }

    private void template(String event, TemplateRecord t, long startNanos) {
        try {
            Sink sink = sinks.getIfAvailable();
            if (sink == null) {
                return;
            }
            ObjectNode d = MAPPER.createObjectNode();
            d.put("event", event);
            d.put("template", t.id());
            d.put("name", t.name());
            ArrayNode jobs = d.putArray("jobs");
            t.jobs().forEach(j -> jobs.add(j.fullName()));
            if (t.clonedFrom() != null) {
                d.put("clonedFrom", t.clonedFrom());
                d.put("clonedFromName", t.clonedFromName());
            }
            long ms = Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
            sink.record(new JournalEntry(Instant.now(), null, BatchStore.UI_SOURCE, event, t.name(), null, null, ms,
                    null, new JournalEntry.Sensitive(Map.of(), null, MAPPER.writeValueAsString(d)), null));
        } catch (RuntimeException e) {
            log.warn("The {} record of template {} could not be written ({}).", event, t.id(),
                    e.getClass().getSimpleName());
        }
    }

    private String document(BatchRecord b, Runs runs, Actor actor, LaunchNote note, boolean withValues,
                            boolean withDrift) {
        ObjectNode d = MAPPER.createObjectNode();
        d.put("event", note.rerun() != null ? RERUN : LAUNCH);
        d.put("batch", b.number());
        d.put("name", b.name());
        d.put("source", b.source());
        if (b.templateId() != null) {
            d.put("templateId", b.templateId());
            d.put("template", b.templateName());
        }
        if (b.rerunOf() != null) {
            d.put("rerunOf", b.rerunOf());
            d.put("rerunKind", b.rerunKind() == null ? null : b.rerunKind().label());
        }
        if (actor instanceof Actor.Ui ui) {
            d.put("confirmedBy", ui.confirmedBy().label());
        }
        if (note.draftSource() != null) {
            d.put("draft", true);
            d.put("draftSource", note.draftSource());
        }
        if (note.rerun() != null) {
            ObjectNode r = d.putObject("rerun");
            r.put("sourceBatch", note.rerun().sourceBatch());
            r.put("kind", note.rerun().kind().label());
            if (withDrift) {
                ArrayNode changes = r.putArray("changes");
                for (RerunNote.Resolution x : note.rerun().resolutions()) {
                    ObjectNode c = changes.addObject();
                    c.put("sourcePosition", x.sourcePosition());
                    if (x.position() != null) {
                        c.put("position", x.position());
                    }
                    c.put("job", x.job());
                    if (x.parameter() != null) {
                        c.put("parameter", x.parameter());
                    }
                    if (x.change() != null) {
                        c.put("change", x.change());
                    }
                    c.put("action", x.action());
                }
            } else {
                r.put("changesOmitted", true);
                r.put("changeCount", note.rerun().resolutions().size());
            }
        }
        if (b.delaySeconds() != null) {
            // written once the first run was handled (decision H22): the later runs are still waiting to be sent
            d.put("delaySeconds", b.delaySeconds());
            d.put("waitingRuns", runs.rows().stream().filter(BatchJournal::waiting).count());
        }
        if (!withValues) {
            d.put("valuesOmitted", true);
        }
        ArrayNode list = d.putArray("runs");
        for (RunRecord r : runs.rows()) {
            ObjectNode n = list.addObject();
            n.put("position", r.position());
            putRun(n, runs, r, withValues);
            n.put("outcome", r.status().name());
            if (b.delaySeconds() != null && waiting(r)) {
                n.put("waiting", true);
            }
            if (r.queueId() != null) {
                n.put("queueId", r.queueId());
            }
            if (r.mergedWith() != null) {
                n.put("mergedWith", r.mergedWith());
            }
            if (r.reason() != null) {
                n.put("reason", r.reason());
            }
        }
        return MAPPER.writeValueAsString(d);
    }

    /** A run of a batch with a delay that waits for its turn: PENDING and its trigger not marked as sent. */
    private static boolean waiting(RunRecord r) {
        return r.status() == RunStatus.PENDING && !r.sent();
    }
}
