package io.jgw.vault;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Startup warning for a data directory inside the working directory (decision E15). */
class DataDirectoryLocationTest {

    @TempDir
    Path tmp;

    @Test
    void dataDirectoryInsideTheWorkingDirectoryWarns() {
        Path checkout = tmp.resolve("checkout");
        assertThat(DataDirectoryLocation.workspaceWarning(checkout.resolve("data"), checkout))
                .hasValueSatisfying(w -> assertThat(w).startsWith("WARNING").contains("GATEWAY_DATA_DIR")
                        .contains(checkout.resolve("data").toAbsolutePath().normalize().toString()));
        assertThat(DataDirectoryLocation.workspaceWarning(checkout.resolve("build/test-data/x"), checkout)).isPresent();
        // relative paths are resolved against the process working directory
        assertThat(DataDirectoryLocation.workspaceWarning(Path.of("data"), Path.of(""))).isPresent();
        assertThat(DataDirectoryLocation.workspaceWarning(Path.of("./data/../data"), Path.of(""))).isPresent();
        // the working directory itself counts as inside
        assertThat(DataDirectoryLocation.workspaceWarning(checkout, checkout)).isPresent();
    }

    @Test
    void dataDirectoryOutsideTheWorkingDirectoryDoesNotWarn() {
        Path checkout = tmp.resolve("checkout");
        assertThat(DataDirectoryLocation.workspaceWarning(tmp.resolve("jenkins-gateway-dev-data"), checkout)).isEmpty();
        assertThat(DataDirectoryLocation.workspaceWarning(Path.of("../jenkins-gateway-dev-data"), Path.of(""))).isEmpty();
        // a sibling whose name merely starts with the checkout's name is outside
        assertThat(DataDirectoryLocation.workspaceWarning(tmp.resolve("checkout-data"), checkout)).isEmpty();
        assertThat(DataDirectoryLocation.workspaceWarning(checkout.resolve("../elsewhere"), checkout)).isEmpty();
    }

    @Test
    void containerLayoutDoesNotWarn() {
        Path root = tmp.getRoot();
        // image: WORKDIR /opt/jenkins-gateway, GATEWAY_DATA_DIR=/data
        assertThat(DataDirectoryLocation.workspaceWarning(root.resolve("data"), root.resolve("opt/jenkins-gateway")))
                .isEmpty();
        // a working directory that is a file system root says nothing about a checkout
        assertThat(DataDirectoryLocation.workspaceWarning(root.resolve("data"), root)).isEmpty();
    }
}
