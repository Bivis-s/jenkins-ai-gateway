package io.jgw.batch;

import io.jgw.core.ConcurrencyGate;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JenkinsCall;
import io.jgw.core.JenkinsPort;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import io.jgw.core.PolicySnapshot;
import io.jgw.core.TriggerParameters;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The cart of the admin UI: jobs collected for one batch launch, stored server-side in {@code batches.db}, at most
 * {@code maxBatchRuns} entries. Adding checks the job's current definition: unknown jobs, folders and jobs with
 * parameters the gateway cannot send are refused; a disabled job may be added (its run will be skipped).
 */
@Component
public class CartService {

    static final int GATE_WAIT_SECONDS = 10;

    private final BatchStore store;
    private final JenkinsPort port;
    private final Supplier<PolicySnapshot> snapshots;
    private final Function<PolicySnapshot, JenkinsCall> calls;
    private final Supplier<ConcurrencyGate> gate;

    @Autowired
    public CartService(BatchStore store, JenkinsPort port, JenkinsCalls calls, ObjectProvider<ConcurrencyGate> gate) {
        this(store, port, calls::snapshot, calls::forUi, () -> {
            ConcurrencyGate g = gate.getIfAvailable();
            if (g == null) {
                throw new IllegalStateException("no concurrency gate");
            }
            return g;
        });
    }

    CartService(BatchStore store, JenkinsPort port, Supplier<PolicySnapshot> snapshots,
                Function<PolicySnapshot, JenkinsCall> calls, Supplier<ConcurrencyGate> gate) {
        this.store = store;
        this.port = port;
        this.snapshots = snapshots;
        this.calls = calls;
        this.gate = gate;
    }

    /** The cart: entries in order and the limit. */
    public record Cart(List<JobName> jobs, int max) {
        public Cart {
            jobs = List.copyOf(jobs);
        }

        public int count() {
            return jobs.size();
        }

        public boolean full() {
            return jobs.size() >= max;
        }

        /** "Launch batch (3)". */
        public String launchLabel() {
            return "Launch batch (" + jobs.size() + ")";
        }
    }

    /**
     * The cart.
     *
     * @throws BatchStoreUnavailableException when the store is unavailable
     * @throws GatewayException               {@code VAULT_LOCKED}
     */
    public Cart cart() {
        return new Cart(store.cart(), snapshots.get().limits().maxBatchRuns());
    }

    /**
     * Adds a job after checking its definition.
     *
     * @throws GatewayException {@code LIMIT_EXCEEDED} when the cart is full; {@code NOT_FOUND} for an unknown job;
     *                          {@code UNSUPPORTED_OBJECT} for a folder or a job with parameters the gateway cannot
     *                          send; Jenkins errors
     */
    public void add(JobName job) {
        PolicySnapshot snapshot = snapshots.get();
        int max = snapshot.limits().maxBatchRuns();
        if (store.cart().size() >= max) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(max), "job", null);
        }
        Optional<JobDefinition> def;
        try (ConcurrencyGate.Slot _ = gate.get().acquire(false, snapshot.limits(), Duration.ofSeconds(GATE_WAIT_SECONDS))) {
            def = port.definition(calls.apply(snapshot), job);
        }
        requireAddable(def);
        if (!store.addToCart(job, max)) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(max), "job", null);
        }
    }

    /**
     * The checks for adding a job to a batch or a template: Jenkins knows it, it is not a folder, and it has no
     * parameters the gateway cannot send (a disabled job passes: its run will be skipped).
     *
     * @param def the job's current definition, empty when Jenkins does not know it
     * @throws GatewayException {@code NOT_FOUND} or {@code UNSUPPORTED_OBJECT} (field {@code job})
     */
    static void requireAddable(Optional<JobDefinition> def) {
        if (def.isEmpty()) {
            throw new GatewayException(ErrorCode.NOT_FOUND, "Jenkins does not know this job.", "job", null);
        }
        if (def.get().kind().isContainer()) {
            throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT,
                    "A folder or multibranch project cannot be added to a batch.", "job", null);
        }
        if (!TriggerParameters.batchBlockers(def.get().params()).isEmpty()) {
            throw new GatewayException(ErrorCode.UNSUPPORTED_OBJECT, RunAbility.blockedText(def.get().params()), "job",
                    null);
        }
    }

    /** Removes the entry at a 1-based position; {@code false} if there is none. */
    public boolean remove(int position) {
        return store.removeFromCart(position);
    }

    /**
     * Duplicates the entry at a 1-based position; {@code false} if there is none.
     *
     * @throws GatewayException {@code LIMIT_EXCEEDED} when the cart is full
     */
    public boolean duplicate(int position) {
        int max = snapshots.get().limits().maxBatchRuns();
        List<JobName> cart = store.cart();
        if (position >= 1 && position <= cart.size() && cart.size() >= max) {
            throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(max), "position", null);
        }
        return store.duplicateInCart(position, max);
    }

    /** Empties the cart. */
    public void clear() {
        store.clearCart();
    }

    /**
     * Empties the cart if it still holds exactly these jobs (after a launch from the cart, or after a template was saved
     * from it); a cart changed meanwhile, for example in another tab, is kept. {@code true} when it was emptied.
     */
    public boolean clearIfUnchanged(List<JobName> used) {
        if (!used.isEmpty() && store.cart().equals(used)) {
            store.clearCart();
            return true;
        }
        return false;
    }
}
