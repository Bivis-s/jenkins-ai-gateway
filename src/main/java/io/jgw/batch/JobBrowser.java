package io.jgw.batch;

import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.IndexedJob;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobIndex;
import io.jgw.core.JobItem;
import io.jgw.core.JobName;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.VaultLockListener;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The job browser of the admin UI: one Jenkins folder level at a time, name search over the whole tree, the Job
 * display settings and the allowlist rule coverage (decisions H1, H2).
 *
 * <ul>
 *   <li>Every Jenkins read goes through {@link JenkinsPort} with a {@link JenkinsCall} of the current vault state and
 *       holds one slot of the gateway-wide {@link ConcurrencyGate} (waiting up to {@value #GATE_WAIT_SECONDS} s), so
 *       the UI and the agent together stay within the concurrency limit. Nothing is journaled per view.</li>
 *   <li>Job display settings ({@code batches.db}) only decide what the browser shows: a hidden folder hides its
 *       whole subtree. They never change agent access; when the store is unavailable, everything is shown with the
 *       store's message.</li>
 *   <li>Agent badges and "View as agent" are computed from the current policy snapshot with the same
 *       {@link Allowlist} code that checks agent requests ({@link AgentAccess}).</li>
 *   <li>The whole-tree index (search, Job display, coverage) is cached in memory for {@value #INDEX_TTL_SECONDS} s
 *       per vault revision and Jenkins address, and dropped when the vault locks.</li>
 * </ul>
 */
@Component
public class JobBrowser implements VaultLockListener {

    static final int GATE_WAIT_SECONDS = 10;
    static final int INDEX_TTL_SECONDS = 60;
    /** Items of one folder level that Jenkins is asked for (see {@link JenkinsPort#children}). */
    public static final int FOLDER_LIMIT = 2000;
    public static final int MAX_SEARCH_RESULTS = 200;
    public static final int MAX_QUERY_LENGTH = 200;
    /**
     * Search results whose job definitions are read to decide Run / Add to batch (in one gate slot, in result order);
     * later jobs of the result are shown with the buttons disabled and a pointer to their folder.
     */
    public static final int SEARCH_DEFINITION_READS = 20;
    /** Reason for search results beyond {@link #SEARCH_DEFINITION_READS}. */
    public static final String NOT_CHECKED_TEXT = "Search checks the parameters of the first "
            + SEARCH_DEFINITION_READS + " jobs only. Open the folder of this job to run it.";

    private final JenkinsPort port;
    private final Supplier<PolicySnapshot> policy;
    private final Function<PolicySnapshot, JenkinsCall> calls;
    private final BatchStore store;
    private final Supplier<ConcurrencyGate> gate;
    private final LongSupplier clockMillis;

    private record CachedIndex(long revision, String origin, long fetchedAtMillis, JobIndex index) {
    }

    private CachedIndex cached;

    @Autowired
    public JobBrowser(JenkinsPort port, JenkinsCalls calls, BatchStore store, ObjectProvider<ConcurrencyGate> gate) {
        this(port, calls::snapshot, calls::forUi, store, () -> {
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw new IllegalStateException("no concurrency gate");
            }
            return g;
        }, System::currentTimeMillis);
    }

    JobBrowser(JenkinsPort port, Supplier<PolicySnapshot> policy, Function<PolicySnapshot, JenkinsCall> calls,
               BatchStore store, Supplier<ConcurrencyGate> gate, LongSupplier clockMillis) {
        this.port = port;
        this.policy = policy;
        this.calls = calls;
        this.store = store;
        this.gate = gate;
        this.clockMillis = clockMillis;
    }

    // ================================================================================================ models

    /** One breadcrumb: label and the folder it opens (empty = Jenkins root). */
    public record Crumb(String label, Optional<JobName> folder) {
    }

    /**
     * One listed item.
     *
     * @param item         the Jenkins item
     * @param badge        the agent's rights on it ({@code null} for folders)
     * @param ability      whether Run / Add to batch are offered
     * @param agentVisible whether the agent sees it (as a job or a navigation folder)
     */
    public record Row(JobItem item, AgentAccess.Badge badge, RunAbility ability, boolean agentVisible) {

        public boolean container() {
            return item.kind().isContainer();
        }
    }

    /**
     * One folder level.
     *
     * @param folder               the folder (empty = Jenkins root)
     * @param breadcrumbs          path from the root to the folder
     * @param rows                 visible items in Jenkins order
     * @param hiddenByDisplay      items hidden by the Job display settings
     * @param hiddenFromAgent      items left out because the agent does not see them (only with "View as agent")
     * @param folderHidden         the folder itself lies in a subtree hidden by the Job display settings
     * @param folderHiddenFromAgent the folder itself is hidden from the agent (only with "View as agent")
     * @param asAgent              whether "View as agent" is on
     * @param truncated            Jenkins listed the maximum number of items; more may exist
     * @param notice               explanation to show above the list, or {@code null}
     * @param storeNotice          message when the Job display settings could not be read, or {@code null}
     */
    public record FolderView(Optional<JobName> folder, List<Crumb> breadcrumbs, List<Row> rows, int hiddenByDisplay,
                             int hiddenFromAgent, boolean folderHidden, boolean folderHiddenFromAgent, boolean asAgent,
                             boolean truncated, String notice, String storeNotice) {
    }

    /**
     * One search result.
     *
     * @param item    the indexed item
     * @param badge   the agent's rights on it ({@code null} for folders)
     * @param ability whether Run / Add to batch are offered, from the job's current definition
     */
    public record IndexedRow(IndexedJob item, AgentAccess.Badge badge, RunAbility ability) {

        public boolean container() {
            return item.kind().isContainer();
        }

        /** The folder that lists this item (empty = Jenkins root). */
        public Optional<JobName> parent() {
            return item.fullName().parent();
        }
    }

    /**
     * Search results.
     *
     * @param query          the normalized query
     * @param rows           at most {@value #MAX_SEARCH_RESULTS} matches
     * @param more           more items matched than are listed
     * @param indexTruncated the Jenkins tree was larger than the index bounds
     * @param storeNotice    message when the Job display settings could not be read, or {@code null}
     */
    public record SearchResult(String query, List<IndexedRow> rows, boolean more, boolean indexTruncated,
                               String storeNotice) {
    }

    /**
     * One row of the Job display settings.
     *
     * @param item           the item
     * @param badge          the agent's rights ({@code null} for folders)
     * @param hidden         the item's own setting is "hidden"
     * @param hiddenBy       the closest hidden ancestor folder, if any (then the item is hidden whatever its setting)
     * @param home           the item is the home folder
     */
    public record DisplayRow(IndexedJob item, AgentAccess.Badge badge, boolean hidden, Optional<JobName> hiddenBy,
                             boolean home) {

        public boolean container() {
            return item.kind().isContainer();
        }
    }

    /**
     * The Job display settings screen.
     *
     * @param folder      the listed folder (empty = Jenkins root); ignored while searching
     * @param breadcrumbs path to the folder
     * @param query       search text, or empty
     * @param rows        items of the folder level, or the search matches
     * @param more        more search matches than listed
     * @param home        the home folder (empty = Jenkins root)
     * @param missing     show/hide settings of names that are not in Jenkins (only when the index is complete)
     * @param truncated   the Jenkins tree was larger than the index bounds (missing entries are then not listed)
     */
    public record DisplayTree(Optional<JobName> folder, List<Crumb> breadcrumbs, String query, List<DisplayRow> rows,
                              boolean more, Optional<JobName> home, List<String> missing, boolean truncated) {
    }

    /**
     * Rule coverage: per rule pattern, the number of Jenkins items whose deciding rule it is.
     *
     * @param counts    pattern -> items, in rule order
     * @param truncated the Jenkins tree was larger than the index bounds (counts may be too low)
     */
    public record RuleCoverage(Map<String, Integer> counts, boolean truncated) {
    }

    // ================================================================================================ browse

    /**
     * One folder level; without {@code requested} the home folder of the Job display settings. If the home folder no
     * longer exists in Jenkins, the root is shown with a notice.
     *
     * @throws GatewayException VAULT_LOCKED; UPSTREAM_ERROR / UPSTREAM_AUTH / TIMEOUT when Jenkins cannot be read or is
     *                          not configured; NOT_FOUND / INVALID_ARGUMENT for a requested folder that is not one;
     *                          RATE_LIMITED when no concurrency slot became free
     */
    public FolderView folder(Optional<JobName> requested, boolean asAgent) {
        return list(requested, requested.isEmpty(), asAgent);
    }

    /** The Jenkins root level, whatever the home folder is. */
    public FolderView root(boolean asAgent) {
        return list(Optional.empty(), false, asAgent);
    }

    private FolderView list(Optional<JobName> requested, boolean useHome, boolean asAgent) {
        PolicySnapshot snapshot = policy.get();
        Display display = display();
        Optional<JobName> folder = useHome ? display.settings().homeFolder() : requested;
        String notice = null;
        List<JobItem> items;
        try {
            Optional<JobName> f = folder;
            items = read(snapshot, c -> port.children(c, f));
        } catch (GatewayException e) {
            boolean missingHome = useHome && folder.isPresent()
                    && (e.code() == ErrorCode.NOT_FOUND || e.code() == ErrorCode.INVALID_ARGUMENT);
            if (!missingHome) {
                throw e;
            }
            notice = "The home folder " + folder.get().fullName()
                    + " is no longer a folder in Jenkins; showing the Jenkins root. Choose another home folder in "
                    + "Settings → Job display.";
            folder = Optional.empty();
            items = read(snapshot, c -> port.children(c, Optional.empty()));
        }
        Allowlist allowlist = snapshot.allowlist();
        boolean folderHidden = folder.map(f -> hiddenBy(display.settings(), f).isPresent()).orElse(false);
        boolean folderHiddenFromAgent = asAgent && folder.map(f -> !AgentAccess.visibleToAgent(allowlist, f)).orElse(false);
        List<Row> rows = new ArrayList<>();
        int hiddenByDisplay = 0;
        int hiddenFromAgent = 0;
        for (JobItem item : items) {
            // inside the listed folder only: a folder the administrator opened explicitly shows its content
            if (hiddenBelow(display.settings(), item.fullName(), folder).isPresent()) {
                hiddenByDisplay++;
                continue;
            }
            boolean agentVisible = AgentAccess.visibleToAgent(allowlist, item.fullName());
            if (asAgent && (!agentVisible || folderHiddenFromAgent)) {
                hiddenFromAgent++;
                continue;
            }
            AgentAccess.Badge badge = item.kind().isContainer() ? null : AgentAccess.badge(allowlist, item.fullName());
            rows.add(new Row(item, badge, RunAbility.of(item), agentVisible));
        }
        return new FolderView(folder, breadcrumbs(folder), List.copyOf(rows), hiddenByDisplay, hiddenFromAgent,
                folderHidden, folderHiddenFromAgent, asAgent, items.size() >= FOLDER_LIMIT, notice, display.notice());
    }

    /**
     * Case-insensitive substring search over the full names of the whole tree, visible items only (Job display
     * settings, and the agent's visibility with {@code asAgent}). The index has no parameters, so the definitions of
     * the first {@value #SEARCH_DEFINITION_READS} matching jobs are read (one gate slot) to decide Run / Add to batch
     * as in folder rows; a job whose definition was not read or could not be read gets the buttons disabled with a
     * neutral reason, never enabled.
     */
    public SearchResult search(String query, boolean asAgent) {
        String q = normalizeQuery(query);
        if (q.isEmpty()) {
            return new SearchResult(q, List.of(), false, false, null);
        }
        PolicySnapshot snapshot = policy.get();
        Display display = display();
        JobIndex index = index(snapshot);
        String needle = q.toLowerCase(Locale.ROOT);
        List<IndexedJob> matches = new ArrayList<>();
        boolean more = false;
        for (IndexedJob item : index.items()) {
            if (!item.fullName().fullName().toLowerCase(Locale.ROOT).contains(needle)
                    || hiddenBy(display.settings(), item.fullName()).isPresent()
                    || (asAgent && !AgentAccess.visibleToAgent(snapshot.allowlist(), item.fullName()))) {
                continue;
            }
            if (matches.size() >= MAX_SEARCH_RESULTS) {
                more = true;
                break;
            }
            matches.add(item);
        }
        Map<JobName, RunAbility> abilities = searchAbilities(snapshot, matches);
        List<IndexedRow> rows = new ArrayList<>();
        for (IndexedJob item : matches) {
            if (item.kind().isContainer()) {
                rows.add(new IndexedRow(item, null, new RunAbility(RunAbility.Kind.NOT_A_JOB, null)));
            } else {
                rows.add(new IndexedRow(item, AgentAccess.badge(snapshot.allowlist(), item.fullName()),
                        abilities.getOrDefault(item.fullName(), RunAbility.unchecked(NOT_CHECKED_TEXT))));
            }
        }
        return new SearchResult(q, List.copyOf(rows), more, index.truncated(), display.notice());
    }

    /**
     * Reads the definitions of the first {@value #SEARCH_DEFINITION_READS} jobs among {@code matches}, one after the
     * other in one gate slot. The first failure (or a refused slot) ends the reads: that job gets
     * {@link RunAbility#UNREADABLE_TEXT}, the later ones are left out (the caller marks them as not checked).
     */
    private Map<JobName, RunAbility> searchAbilities(PolicySnapshot snapshot, List<IndexedJob> matches) {
        List<JobName> jobs = matches.stream().filter(i -> !i.kind().isContainer()).map(IndexedJob::fullName)
                .limit(SEARCH_DEFINITION_READS).toList();
        Map<JobName, RunAbility> abilities = new java.util.HashMap<>();
        if (jobs.isEmpty()) {
            return abilities;
        }
        try {
            read(snapshot, c -> {
                for (JobName job : jobs) {
                    try {
                        abilities.put(job, RunAbility.of(port.definition(c, job)));
                    } catch (GatewayException e) {
                        abilities.put(job, RunAbility.unchecked(RunAbility.UNREADABLE_TEXT));
                        return null;
                    }
                }
                return null;
            });
        } catch (GatewayException e) {
            // no slot: every job stays unchecked; the search itself still answers from the index
            for (JobName job : jobs) {
                abilities.putIfAbsent(job, RunAbility.unchecked(RunAbility.UNREADABLE_TEXT));
            }
        }
        return abilities;
    }

    // ================================================================================================ Job display

    /**
     * The Job display settings of one folder level, or the search matches when {@code query} is not blank.
     *
     * @throws BatchStoreUnavailableException when the settings cannot be read
     */
    public DisplayTree displayTree(Optional<JobName> folder, String query) {
        DisplaySettings settings = store.displaySettings();
        PolicySnapshot snapshot = policy.get();
        JobIndex index = index(snapshot);
        String q = normalizeQuery(query);
        String needle = q.toLowerCase(Locale.ROOT);
        List<DisplayRow> rows = new ArrayList<>();
        boolean more = false;
        Set<String> known = new HashSet<>();
        for (IndexedJob item : index.items()) {
            JobName name = item.fullName();
            known.add(name.fullName());
            boolean listed = q.isEmpty() ? name.parent().equals(folder)
                    : name.fullName().toLowerCase(Locale.ROOT).contains(needle);
            if (!listed) {
                continue;
            }
            if (rows.size() >= MAX_SEARCH_RESULTS && !q.isEmpty()) {
                more = true;
                continue;
            }
            Optional<JobName> hiddenBy = name.parent().flatMap(p -> hiddenBy(settings, p));
            rows.add(new DisplayRow(item, item.kind().isContainer() ? null : AgentAccess.badge(snapshot.allowlist(), name),
                    Boolean.TRUE.equals(settings.hidden().get(name.fullName())), hiddenBy,
                    settings.homeFolder().map(name::equals).orElse(false)));
        }
        List<String> missing = new ArrayList<>();
        if (!index.truncated()) {
            for (String name : settings.hidden().keySet()) {
                if (!known.contains(name)) {
                    missing.add(name);
                }
            }
        }
        return new DisplayTree(q.isEmpty() ? folder : Optional.empty(), breadcrumbs(q.isEmpty() ? folder : Optional.empty()),
                q, List.copyOf(rows), more, settings.homeFolder(), List.copyOf(missing), index.truncated());
    }

    /**
     * Saves the "Show" state of the listed items: an unticked item is stored as hidden; a ticked one is stored as
     * shown only if it had a setting before (so the default, "shown", needs no row). {@code newHome}: empty = keep
     * the home folder, {@code ""} = the Jenkins root, otherwise a folder full name.
     *
     * @return what the save changed (items hidden or shown again, home folder before and after)
     * @throws GatewayException INVALID_ARGUMENT for an invalid name
     * @throws BatchStoreUnavailableException when the store cannot be used
     */
    public DisplayChange saveDisplay(Map<String, Boolean> shownByItem, Optional<String> newHome) {
        DisplaySettings current = store.displaySettings();
        Map<String, Boolean> hidden = new LinkedHashMap<>();
        java.util.TreeSet<String> nowHidden = new java.util.TreeSet<>();
        java.util.TreeSet<String> nowShown = new java.util.TreeSet<>();
        for (Map.Entry<String, Boolean> e : shownByItem.entrySet()) {
            String name = JobName.parse(e.getKey()).fullName();
            boolean shown = Boolean.TRUE.equals(e.getValue());
            boolean wasHidden = Boolean.TRUE.equals(current.hidden().get(name));
            if (!shown) {
                hidden.put(name, true);
                if (!wasHidden) {
                    nowHidden.add(name);
                }
            } else if (current.hidden().containsKey(name)) {
                hidden.put(name, false);
                if (wasHidden) {
                    nowShown.add(name);
                }
            }
        }
        String homeBefore = current.homeFolder().map(JobName::fullName).orElse("");
        String home = newHome.orElse(homeBefore);
        store.saveDisplay(hidden, home);
        String homeAfter = store.displaySettings().homeFolder().map(JobName::fullName).orElse("");
        return new DisplayChange(List.copyOf(nowHidden), List.copyOf(nowShown), homeBefore, homeAfter, null);
    }

    /** Removes the setting of one name (e.g. an item that no longer exists in Jenkins). */
    public boolean forgetDisplay(String fullName) {
        return store.forgetDisplay(fullName);
    }

    // ================================================================================================ coverage

    /** Per allowlist rule of the current policy, the number of Jenkins items it decides about. */
    public RuleCoverage ruleCoverage() {
        PolicySnapshot snapshot = policy.get();
        JobIndex index = index(snapshot);
        Allowlist allowlist = snapshot.allowlist();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (AllowRule r : allowlist.rules()) {
            counts.put(r.pattern(), 0);
        }
        for (IndexedJob item : index.items()) {
            allowlist.match(item.fullName()).ifPresent(r -> counts.merge(r.pattern(), 1, Integer::sum));
        }
        return new RuleCoverage(counts, index.truncated());
    }

    /**
     * The full names of every item in the Jenkins tree index (cached like the search), for showing what a proposed
     * allowlist rule would decide about.
     *
     * @param names     every indexed item (jobs and folders)
     * @param truncated the Jenkins tree was larger than the index bounds (the list is incomplete)
     */
    public record ItemNames(List<JobName> names, boolean truncated) {
        public ItemNames {
            names = List.copyOf(names);
        }
    }

    /** Every item of the Jenkins tree index. */
    public ItemNames itemNames() {
        JobIndex index = index(policy.get());
        return new ItemNames(index.items().stream().map(IndexedJob::fullName).toList(), index.truncated());
    }

    // ================================================================================================ helpers

    /** Trimmed, control characters removed, at most {@value #MAX_QUERY_LENGTH} characters. */
    static String normalizeQuery(String query) {
        if (query == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        query.strip().codePoints().filter(cp -> !Character.isISOControl(cp) && Character.getType(cp) != Character.FORMAT)
                .forEach(sb::appendCodePoint);
        String s = sb.toString();
        return s.length() > MAX_QUERY_LENGTH ? s.substring(0, MAX_QUERY_LENGTH) : s;
    }

    /** The closest ancestor-or-self of {@code name} whose setting is "hidden". */
    static Optional<JobName> hiddenBy(DisplaySettings settings, JobName name) {
        if (settings.hidden().isEmpty()) {
            return Optional.empty();
        }
        for (Optional<JobName> n = Optional.of(name); n.isPresent(); n = n.get().parent()) {
            if (Boolean.TRUE.equals(settings.hidden().get(n.get().fullName()))) {
                return n;
            }
        }
        return Optional.empty();
    }

    /** Like {@link #hiddenBy}, but only the item and its ancestors below {@code folder} count. */
    static Optional<JobName> hiddenBelow(DisplaySettings settings, JobName name, Optional<JobName> folder) {
        for (Optional<JobName> n = Optional.of(name); n.isPresent() && !n.equals(folder); n = n.get().parent()) {
            if (Boolean.TRUE.equals(settings.hidden().get(n.get().fullName()))) {
                return n;
            }
        }
        return Optional.empty();
    }

    static List<Crumb> breadcrumbs(Optional<JobName> folder) {
        List<Crumb> crumbs = new ArrayList<>();
        crumbs.add(new Crumb("Jenkins", Optional.empty()));
        if (folder.isPresent()) {
            List<String> segments = folder.get().segments();
            for (int i = 1; i <= segments.size(); i++) {
                crumbs.add(new Crumb(segments.get(i - 1), Optional.of(JobName.of(segments.subList(0, i)))));
            }
        }
        return List.copyOf(crumbs);
    }

    private record Display(DisplaySettings settings, String notice) {
    }

    /** The Job display settings, or none (everything shown) with the store's message when it is unavailable. */
    private Display display() {
        try {
            return new Display(store.displaySettings(), null);
        } catch (BatchStoreUnavailableException e) {
            String message = store.unavailableMessage();
            return new Display(new DisplaySettings(Map.of(), Optional.empty()),
                    (message == null ? e.getMessage() : message) + " Job display settings are not applied.");
        }
    }

    private <T> T read(PolicySnapshot snapshot, Function<JenkinsCall, T> work) {
        JenkinsCall call = calls.apply(snapshot);
        try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(), Duration.ofSeconds(GATE_WAIT_SECONDS))) {
            return work.apply(call);
        }
    }

    private JobIndex index(PolicySnapshot snapshot) {
        JenkinsCall call = calls.apply(snapshot);
        String origin = call.endpoint().baseUrl().toString();
        long now = clockMillis.getAsLong();
        synchronized (this) {
            CachedIndex c = cached;
            if (c != null && c.revision() == snapshot.revision() && c.origin().equals(origin)
                    && now - c.fetchedAtMillis() < INDEX_TTL_SECONDS * 1000L && now >= c.fetchedAtMillis()) {
                return c.index();
            }
        }
        JobIndex index;
        try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(), Duration.ofSeconds(GATE_WAIT_SECONDS))) {
            index = port.index(call);
        }
        synchronized (this) {
            cached = new CachedIndex(snapshot.revision(), origin, now, index);
        }
        return index;
    }

    /** Drops the cached index (also on every vault lock). */
    public synchronized void clearCache() {
        cached = null;
    }

    @Override
    public void onLock() {
        clearCache();
    }
}
