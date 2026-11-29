package io.jgw.batch;

import java.util.List;

/**
 * What one save of the job display settings changed, for its journal record.
 *
 * @param hidden     items hidden by this save (sorted)
 * @param shown      items shown again by this save (sorted)
 * @param homeBefore home folder before the save ({@code ""} = the Jenkins root)
 * @param homeAfter  home folder after the save
 * @param removed    the item whose setting was removed (Remove of a missing entry), or {@code null}
 */
public record DisplayChange(List<String> hidden, List<String> shown, String homeBefore, String homeAfter,
                            String removed) {

    public DisplayChange {
        hidden = List.copyOf(hidden);
        shown = List.copyOf(shown);
        homeBefore = homeBefore == null ? "" : homeBefore;
        homeAfter = homeAfter == null ? "" : homeAfter;
    }

    /** The removal of the setting of {@code name}. */
    public static DisplayChange removal(String name) {
        return new DisplayChange(List.of(), List.of(), "", "", name);
    }

    public boolean homeChanged() {
        return !homeBefore.equals(homeAfter);
    }

    /** A short, non-secret summary for the journal's subject column. */
    public String summary() {
        if (removed != null) {
            return "removed the setting of " + removed;
        }
        String s = hidden.size() + " hidden, " + shown.size() + " shown";
        return homeChanged() ? s + ", home: " + (homeAfter.isEmpty() ? "(root)" : homeAfter) : s;
    }
}
