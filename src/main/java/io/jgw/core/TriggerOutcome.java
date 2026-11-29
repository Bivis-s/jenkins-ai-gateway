package io.jgw.core;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Result of {@link JenkinsPort#trigger}: what happened to one launch request. */
public sealed interface TriggerOutcome {

    /** Why a launch was skipped before any request that changes Jenkins. */
    enum SkipReason { DISABLED, NOT_FOUND, UNSUPPORTED, CONTAINER }

    /** Jenkins queued the build and returned the queue item id. */
    record Queued(long queueId, Map<String, String> sent, List<ParamDefinition> defs) implements TriggerOutcome {
        public Queued {
            sent = Map.copyOf(sent);
            defs = List.copyOf(defs);
        }
    }

    /** Jenkins accepted the request (2xx) without a usable queue item location. */
    record QueuedWithoutId(Map<String, String> sent, List<ParamDefinition> defs) implements TriggerOutcome {
        public QueuedWithoutId {
            sent = Map.copyOf(sent);
            defs = List.copyOf(defs);
        }
    }

    /** The POST may have reached Jenkins, but no answer arrived (timeout or connection loss after sending, C10). */
    record Unknown(Map<String, String> sent, List<ParamDefinition> defs) implements TriggerOutcome {
        public Unknown {
            sent = Map.copyOf(sent);
            defs = List.copyOf(defs);
        }
    }

    /** Nothing was sent: the job is disabled, unknown, has unsupported parameters or is a container. */
    record Skipped(SkipReason reason) implements TriggerOutcome {
        public Skipped {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /** Nothing was sent: the parameters failed a check against the definition or the rule's constraints. */
    record Refused(GatewayException error) implements TriggerOutcome {
        public Refused {
            Objects.requireNonNull(error, "error");
        }
    }

    /** The POST was sent and Jenkins answered with an error. */
    record Failed(GatewayException error) implements TriggerOutcome {
        public Failed {
            Objects.requireNonNull(error, "error");
        }
    }
}
