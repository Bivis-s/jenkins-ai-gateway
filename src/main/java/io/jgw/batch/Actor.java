package io.jgw.batch;

import io.jgw.core.AgentPrincipal;
import io.jgw.core.Allowlist;
import io.jgw.core.HourlyBudget;
import io.jgw.core.JournalNotes;
import io.jgw.core.MutationTracker;
import java.util.Objects;

/**
 * Who starts batch work. The admin UI is not limited by the agent policy (allowlist, operation switches, budgets); an
 * agent is limited by all of them, evaluated with the policy snapshot of its request.
 */
public sealed interface Actor {

    /** The journal and batch source text of this actor. */
    String source();

    /**
     * An agent calling a batch operation of the API.
     *
     * @param principal the agent token
     * @param requestId the API request id
     * @param allowlist allowlist of the request's policy snapshot
     * @param hourly    the hourly trigger/stop budget
     * @param notes     facts for the one journal record of the API call
     * @param mutations marked when a request that changes Jenkins was (or may have been) sent
     */
    record Agent(AgentPrincipal principal, String requestId, Allowlist allowlist, HourlyBudget hourly,
                 JournalNotes notes, MutationTracker mutations) implements Actor {
        public Agent {
            Objects.requireNonNull(principal, "principal");
            Objects.requireNonNull(allowlist, "allowlist");
            Objects.requireNonNull(hourly, "hourly");
            Objects.requireNonNull(notes, "notes");
            Objects.requireNonNull(mutations, "mutations");
        }

        @Override
        public String source() {
            return BatchStore.AGENT_SOURCE_PREFIX + principal.name();
        }

        /** The token id stored with the agent's batches (for the per-token draft limit). */
        public String tokenId() {
            return principal.tokenId();
        }
    }

    /** The administrator in the admin UI, with how the action was confirmed. */
    record Ui(Confirmation confirmedBy) implements Actor {
        public Ui {
            Objects.requireNonNull(confirmedBy, "confirmedBy");
        }

        @Override
        public String source() {
            return BatchStore.UI_SOURCE;
        }
    }
}
