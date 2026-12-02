package io.jgw.core;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Port: Jenkins as the admin UI and the batch services use it, outside the agent operation handlers. Implemented by
 * {@code jenkins} with the same client and the same rules as the handlers (AGENTS.md §2 invariants 5-9): request paths
 * are built only from {@link JobName#toJenkinsPath()}, numbers and ids; every job lookup checks that Jenkins'
 * {@code fullName} is exactly the requested name (decision B3); no redirect is followed except the artifact rule;
 * every text and JSON body is scanned with {@link JenkinsCall#leakDetector()} (a hit fails with
 * {@link GatewayException#secretInResponse()}); JSON is bounded (16 MiB); the call's deadline and cancellation are
 * honoured. Failures are {@link GatewayException}s with safe messages (never the URL, credentials or bodies).
 * Console logs are scanned while they are read ({@link LogStream.SecretFound}); artifact content is binary and not
 * scanned (decision D4).
 */
public interface JenkinsPort {

    /**
     * One folder level (at most 2000 items): the root when {@code folder} is empty. Children whose {@code fullName}
     * does not match the folder they were listed in, or that the gateway cannot address, are left out.
     *
     * @throws GatewayException {@link ErrorCode#NOT_FOUND} for an unknown folder; {@link ErrorCode#INVALID_ARGUMENT}
     *                          (field {@code folder}) when the item is not a folder
     */
    List<JobItem> children(JenkinsCall c, Optional<JobName> folder);

    /** The whole tree in one bounded request (8 levels, 5000 items per level, 20 000 items in total). */
    JobIndex index(JenkinsCall c);

    /** The definition of one item; empty if Jenkins does not know it. */
    Optional<JobDefinition> definition(JenkinsCall c, JobName job);

    /**
     * Launches one build: fetches the definition ({@code fullName} verified), skips without any POST a job that is
     * unknown, disabled, a container, or (in {@link TriggerParameters.Mode#ALL_SUPPORTED}) has parameters that keep it
     * out of batches; checks the values with {@link TriggerParameters#check} ({@link TriggerOutcome.Refused}, no
     * POST); then sends exactly one POST, never retried (invariant 7). Every failure after the POST may have been sent
     * is an outcome, never an exception: {@link TriggerOutcome.Unknown} when no answer arrived (decision C10),
     * {@link TriggerOutcome.Failed} when Jenkins answered with an error.
     *
     * @throws GatewayException for failures before any POST (definition unreadable, vault locked)
     */
    TriggerOutcome trigger(JenkinsCall c, JobName job, Map<String, String> values,
                           Map<String, List<String>> constraintsOrNull, TriggerParameters.Mode mode, String fieldPrefix);

    /**
     * State of a queue item obtained from the gateway's own trigger: waiting (with Jenkins' reason), started (with the
     * build number), cancelled, {@link QueueItemState.State#LEFT} when it has left the queue but Jenkins reports no
     * build number yet, or {@link QueueItemState.State#GONE} when Jenkins no longer knows it (it forgets left items
     * after a few minutes). The item's job comes from its {@code task.url}.
     */
    QueueItemState queueItem(JenkinsCall c, long queueId);

    /** The build that a queue item became, found among the last 100 builds of the job; empty if none matches. */
    OptionalInt buildByQueueId(JenkinsCall c, JobName job, long queueId);

    /** State of one build; empty if Jenkins does not know the job or the build. */
    Optional<BuildInfo> build(JenkinsCall c, JobName job, int number);

    /** Pipeline stages of a build; empty when the build is not a pipeline (no stage API) or unknown. */
    Optional<List<StageInfo>> stages(JenkinsCall c, JobName job, int number);

    /**
     * Per stage name, the durations of that stage in the last {@code completedRuns} completed builds of the job
     * (SUCCESS, UNSTABLE or FAILED); empty when the job has no stage API.
     */
    Map<String, List<Long>> recentStageDurations(JenkinsCall c, JobName job, int completedRuns);

    /**
     * Cancels a waiting queue item: reads the item first and sends the one cancel POST (never retried) only when it
     * still waits and its {@code task.url} is {@code expectedJob}; otherwise nothing is sent
     * ({@link MutationOutcome#ALREADY_LEFT_QUEUE}, also for a {@link QueueItemState.State#LEFT} item;
     * {@link MutationOutcome#JOB_MISMATCH}). A 404, 422 or 500 answer to the POST also gives
     * {@link MutationOutcome#ALREADY_LEFT_QUEUE} (normally the item left the queue in between); any other failure
     * throws. Callers pass only queue ids that the gateway's own trigger returned.
     */
    MutationOutcome cancelQueueItem(JenkinsCall c, long queueId, JobName expectedJob);

    /**
     * Stops a running build with one POST, never retried; {@link MutationOutcome#NOT_RUNNING} without any POST when
     * the build is not running (decision C12).
     */
    MutationOutcome stopBuild(JenkinsCall c, JobName job, int number);

    /**
     * Relative paths of the archived artifacts of a build, in Jenkins' order (at most 10 000; paths longer than 1024
     * characters are left out); empty if Jenkins does not know the job or the build.
     */
    Optional<List<String>> artifacts(JenkinsCall c, JobName job, int number);

    /**
     * Opens one artifact. {@code relativePath} must be exactly one of {@link #artifacts} of the same build: the
     * implementation reads the list again and refuses any other path ({@link ErrorCode#NOT_FOUND}) without requesting
     * it. Redirects are followed only within the configured origin and below the build's {@code /artifact/} path
     * (invariant 6). The content is not scanned for secrets.
     *
     * @throws GatewayException {@link ErrorCode#NOT_FOUND} when the job, build or artifact is not (or no longer) in
     *                          Jenkins; {@link ErrorCode#UNSUPPORTED_OBJECT} for a path the gateway cannot address
     */
    ArtifactStream openArtifact(JenkinsCall c, JobName job, int number, String relativePath);

    /**
     * Opens the whole console log of a build ({@code consoleText}, no redirects; of a running build, the log written
     * so far). The body is scanned for secrets while it is read ({@link LogStream.SecretFound}). Before the log is
     * opened, Jenkins is asked whether it still writes it ({@link LogStream#live()}, decision D12).
     *
     * @throws GatewayException {@link ErrorCode#NOT_FOUND} when the job or build is not (or no longer) in Jenkins
     */
    LogStream openConsole(JenkinsCall c, JobName job, int number);

    /**
     * The log of one pipeline stage of a build, cut to {@code maxBytes} (the end is kept); {@code nodeId} must be one of
     * the build's stages (same selection and assembly as {@code stages.log}).
     */
    StageLog stageLog(JenkinsCall c, JobName job, int number, String nodeId, int maxBytes);
}
