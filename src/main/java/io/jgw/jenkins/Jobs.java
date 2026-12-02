package io.jgw.jenkins;

import io.jgw.core.BuildRef;
import io.jgw.core.JobKind;
import io.jgw.core.JobName;
import tools.jackson.databind.JsonNode;

/** Shared job/build lookups for the handlers. */
final class Jobs {

    static final String JOB_NOT_FOUND = "Jenkins does not know this job.";
    static final String BUILD_NOT_FOUND = "Jenkins does not know this build of the job.";

    private Jobs() {
    }

    /**
     * Fetches the job JSON with {@code fullName} plus {@code extraTree} and verifies that Jenkins' {@code fullName}
     * equals the requested name exactly (case-sensitive). Jenkins resolves top-level item names
     * case-insensitively, so without this check {@code SECRET/x} could reach an item outside the allowlist rule
     * that matched the requested spelling. A mismatch is reported as {@code NOT_FOUND}.
     */
    static JsonNode fetchJob(JenkinsSession s, JobName job, String extraTree) {
        String tree = extraTree == null || extraTree.isEmpty() ? "fullName" : "fullName," + extraTree;
        JsonNode n = s.getJson(job.toJenkinsPath() + "/api/json" + Json.tree(tree), JOB_NOT_FOUND);
        verifyFullName(n, job);
        return n;
    }

    static void verifyFullName(JsonNode n, JobName job) {
        String fullName = Json.text(n, "fullName");
        if (fullName == null || !fullName.equals(job.fullName())) {
            throw JenkinsSession.notFound(JOB_NOT_FOUND);
        }
    }

    /** {@code /job/a/job/b/<build>} */
    static String buildPath(JobName job, BuildRef build) {
        return job.toJenkinsPath() + "/" + build.pathSegment();
    }

    /** {@code /job/a/job/b/<number>} */
    static String buildPath(JobName job, int number) {
        return job.toJenkinsPath() + "/" + number;
    }

    /**
     * Fetches the build JSON ({@code number} plus {@code extraTree}); an alias is resolved by Jenkins. 404 means
     * the build (or alias target) does not exist.
     */
    static JsonNode fetchBuild(JenkinsSession s, JobName job, BuildRef build, String extraTree) {
        String tree = extraTree == null || extraTree.isEmpty() ? "number" : "number," + extraTree;
        return s.getJson(buildPath(job, build) + "/api/json" + Json.tree(tree), BUILD_NOT_FOUND);
    }

    /** The positive build number of a build JSON, or UPSTREAM_ERROR. */
    static int number(JsonNode build) {
        Long n = Json.integer(build, "number");
        if (n == null || n < 1 || n > Integer.MAX_VALUE) {
            throw UpstreamException.of(UpstreamException.Kind.PROTOCOL, "Jenkins returned a build without a valid number.");
        }
        return n.intValue();
    }

    /**
     * Opens the complete console log of a build ({@code consoleText}: raw text, console notes stripped, {@code \n} line
     * ends; of a running build, the text written so far). No redirect is followed; 404 is {@code NOT_FOUND}. The path
     * is built from the validated job name and the build number only. The caller closes the response.
     */
    static UpstreamResponse openConsoleText(JenkinsSession s, JobName job, int number) {
        return s.openOk(buildPath(job, number) + "/consoleText", "text/plain", BUILD_NOT_FOUND);
    }

    /**
     * Whether Jenkins still writes the log of a build ({@code X-More-Data: true} on {@code HEAD .../logText/progressiveText},
     * integration/jenkins/API-NOTES.md). Asked before {@code consoleText} is opened, so a build that finishes in between
     * counts as running (decision D12: its end is held back, which is safe). The path is built from the validated job
     * name and the build number only; 404 is {@code NOT_FOUND}.
     */
    static boolean logStillWritten(JenkinsSession s, JobName job, int number) {
        return LogsGetHandler.logState(s, buildPath(job, number) + "/logText/progressiveText").live();
    }

    /** Verifies the job (fullName) and resolves the build reference to a number in two requests. */
    static ResolvedBuild resolve(JenkinsSession s, JobName job, BuildRef build, String extraBuildTree) {
        JsonNode jobJson = fetchJob(s, job, null);
        JsonNode b = fetchBuild(s, job, build, extraBuildTree);
        return new ResolvedBuild(jobJson, b, number(b));
    }

    record ResolvedBuild(JsonNode job, JsonNode build, int number) {
    }

    /** Maps a Jenkins item {@code _class} to the catalog type. */
    static String itemType(String clazz) {
        if (clazz == null) {
            return "other";
        }
        return switch (clazz) {
            case "com.cloudbees.hudson.plugins.folder.Folder",
                 "jenkins.branch.OrganizationFolder" -> "folder";
            case "org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject" -> "multibranch";
            case "org.jenkinsci.plugins.workflow.job.WorkflowJob" -> "pipeline";
            case "hudson.model.FreeStyleProject" -> "freestyle";
            default -> "other";
        };
    }

    /** {@code true} for items that contain other items (folders, multibranch projects, organization folders). */
    static boolean isContainer(String clazz) {
        String t = itemType(clazz);
        return t.equals("folder") || t.equals("multibranch")
                || (clazz != null && (clazz.endsWith("Folder") || clazz.contains("MultiBranch")));
    }

    /**
     * Tree fragment that makes Jenkins include a {@code jobs} property for every item group (folders, multibranch
     * projects, organization folders, any plugin container), with at most one child to keep the answer small.
     */
    static final String CONTAINER_PROBE_TREE = "jobs[name]{0,1}";

    /**
     * Structural container check on an item JSON fetched with {@link #CONTAINER_PROBE_TREE}: the item has a
     * {@code jobs} property (even an empty one), or its class is a known container class. Containers are never
     * triggerable or stoppable (their "build" would mean re-indexing), whatever their class name says.
     */
    static boolean isContainer(JsonNode item) {
        return (item != null && item.has("jobs")) || isContainer(Json.text(item, "_class"));
    }

    /**
     * The {@link JobKind} of an item JSON that was fetched with its {@code _class} and a {@code jobs} probe: a
     * multibranch project stays {@link JobKind#MULTIBRANCH}; any other container (folder, organization folder, plugin
     * item group) is a {@link JobKind#FOLDER}, whatever its class name says.
     */
    static JobKind kind(JsonNode item) {
        String type = itemType(Json.text(item, "_class"));
        if (type.equals("multibranch")) {
            return JobKind.MULTIBRANCH;
        }
        if (isContainer(item)) {
            return JobKind.FOLDER;
        }
        return switch (type) {
            case "pipeline" -> JobKind.PIPELINE;
            case "freestyle" -> JobKind.FREESTYLE;
            default -> JobKind.OTHER;
        };
    }

    /** Build result: one of the Jenkins result names or {@code null} while running/unknown. */
    static String result(JsonNode build) {
        String r = Json.text(build, "result");
        if (r == null) {
            return null;
        }
        return switch (r) {
            case "SUCCESS", "UNSTABLE", "FAILURE", "ABORTED", "NOT_BUILT" -> r;
            default -> null;
        };
    }
}
