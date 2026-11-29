package io.jgw.vault;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Startup check of where the data directory is (docs/development.md: the data directory and the checkout must be outside
 * the consuming agent's workspace). A data directory inside the process working directory - typically
 * {@code ./data} of a {@code bootRun} or IDE run inside the checkout - only produces a prominent warning: tests and
 * IDE runs legitimately use {@code build/test-data}, and the gateway cannot know where the agent's workspace is.
 * The container layout ({@code /data}, working directory {@code /opt/jenkins-gateway}) never warns.
 */
final class DataDirectoryLocation {

    private DataDirectoryLocation() {
    }

    /** The warning to log, if {@code dataDir} lies inside {@code workingDir} (both resolved to absolute paths). */
    static Optional<String> workspaceWarning(Path dataDir, Path workingDir) {
        Path data = dataDir.toAbsolutePath().normalize();
        Path cwd = workingDir.toAbsolutePath().normalize();
        if (cwd.getParent() == null) {
            return Optional.empty(); // working directory is a file system root: says nothing about a checkout
        }
        if (!data.startsWith(cwd)) {
            return Optional.empty();
        }
        return Optional.of("WARNING: the data directory " + data + " (vault, journal) is inside the working "
                + "directory " + cwd + ", probably a checkout. If a coding agent can read or write this directory "
                + "tree, it can copy the encrypted vault for offline guessing of the master password or tamper with "
                + "the gateway. Keep the data directory and the checkout outside every agent workspace, e.g. "
                + "GATEWAY_DATA_DIR=../jenkins-gateway-dev-data (see docs/development.md).");
    }
}
