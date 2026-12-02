package io.jgw.batch;

import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.PolicySnapshot;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Launches batches. A launch from the admin UI is not limited by the agent policy (allowlist, parameter constraints,
 * operation switches, hourly limits; decision H4) but its runs go through the gateway-wide concurrency gate like every
 * other Jenkins request ({@link BatchLauncher}). The batch is stored RUNNING with its runs PENDING before anything is
 * sent; the caller gets the number at once and the runs are sent in the background.
 */
@Component
public class LaunchService {

    private final BatchStore store;
    private final BatchLauncher launcher;
    private final BatchJournal journal;
    private final Supplier<PolicySnapshot> snapshots;
    private final Clock clock;

    @Autowired
    public LaunchService(BatchStore store, BatchLauncher launcher, BatchJournal journal, JenkinsCalls calls) {
        this(store, launcher, journal, calls::snapshot, Clock.systemDefaultZone());
    }

    LaunchService(BatchStore store, BatchLauncher launcher, BatchJournal journal, Supplier<PolicySnapshot> snapshots,
                  Clock clock) {
        this.store = store;
        this.launcher = launcher;
        this.journal = journal;
        this.snapshots = snapshots;
        this.clock = clock;
    }

    /**
     * Stores and launches a batch confirmed in the admin UI; the {@code batch.launch} journal record is written when
     * every run was handled, or, for a batch with a delay between its runs, as soon as the first run was handled
     * (decision H22; the later sends get records of their own).
     *
     * @return the batch number
     * @throws GatewayException               {@code LIMIT_EXCEEDED} for more than {@code maxBatchRuns} runs,
     *                                        {@code VAULT_LOCKED}
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public long launchFromUi(LaunchPlan plan, Actor.Ui actor) {
        return launchFromUi(plan, actor, LaunchNote.NONE);
    }

    /**
     * {@link #launchFromUi(LaunchPlan, Actor.Ui)} with what the journal record says besides the runs (a rerun is
     * journaled as {@value BatchJournal#RERUN} with its {@link RerunNote}).
     */
    public long launchFromUi(LaunchPlan plan, Actor.Ui actor, LaunchNote note) {
        long startNanos = System.nanoTime();
        checkSize(plan);
        Instant now = clock.instant();
        String name = batchName(plan, now);
        NewBatch batch = new NewBatch(name, actor.source(), null, BatchStatus.RUNNING, now, now, plan.rerunOf(),
                plan.rerunKind(), plan.templateId(), plan.templateName(), actor.confirmedBy().label(),
                plan.delaySeconds());
        List<NewRun> runs = plan.runs().stream()
                .map(r -> new NewRun(r.job(), r.kind(), r.values(), r.definitions())).toList();
        LongConsumer record = n -> journal.launched(n, actor, startNanos, note);
        return launch(() -> store.insertBatch(batch, runs), plan, record);
    }

    /**
     * Starts a UI launch: without a delay the launch record is written when every run was handled, with a delay as
     * soon as the chain handled the first run, which it then covers (written once, never again at the end).
     */
    private long launch(java.util.function.LongSupplier insert, LaunchPlan plan, LongConsumer record) {
        if (plan.delaySeconds() == null) {
            return launcher.launch(insert, plannedJobs(plan), Map.of(), null, record);
        }
        return launcher.launch(insert, plannedJobs(plan), Map.of(), plan.delaySeconds(),
                new BatchLauncher.LaunchRecord(record, () -> true), n -> { });
    }

    /**
     * Launches a draft batch (saved by the agent without the rights to launch it) with the values confirmed in the
     * admin UI: the plan must have exactly the draft's jobs in the draft's order. The draft itself becomes the launched
     * batch (same number): its runs get the plan's values and definition snapshots, its status RUNNING, and its delay
     * between runs becomes the plan's {@link LaunchPlan#delaySeconds()} (the value passed at launch wins over the one
     * the draft was saved with; {@code null} launches it without a delay); the journal record is
     * {@value BatchJournal#LAUNCH} with {@code draft: true} and the draft's original source.
     *
     * @return the batch number (the draft's)
     * @throws GatewayException      NOT_FOUND (no such batch), INVALID_ARGUMENT (not a draft, or other jobs),
     *                               LIMIT_EXCEEDED, VAULT_LOCKED
     * @throws DamagedRunException   if a run's stored data fails the integrity check (nothing is launched)
     */
    public long launchDraftFromUi(long draft, LaunchPlan plan, Actor.Ui actor) {
        long startNanos = System.nanoTime();
        checkSize(plan);
        BatchStore.AuthenticatedBatch a = store.authenticatedBatch(draft).orElseThrow(() -> new GatewayException(
                ErrorCode.NOT_FOUND, "Unknown batch.", "batch", null));
        BatchRecord b = a.batch();
        if (!b.isDraft()) {
            throw GatewayException.invalidArgument("batch", "Batch #" + draft + " is not a draft (anymore).");
        }
        if (!a.intact()) {
            throw new DamagedRunException(draft, a.damagedPositions().stream().findFirst().orElse(1));
        }
        // the planned jobs must be the draft's authenticated jobs, from one read
        List<JobName> stored = a.jobs();
        List<JobName> planned = plan.runs().stream().map(LaunchPlan.Run::job).toList();
        if (!stored.equals(planned)) {
            throw GatewayException.invalidArgument("batch", "The form does not match draft #" + draft
                    + ". Reload the page and try again.");
        }
        List<RunValues> resolved = plan.runs().stream().map(r -> new RunValues(r.values(), r.definitions())).toList();
        // the kinds read for this launch: an agent's draft was saved without them
        List<JobKind> kinds = plan.runs().stream().map(LaunchPlan.Run::kind).toList();
        Instant now = clock.instant();
        return launch(() -> {
            try {
                store.launchDraft(draft, now, actor.confirmedBy().label(), resolved, plan.delaySeconds(), kinds);
            } catch (IllegalStateException e) {
                throw GatewayException.invalidArgument("batch", "Batch #" + draft + " is not a draft (anymore).");
            }
            return draft;
        }, plan, n -> journal.launched(n, actor, startNanos, LaunchNote.draft(b.source())));
    }

    /** The jobs of a plan by position: the launcher sends a run only for the job planned for its position. */
    private static List<JobName> plannedJobs(LaunchPlan plan) {
        return plan.runs().stream().map(LaunchPlan.Run::job).toList();
    }

    /**
     * Stores and launches a batch for an agent whose every run passed the agent checks (rights, parameter checks
     * against the definitions read for this request). Each run is checked again right before its POST, with the
     * parameter constraints of the agent's allowlist rule ({@link LaunchPlan.Run#constraintsOrNull()}). When every run
     * was handled, the entries of {@code reserved} that no trigger POST used are given back: runs that were never sent,
     * and runs skipped or refused by the check right before the POST; a run whose POST may have been sent (UNKNOWN)
     * stays charged, and never more is given back than was reserved. The
     * launch is journaled by the agent's API call, not here.
     * <p>
     * With a delay between runs ({@link LaunchPlan#delaySeconds()}) the runs are sent over a longer time, possibly
     * after a restart, so the entries reserved now would be charged in the wrong hour: they are all given back as soon
     * as the batch is stored, and {@link BatchLauncher} reserves one entry of the same hourly window right before each
     * run is sent (and gives it back when that run sent no POST). The reservation of the whole batch at creation still
     * decides whether the batch is accepted at all.
     *
     * @return the batch number
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public long launchForAgent(LaunchPlan plan, Actor.Agent actor, HourlyBudget.Reservation reserved) {
        return launchForAgent(plan, actor, reserved, () -> false);
    }

    /**
     * {@link #launchForAgent(LaunchPlan, Actor.Agent, HourlyBudget.Reservation)} for a call whose own journal record
     * holds the launch: {@code callRecordCovers} is asked when the chain of a batch with a delay handled its first run;
     * {@code true} (the call still waits and builds its record afterwards) means that run gets no
     * {@value BatchJournal#RUN_SEND} record of its own (decision H22). Every later run gets one.
     */
    public long launchForAgent(LaunchPlan plan, Actor.Agent actor, HourlyBudget.Reservation reserved,
                               java.util.function.BooleanSupplier callRecordCovers) {
        Instant now = clock.instant();
        String name = batchName(plan, now);
        NewBatch batch = new NewBatch(name, actor.source(), actor.tokenId(), BatchStatus.RUNNING, now, now,
                plan.rerunOf(), plan.rerunKind(), plan.templateId(), plan.templateName(), AGENT_CONFIRMATION,
                plan.delaySeconds());
        boolean delayed = plan.delaySeconds() != null;
        List<NewRun> runs = plan.runs().stream()
                .map(r -> new NewRun(r.job(), r.kind(), r.values(), r.definitions())).toList();
        Map<Integer, Map<String, List<String>>> constraints = new HashMap<>();
        for (int i = 0; i < plan.runs().size(); i++) {
            Map<String, List<String>> c = plan.runs().get(i).constraintsOrNull();
            if (c != null) {
                constraints.put(i + 1, c);
            }
        }
        BatchLauncher.LaunchRecord record = new BatchLauncher.LaunchRecord(n -> { }, callRecordCovers);
        return launcher.launch(() -> {
            long n = store.insertBatch(batch, runs);
            if (delayed) {
                reserved.refund(reserved.held()); // each run reserves its own entry right before it is sent
            }
            return n;
        }, plannedJobs(plan), constraints, plan.delaySeconds(), record, n -> {
            // runs whose POST was or may have been sent stay charged; skipped or refused runs (no POST) are refunded
            java.util.OptionalInt posted = launcher.postsMaybeSent(n);
            long sent = posted.isPresent() ? posted.getAsInt()
                    : store.runs(n).stream().filter(RunRecord::sent).count();
            if (sent > 0) {
                actor.mutations().markSent();
            }
            reserved.refund((int) Math.max(0, reserved.held() - sent));
        });
    }

    /**
     * Saves a draft for an agent that may not launch every job: the values exactly as passed (schema-checked only), no
     * definitions, and no request to Jenkins. The draft is launched only in the admin UI.
     *
     * @return the draft's batch number
     * @throws GatewayException {@code LIMIT_EXCEEDED} (field {@code runs}) when the token already has
     *                          {@code draftsPerToken} drafts
     */
    public long saveDraftForAgent(LaunchPlan plan, Actor.Agent actor) {
        return insertDraft(plan, actor, null,
                "Not allowed by the gateway policy, and the batch could not be saved as a draft");
    }

    /**
     * Saves a draft that the agent sent for review on purpose ({@code batches.draft}, decision C26): stored exactly like
     * {@link #saveDraftForAgent} (the values as passed, no definitions or job kinds, counted by the same per-token
     * limit, launched only in the admin UI), with {@link #FOR_REVIEW} in its sealed {@code confirmed_by} column so the
     * admin UI can tell it from a draft saved because the agent lacked rights. The caller has checked the values.
     *
     * @return the draft's batch number
     * @throws GatewayException {@code LIMIT_EXCEEDED} (field {@code runs}) when the token already has
     *                          {@code draftsPerToken} drafts
     */
    public long saveDraftForReview(LaunchPlan plan, Actor.Agent actor) {
        return insertDraft(plan, actor, FOR_REVIEW, DRAFT_NOT_SAVED);
    }

    /**
     * The per-token draft limit of {@code batches.draft}, checked early, before anything is read from Jenkins. The
     * authoritative check is the one {@link #saveDraftForReview} makes in the transaction that stores the draft.
     *
     * @throws GatewayException {@code LIMIT_EXCEEDED} (field {@code runs}) when the token already has
     *                          {@code draftsPerToken} drafts; nothing is saved
     */
    public void requireDraftRoom(Actor.Agent actor) {
        int max = snapshots.get().limits().draftsPerToken();
        if (store.countDrafts(actor.tokenId()) >= max) {
            throw draftLimit(DRAFT_NOT_SAVED, max);
        }
    }

    private static final String DRAFT_NOT_SAVED = "The batch was not saved as a draft";

    private static GatewayException draftLimit(String what, int max) {
        return new GatewayException(ErrorCode.LIMIT_EXCEEDED, what + ": this token already has " + max
                + " drafts.", "runs", "Ask the user to launch or delete your drafts in the gateway UI.");
    }

    /** Stores the draft; the per-token limit is counted in the same transaction (concurrent calls cannot exceed it). */
    private long insertDraft(LaunchPlan plan, Actor.Agent actor, String marker, String what) {
        int max = snapshots.get().limits().draftsPerToken();
        Instant now = clock.instant();
        NewBatch batch = new NewBatch(batchName(plan, now), actor.source(), actor.tokenId(), BatchStatus.DRAFT, now,
                null, plan.rerunOf(), plan.rerunKind(), plan.templateId(), plan.templateName(), marker,
                plan.delaySeconds());
        List<NewRun> runs = plan.runs().stream().map(r -> new NewRun(r.job(), null, r.values(), null)).toList();
        return store.insertDraft(batch, runs, max).orElseThrow(() -> draftLimit(what, max));
    }

    /** {@code confirmedBy} of a batch launched by an agent. */
    public static final String AGENT_CONFIRMATION = "agent";

    /**
     * {@code confirmedBy} of an unlaunched draft that the agent sent for review with {@code batches.draft} (decision
     * C26). It is no confirmation: {@link BatchLauncher} grants it no authority (a draft is never sent anyway), and
     * launching the draft in the admin UI replaces it with the administrator's confirmation.
     */
    public static final String FOR_REVIEW = "review";

    /** The typed name, or the default name with the time of {@code now} in UTC (never the process time zone). */
    static String batchName(LaunchPlan plan, Instant now) {
        String name = BatchNames.clean(plan.name());
        if (name.isEmpty() && plan.templateName() != null) {
            return BatchNames.templateDefaultName(plan.templateName(), now.atZone(ZoneOffset.UTC));
        }
        if (name.isEmpty()) {
            List<JobName> jobs = plan.runs().stream().map(LaunchPlan.Run::job).toList();
            return BatchNames.defaultName(jobs, now.atZone(ZoneOffset.UTC));
        }
        return name;
    }

    private void checkSize(LaunchPlan plan) {
        int max = snapshots.get().limits().maxBatchRuns();
        if (plan.runs().isEmpty()) {
            throw GatewayException.invalidArgument("job", "Choose at least one job.");
        }
        if (plan.runs().size() > max) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(max), "job", null);
        }
    }
}
