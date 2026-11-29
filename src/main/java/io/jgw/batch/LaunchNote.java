package io.jgw.batch;

/**
 * What the journal record of a launch says besides the runs: the launch of an agent's draft (with the draft's
 * original source), or a rerun ({@link RerunNote}). A rerun is journaled as {@value BatchJournal#RERUN}, everything
 * else as {@value BatchJournal#LAUNCH}.
 *
 * @param draftSource the source of the launched draft (e.g. {@code agent:ci-bot}), or {@code null}
 * @param rerun       the rerun details, or {@code null}
 */
public record LaunchNote(String draftSource, RerunNote rerun) {

    /** An ordinary launch. */
    public static final LaunchNote NONE = new LaunchNote(null, null);

    /** The launch of a draft saved by {@code source}. */
    public static LaunchNote draft(String source) {
        return new LaunchNote(source, null);
    }

    /** A rerun. */
    public static LaunchNote rerun(RerunNote note) {
        return new LaunchNote(null, note);
    }
}
