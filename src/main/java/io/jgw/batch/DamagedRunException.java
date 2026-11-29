package io.jgw.batch;

/**
 * The stored data of a run failed the integrity check (its encrypted values do not authenticate for its batch,
 * position and job, or a stored column is invalid). Such a run is never sent, tracked, cancelled, stopped or rerun (no
 * request names its stored job), and its batch is invisible to the agent.
 */
public class DamagedRunException extends RuntimeException {

    public static final String MESSAGE = "Stored data of this run failed the integrity check.";
    /**
     * The reason shown for a damaged run (and stored for a followed run found damaged). The damaged data cannot tell
     * whether the run was sent, so the text claims neither.
     */
    public static final String DAMAGED_REASON = MESSAGE + " The gateway sends no request for it and cannot tell whether "
            + "Jenkins has a build of it.";

    private final long batch;
    private final int position;

    public DamagedRunException(long batch, int position) {
        super(MESSAGE);
        this.batch = batch;
        this.position = position;
    }

    public long batch() {
        return batch;
    }

    public int position() {
        return position;
    }
}
