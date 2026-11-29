package io.jgw.batch;

import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.TriggerParameters;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Batch templates: named lists of jobs (repeats kept) without parameter values. A template is launched through the
 * normal launch form, which reads the current Jenkins defaults; the form can be filled from the last batch launched
 * from the template, with the same change check as a rerun ({@link DriftCheck}). Templates are never edited: a clone
 * is a new template linked to its source, which stays unchanged. Deleting a template leaves the batches launched from
 * it alone; they keep its name as text.
 *
 * <p>Only the admin UI creates and deletes templates (the admin session is enough: a template is neither policy nor a
 * request to Jenkins); both are journaled ({@value BatchJournal#TEMPLATE_CREATE}, {@value BatchJournal#TEMPLATE_DELETE}).
 * The reads are shared with the agent's operations: an agent sees a template only when it may read every job of it
 * ({@link #visibleToAgent}), with the same {@link Allowlist} code that checks its requests.
 *
 * <p>Every read verifies the template's tag (decision H10, {@link BatchStore#template}): a template whose stored data
 * fails the check is never launched, filled, cloned or used for Grant access ({@link #require} refuses it), the agent
 * never sees it (it is left out like an unknown one), and the admin UI lists it as damaged so it can be deleted.
 */
@Component
public class TemplateService {

    /** Most templates the gateway keeps. */
    public static final int MAX_TEMPLATES = 500;
    /** Longest template name. */
    public static final int MAX_NAME_LENGTH = BatchStore.MAX_NAME_LENGTH;
    /** Longest template description. */
    public static final int MAX_DESCRIPTION_LENGTH = BatchStore.MAX_TEMPLATE_DESCRIPTION_LENGTH;
    /** Name prefix of a clone. */
    public static final String COPY_PREFIX = "Copy of ";
    /** Text of the refusal for an unknown template (identical for the agent's invisible templates). */
    public static final String UNKNOWN_TEMPLATE = "Unknown template.";
    /** Ending of the refusal for a template that failed the integrity check (admin UI only). */
    public static final String DAMAGED_SUFFIX = " failed the integrity check, so it cannot be verified: it was changed"
            + " in batches.db outside the gateway. It cannot be used; delete it and save it again.";

    private final BatchStore store;
    private final Function<List<JobName>, Map<JobName, Optional<JobDefinition>>> definitions;
    private final Supplier<PolicySnapshot> snapshots;
    private final BatchJournal journal;
    private final Clock clock;

    @Autowired
    public TemplateService(BatchStore store, LaunchForms forms, JenkinsCalls calls, BatchJournal journal) {
        this(store, forms::definitions, calls::snapshot, journal, Clock.systemUTC());
    }

    TemplateService(BatchStore store, Function<List<JobName>, Map<JobName, Optional<JobDefinition>>> definitions,
                    Supplier<PolicySnapshot> snapshots, BatchJournal journal, Clock clock) {
        this.store = store;
        this.definitions = definitions;
        this.snapshots = snapshots;
        this.journal = journal;
        this.clock = clock;
    }

    /**
     * A template being put together in the editor (not stored).
     *
     * @param name           the typed name (checked on save)
     * @param description    the typed description, or empty
     * @param jobs           the jobs in order, repeats allowed
     * @param clonedFrom     id of the template this one is cloned from, or {@code null}
     * @param clonedFromName that template's name when the editor was opened, or {@code null}
     */
    public record Draft(String name, String description, List<JobName> jobs, Long clonedFrom, String clonedFromName) {
        public Draft {
            name = name == null ? "" : name;
            description = description == null ? "" : description;
            jobs = List.copyOf(jobs);
        }

        /** This draft with other jobs. */
        public Draft withJobs(List<JobName> other) {
            return new Draft(name, description, other, clonedFrom, clonedFromName);
        }
    }

    /**
     * A warning about one job of a template: the run of that job would be skipped.
     *
     * @param position 1-based position in the template
     * @param job      the job
     * @param text     what is wrong, e.g. {@value LaunchForms#NOT_FOUND_TEXT}
     */
    public record JobWarning(int position, JobName job, String text) {
    }

    /**
     * One template as the Templates screen shows it.
     *
     * @param template      the template
     * @param lastLaunch    the newest batch launched from it, if any
     * @param visibility    whether the agent can see it (read on every job)
     * @param launchability whether the agent could launch it (read and trigger on every job, operation enabled)
     * @param tooManyJobs   text when the template has more jobs than a batch may have runs now, else {@code null}
     */
    public record Overview(TemplateRecord template, Optional<BatchRecord> lastLaunch,
                           AgentAccess.BatchVisibility visibility, AgentAccess.TemplateLaunchability launchability,
                           String tooManyJobs) {

        /** Jobs that hide the template from the agent (empty when visible). */
        public List<AgentAccess.HiddenJob> hiddenJobs() {
            return visibility instanceof AgentAccess.Hidden h ? h.jobs() : List.of();
        }

        /** {@code true} if the agent could launch the template now. */
        public boolean agentCanLaunch() {
            return launchability instanceof AgentAccess.CanLaunch;
        }

        /** Jobs without read and trigger right for the agent (empty when it can launch or only the switch is off). */
        public List<JobName> noTrigger() {
            return launchability instanceof AgentAccess.CannotLaunch c ? c.noTrigger() : List.of();
        }

        /** {@code true} if the agent's batch launch operation is disabled. */
        public boolean operationDisabled() {
            return launchability instanceof AgentAccess.CannotLaunch c && c.operationDisabled();
        }
    }

    // ================================================================================================ reads

    /**
     * Templates whose name contains {@code query} (case-insensitive; blank = all), by name.
     *
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public List<TemplateRecord> list(String query) {
        return store.templates(query);
    }

    /** The template, if it exists. */
    public Optional<TemplateRecord> find(long id) {
        return id > 0 ? store.template(id) : Optional.empty();
    }

    /**
     * The template, which must pass the integrity check. For the admin UI only: the agent's operations treat a damaged
     * template as unknown.
     *
     * @throws GatewayException NOT_FOUND ({@value #UNKNOWN_TEMPLATE}, field {@code template}); INVALID_ARGUMENT (field
     *                          {@code template}) for a template that failed the integrity check; VAULT_LOCKED
     */
    public TemplateRecord require(long id) {
        Optional<TemplateRecord> t = find(id);
        if (t.isPresent()) {
            return t.get();
        }
        if (id > 0 && store.damagedTemplate(id).isPresent()) {
            throw damaged(id);
        }
        throw new GatewayException(ErrorCode.NOT_FOUND, UNKNOWN_TEMPLATE, "template", "Check the template id.");
    }

    /** Whether template {@code id} exists but failed the integrity check. */
    public boolean isDamaged(long id) {
        return id > 0 && store.damagedTemplate(id).isPresent();
    }

    /** The refusal for template {@code id} that failed the integrity check. */
    public static GatewayException damaged(long id) {
        return GatewayException.invalidArgument("template", "Stored data of template " + id + DAMAGED_SUFFIX);
    }

    /**
     * Templates whose name contains {@code query} (blank = all) and whose stored data failed the integrity check.
     *
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public List<BatchStore.DamagedTemplate> damaged(String query) {
        return store.damagedTemplates(query);
    }

    /** The newest batch launched from the template (drafts do not count), if any. */
    public Optional<BatchRecord> lastLaunch(long id) {
        return store.lastBatchOfTemplate(id);
    }

    /** Whether the agent can see the template: it needs read on every job of it. */
    public static AgentAccess.BatchVisibility visibility(Allowlist allowlist, TemplateRecord t) {
        return AgentAccess.batchVisibility(allowlist, t.jobs());
    }

    /** {@code true} if the agent may see the template (read on every job). */
    public static boolean visibleToAgent(Allowlist allowlist, TemplateRecord t) {
        return visibility(allowlist, t) instanceof AgentAccess.Visible;
    }

    /** Whether the agent could launch the template under {@code snapshot}. */
    public static AgentAccess.TemplateLaunchability launchability(PolicySnapshot snapshot, TemplateRecord t) {
        return AgentAccess.templateLaunchability(snapshot.allowlist(), t.jobs(), snapshot.enabledOperations());
    }

    /**
     * The templates an agent may see under {@code allowlist}, by name. Templates with a job the agent cannot read are
     * left out entirely.
     */
    public List<TemplateRecord> visibleTo(Allowlist allowlist) {
        return store.templates(null).stream().filter(t -> visibleToAgent(allowlist, t)).toList();
    }

    /**
     * The Templates screen: every matching template with its last launch and what the agent can do with it, from the
     * batch store and the current policy only (no Jenkins request).
     *
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     * @throws GatewayException               VAULT_LOCKED
     */
    public List<Overview> overview(String query) {
        PolicySnapshot snapshot = snapshots.get();
        int max = snapshot.limits().maxBatchRuns();
        List<Overview> out = new ArrayList<>();
        for (TemplateRecord t : store.templates(query)) {
            out.add(new Overview(t, store.lastBatchOfTemplate(t.id()), visibility(snapshot.allowlist(), t),
                    launchability(snapshot, t), t.jobs().size() > max ? "This template has " + t.jobs().size()
                    + " jobs; " + LaunchForms.tooManyRuns(max) : null));
        }
        return out;
    }

    /**
     * Reads the current definitions of the template's jobs from Jenkins (one slot of the concurrency limit) and lists
     * the jobs whose runs would be skipped.
     *
     * @throws GatewayException VAULT_LOCKED; Jenkins errors (UPSTREAM_ERROR, RATE_LIMITED when busy)
     */
    public List<JobWarning> check(TemplateRecord t) {
        return warnings(t.jobs(), definitions.apply(t.jobs()));
    }

    /**
     * The jobs whose runs would be skipped: unknown in Jenkins, a folder, parameters the gateway cannot send, or
     * disabled. Pure.
     *
     * @param defs the current definition per job, empty when Jenkins does not know it
     */
    public static List<JobWarning> warnings(List<JobName> jobs, Map<JobName, Optional<JobDefinition>> defs) {
        List<JobWarning> out = new ArrayList<>();
        int position = 0;
        for (JobName j : jobs) {
            position++;
            Optional<JobDefinition> d = defs.getOrDefault(j, Optional.empty());
            String text;
            if (d.isEmpty()) {
                text = LaunchForms.NOT_FOUND_TEXT;
            } else if (d.get().kind().isContainer()) {
                text = LaunchForms.CONTAINER_TEXT;
            } else if (!TriggerParameters.batchBlockers(d.get().params()).isEmpty()) {
                text = RunAbility.blockedText(d.get().params()) + " — will be skipped";
            } else if (!d.get().buildable()) {
                text = RunAbility.DISABLED_TEXT;
            } else {
                continue;
            }
            out.add(new JobWarning(position, j, text));
        }
        return out;
    }

    // ================================================================================================ editor

    /** An editor for a new template with the jobs of the cart (repeats kept). */
    public static Draft fromJobs(List<JobName> jobs) {
        return new Draft("", "", jobs, null, null);
    }

    /**
     * An editor for a new template with the jobs of a batch (repeats kept), named like the batch.
     *
     * @throws GatewayException NOT_FOUND (unknown batch), INVALID_ARGUMENT (its stored data failed the integrity check)
     */
    public Draft fromBatch(long number) {
        BatchStore.AuthenticatedBatch a = (number > 0 ? store.authenticatedBatch(number)
                : Optional.<BatchStore.AuthenticatedBatch>empty())
                .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, RerunService.UNKNOWN_BATCH, "batch",
                        "Check the batch number."));
        if (!a.intact()) {
            throw GatewayException.invalidArgument("batch", "Stored data of batch #" + number
                    + " failed the integrity check; it cannot be saved as a template.");
        }
        return new Draft(a.batch().name(), "", a.jobs(), null, null);
    }

    /**
     * An editor for a clone: "Copy of ..." (cut to {@value #MAX_NAME_LENGTH} characters), the description and the jobs
     * of the source. The source itself is never changed.
     *
     * @throws GatewayException NOT_FOUND for an unknown template
     */
    public Draft cloneOf(long id) {
        TemplateRecord source = require(id);
        String name = BatchNames.clean(COPY_PREFIX + source.name());
        return new Draft(name, source.description() == null ? "" : source.description(), source.jobs(), source.id(),
                source.name());
    }

    /**
     * Checks a job before the editor adds it, like adding it to the cart: Jenkins must know it, it must not be a folder
     * and it must not have parameters the gateway cannot send (a disabled job may be added; its run will be skipped).
     *
     * @throws GatewayException NOT_FOUND, UNSUPPORTED_OBJECT (field {@code job}); VAULT_LOCKED; Jenkins errors
     */
    public void requireAddable(JobName job) {
        Objects.requireNonNull(job, "job");
        CartService.requireAddable(definitions.apply(List.of(job)).getOrDefault(job, Optional.empty()));
    }

    // ================================================================================================ writes

    /**
     * Saves a new template and journals it ({@value BatchJournal#TEMPLATE_CREATE}). A clone keeps a link to its
     * source; when the source was deleted meanwhile the template is saved without the link.
     *
     * @return the stored template
     * @throws GatewayException               INVALID_ARGUMENT (field {@code name}, {@code description} or
     *                                        {@code job}); LIMIT_EXCEEDED (more jobs than {@code maxBatchRuns}, field
     *                                        {@code job}; {@value #MAX_TEMPLATES} templates exist, field
     *                                        {@code name}); VAULT_LOCKED
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public TemplateRecord create(Draft draft) {
        long start = System.nanoTime();
        String raw = draft.name().strip();
        if (raw.length() > MAX_NAME_LENGTH) {
            throw GatewayException.invalidArgument("name", "A template name has at most " + MAX_NAME_LENGTH
                    + " characters.");
        }
        String name = BatchNames.clean(raw);
        if (name.isEmpty()) {
            throw GatewayException.invalidArgument("name", "Enter a name for the template.");
        }
        String description = cleanDescription(draft.description());
        if (description.length() > MAX_DESCRIPTION_LENGTH) {
            throw GatewayException.invalidArgument("description", "A description has at most "
                    + MAX_DESCRIPTION_LENGTH + " characters.");
        }
        if (draft.jobs().isEmpty()) {
            throw GatewayException.invalidArgument("job", "A template needs at least one job.");
        }
        int max = snapshots.get().limits().maxBatchRuns();
        if (draft.jobs().size() > max) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(max), "job", null);
        }
        Long clonedFrom = null;
        String clonedFromName = null;
        if (draft.clonedFrom() != null) {
            Optional<TemplateRecord> source = find(draft.clonedFrom());
            if (source.isEmpty() && draft.clonedFrom() > 0 && store.damagedTemplate(draft.clonedFrom()).isPresent()) {
                throw GatewayException.invalidArgument("name", "Stored data of template " + draft.clonedFrom()
                        + DAMAGED_SUFFIX.replace("It cannot be used", "It cannot be cloned"));
            }
            if (source.isPresent()) {
                clonedFrom = source.get().id();
                clonedFromName = source.get().name();
            }
        }
        OptionalLong id = store.insertTemplate(new NewTemplate(name, description.isEmpty() ? null : description,
                draft.jobs(), clonedFrom, clonedFromName, clock.instant()), MAX_TEMPLATES);
        if (id.isEmpty()) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, "There can be at most " + MAX_TEMPLATES
                    + " templates. Delete one first.", "name", null);
        }
        TemplateRecord saved = store.template(id.getAsLong()).orElseThrow(
                () -> new IllegalStateException("the saved template cannot be read"));
        journal.templateCreated(saved, start);
        return saved;
    }

    /**
     * Deletes a template and journals it ({@value BatchJournal#TEMPLATE_DELETE}); batches launched from it keep its
     * name as text.
     *
     * @return the deleted template, or empty if there was none
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public Optional<TemplateRecord> delete(long id) {
        long start = System.nanoTime();
        Optional<TemplateRecord> t = find(id);
        if (t.isEmpty() || !store.deleteTemplate(id)) {
            return Optional.empty();
        }
        journal.templateDeleted(t.get(), start);
        return t;
    }

    /**
     * Deletes a template that failed the integrity check and journals it ({@value BatchJournal#TEMPLATE_DELETE} with
     * {@code damaged: true}; no job names, they may be forged).
     *
     * @return the deleted template, or empty if there was no damaged template with this id
     * @throws BatchStoreUnavailableException when the batch store is unavailable
     */
    public Optional<BatchStore.DamagedTemplate> deleteDamaged(long id) {
        long start = System.nanoTime();
        Optional<BatchStore.DamagedTemplate> d = id > 0 ? store.damagedTemplate(id) : Optional.empty();
        if (d.isEmpty() || !store.deleteTemplate(id)) {
            return Optional.empty();
        }
        journal.damagedTemplateDeleted(d.get(), start);
        return d;
    }

    /**
     * A description as stored: line breaks normalized to LF, other control and format characters removed, trimmed.
     * Not cut: a description over the maximum is refused.
     */
    static String cleanDescription(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("\r\n", "\n").replace('\r', '\n');
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            int type = Character.getType(cp);
            boolean keep = cp == '\n' || cp == '\t' || !(Character.isISOControl(cp) || type == Character.FORMAT
                    || type == Character.LINE_SEPARATOR || type == Character.PARAGRAPH_SEPARATOR
                    || type == Character.SURROGATE);
            if (keep) {
                b.appendCodePoint(cp);
            }
        });
        return b.toString().strip();
    }

    // ================================================================================================ launch

    /**
     * The values of the newest batch launched from the template, to fill the launch form. The template stores no
     * values: they come from that batch, which must still exist, have exactly the template's jobs in order and pass
     * the integrity check. The caller compares them with the current definitions ({@link RerunService#drift}).
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@code fill}) when there is no such batch or its values cannot
     *                          be used
     */
    public RerunService.RerunSelection lastLaunchValues(TemplateRecord t) {
        BatchRecord b = lastLaunch(t.id()).orElseThrow(() -> GatewayException.invalidArgument("fill",
                "The template has not been launched yet."));
        // one read: the jobs compared with the template and the values used come from it
        BatchStore.AuthenticatedBatch a = store.authenticatedBatch(b.number()).orElse(null);
        if (a == null || !a.intact()) {
            throw GatewayException.invalidArgument("fill", "Stored data of batch #" + b.number()
                    + " failed the integrity check; its values cannot be used.");
        }
        b = a.batch();
        List<RunRecord> runs = a.runs();
        if (!a.jobs().equals(t.jobs())) {
            throw GatewayException.invalidArgument("fill", "Batch #" + b.number()
                    + " does not have the jobs of this template; its values cannot be used.");
        }
        List<RerunService.SelectedRun> selected = new ArrayList<>();
        for (RunRecord r : runs) {
            RunValues v = a.values().get(r.position());
            if (v == null || v.definitions() == null) {
                throw GatewayException.invalidArgument("fill", "Stored data of batch #" + b.number()
                        + " failed the integrity check; its values cannot be used.");
            }
            selected.add(new RerunService.SelectedRun(r.position(), r.job(), r.status(), v));
        }
        return new RerunService.RerunSelection(b, RerunKind.ALL, selected);
    }

    /** "Fill from last launch (#57)". */
    public static String fillLabel(long batch) {
        return "Fill from last launch (#" + batch + ")";
    }
}
