package io.jgw.batch;

import io.jgw.core.GatewayException;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import io.jgw.core.ParamDefinition;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * A batch to launch: its name and runs in position order, with the values resolved from the form and the definition
 * snapshot each run was checked against.
 *
 * @param name         batch name; blank for the default name ({@link BatchNames#defaultName})
 * @param runs         1..{@code maxBatchRuns} runs
 * @param rerunOf      source batch of a rerun, or {@code null}
 * @param rerunKind    kind of rerun, or {@code null}
 * @param templateId   template id, or {@code null}
 * @param templateName template name, or {@code null}
 * @param delaySeconds the delay between runs in whole seconds ({@link NewBatch#MIN_DELAY_SECONDS} to
 *                     {@link NewBatch#MAX_DELAY_SECONDS}), or {@code null} for none. With a delay the whole batch is
 *                     sent as one chain in position order ({@link BatchLauncher}); for a draft launch the plan's value
 *                     replaces the delay stored with the draft
 */
public record LaunchPlan(String name, List<Run> runs, Long rerunOf, RerunKind rerunKind, Long templateId,
                         String templateName, Integer delaySeconds) {

    /** @throws GatewayException INVALID_ARGUMENT (field {@code delaySeconds}) for a delay out of range */
    public LaunchPlan {
        runs = List.copyOf(runs);
        checkDelay(delaySeconds);
    }

    /**
     * Checks a delay between runs as the plan does.
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@code delaySeconds}) for a delay out of range
     */
    public static void checkDelay(Integer delaySeconds) {
        if (delaySeconds != null && (delaySeconds < NewBatch.MIN_DELAY_SECONDS
                || delaySeconds > NewBatch.MAX_DELAY_SECONDS)) {
            throw GatewayException.invalidArgument("delaySeconds", "The delay between runs is "
                    + NewBatch.MIN_DELAY_SECONDS + " to " + NewBatch.MAX_DELAY_SECONDS + " seconds.");
        }
    }

    /** A plan without a delay between its runs. */
    public LaunchPlan(String name, List<Run> runs, Long rerunOf, RerunKind rerunKind, Long templateId,
                      String templateName) {
        this(name, runs, rerunOf, rerunKind, templateId, templateName, null);
    }

    /** A plan without rerun or template links and without a delay. */
    public static LaunchPlan of(String name, List<Run> runs) {
        return new LaunchPlan(name, runs, null, null, null, null, null);
    }

    /**
     * This plan with another delay between its runs ({@code null} for none).
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@code delaySeconds}) for a delay out of range
     */
    public LaunchPlan withDelay(Integer seconds) {
        return new LaunchPlan(name, runs, rerunOf, rerunKind, templateId, templateName, seconds);
    }

    /**
     * One run.
     *
     * @param job               the job
     * @param kind              job kind, or {@code null} when Jenkins does not know the job
     * @param values            every value to send (empty for a run that will be skipped)
     * @param definitions       the parameter definitions the values were built from (empty when unknown)
     * @param constraintsOrNull parameter constraints of the agent's allowlist rule; {@code null} for the admin UI
     */
    public record Run(JobName job, JobKind kind, Map<String, String> values, List<ParamDefinition> definitions,
                      Map<String, List<String>> constraintsOrNull) {

        public Run {
            Objects.requireNonNull(job, "job");
            values = values == null ? Map.of() : Map.copyOf(values);
            definitions = definitions == null ? List.of() : List.copyOf(definitions);
        }

        @Override
        public String toString() {
            return "Run[" + job + ", " + values.size() + " values]";
        }
    }
}
