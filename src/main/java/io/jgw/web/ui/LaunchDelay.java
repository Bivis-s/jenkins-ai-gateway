package io.jgw.web.ui;

import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.DelayDefaults;
import io.jgw.batch.LaunchPlan;
import io.jgw.batch.NewBatch;
import io.jgw.core.GatewayException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Pattern;

/**
 * The "Delay between runs" control of the launch form and of the rerun confirmation (template fragment
 * {@code fragments/launch-delay}): a checkbox ({@value #CHECKBOX}, value {@code true}) and a number
 * of seconds ({@value #FIELD}). The server decides: unticked means no delay whatever the field holds; ticked needs a
 * whole number from {@link NewBatch#MIN_DELAY_SECONDS} to {@link NewBatch#MAX_DELAY_SECONDS} ({@link #chosen()}).
 *
 * <p>A form opens ({@link #initial}) ticked with the agent's value for a draft that carries one, else ticked with the
 * default delay when it has at least {@link DelayDefaults#thresholdRuns()} runs, else unticked with the default delay in
 * the field. A rerun (also one without changes) or a template launch inherits no delay. A posted form is shown again
 * with what was posted ({@link #posted}).
 *
 * @param on       the checkbox is ticked
 * @param field    the text of the seconds field (as posted, possibly not a number), or {@code null} when the form
 *                 carried none (a disabled field is not posted)
 * @param defaults the defaults of Settings, Batches (shown in the help)
 */
public record LaunchDelay(boolean on, String field, DelayDefaults defaults) {

    static final String CHECKBOX = "delay";
    static final String FIELD = "delaySeconds";
    /** At most four digits: anything longer is out of range anyway and never parsed. */
    private static final Pattern WHOLE = Pattern.compile("[0-9]{1,4}");

    /** The delay defaults of Settings, Batches; the built-in ones while the batch store is unavailable. */
    static DelayDefaults defaults(BatchStore store) {
        try {
            return store.delayDefaults();
        } catch (BatchStoreUnavailableException e) {
            return DelayDefaults.DEFAULT;
        }
    }

    /** The state a form opens with; {@code requested} is the delay stored with a draft ({@code null}: none). */
    static LaunchDelay initial(int runs, DelayDefaults defaults, Integer requested) {
        if (requested != null) {
            return new LaunchDelay(true, Integer.toString(requested), defaults);
        }
        return new LaunchDelay(runs >= defaults.thresholdRuns(), Integer.toString(defaults.delaySeconds()), defaults);
    }

    /** The posted state. */
    static LaunchDelay posted(HttpServletRequest request, DelayDefaults defaults) {
        String[] boxes = request.getParameterValues(CHECKBOX);
        boolean on = false;
        if (boxes != null) {
            for (String b : boxes) {
                on |= "true".equals(b);
            }
        }
        String raw = request.getParameter(FIELD);
        return new LaunchDelay(on, raw, defaults);
    }

    /** The text the seconds field shows: as posted, or the default delay when none was posted. */
    public String shown() {
        return field != null ? field : Integer.toString(defaults.delaySeconds());
    }

    /**
     * The delay to launch with: {@code null} when unticked.
     *
     * @throws GatewayException INVALID_ARGUMENT (field {@value #FIELD}) when ticked and the field is empty, not a whole
     *                          number, or out of range
     */
    Integer chosen() {
        if (!on) {
            return null;
        }
        String s = field == null ? "" : field.strip();
        if (!WHOLE.matcher(s).matches()) {
            throw invalid();
        }
        int seconds = Integer.parseInt(s);
        try {
            LaunchPlan.checkDelay(seconds);
        } catch (GatewayException e) {
            throw invalid();
        }
        return seconds;
    }

    private static GatewayException invalid() {
        return GatewayException.invalidArgument(FIELD, "Enter a whole number of seconds from "
                + NewBatch.MIN_DELAY_SECONDS + " to " + NewBatch.MAX_DELAY_SECONDS
                + " for the delay between runs, or untick it.");
    }
}
