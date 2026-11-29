package io.jgw.core;

/** Kind of a Jenkins item. Organization folders are reported as {@link #FOLDER}. */
public enum JobKind {
    FOLDER, MULTIBRANCH, PIPELINE, FREESTYLE, OTHER;

    /** Folders and multibranch projects contain other items and are never launched themselves. */
    public boolean isContainer() {
        return this == FOLDER || this == MULTIBRANCH;
    }
}
