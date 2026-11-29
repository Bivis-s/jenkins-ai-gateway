package io.jgw.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Owner-only permissions of the data directory, the lock file and the data files; exclusive lock. */
class DataDirectoryTest {

    @TempDir
    Path tmp;

    private static boolean posix(Path p) {
        return p.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private static void assertOwnerOnly(Path p, Set<PosixFilePermission> expectedPosix) throws IOException {
        if (posix(p)) {
            assertThat(Files.getPosixFilePermissions(p)).as(p.toString()).isEqualTo(expectedPosix);
            return;
        }
        AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class);
        if (view == null) {
            return; // neither POSIX nor ACL: nothing can be checked (best effort)
        }
        List<AclEntry> acl = view.getAcl();
        assertThat(acl).as("owner-only ACL of " + p).hasSize(1);
        assertThat(acl.getFirst().principal()).isEqualTo(view.getOwner());
    }

    @Test
    void createdDirectoryLockFileAndDataFilesAreOwnerOnly() throws IOException {
        Path dir = tmp.resolve("parent").resolve("data");
        try (DataDirectory d = new DataDirectory(dir)) {
            assertOwnerOnly(dir, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE));
            if (!posix(dir)) {
                AclFileAttributeView view = Files.getFileAttributeView(dir, AclFileAttributeView.class);
                if (view != null) {
                    assertThat(view.getAcl().getFirst().flags())
                            .contains(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
                }
            }
            Set<PosixFilePermission> rw = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            assertOwnerOnly(dir.resolve(DataDirectory.LOCK_FILE), rw);
            d.writeAtomically(DataDirectory.SETUP_CODE_FILE, "x".getBytes(StandardCharsets.US_ASCII));
            assertOwnerOnly(dir.resolve(DataDirectory.SETUP_CODE_FILE), rw);
            // the parent was created normally, not owner-only
            if (posix(dir)) {
                assertThat(Files.getPosixFilePermissions(dir.getParent())).contains(PosixFilePermission.OWNER_EXECUTE);
            }
        }
    }

    @Test
    void existingLockFileIsTightenedAndExistingDirectoryLeftAlone() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("existing"));
        Path lock = dir.resolve(DataDirectory.LOCK_FILE);
        Files.createFile(lock);
        Set<PosixFilePermission> before = posix(dir) ? Files.getPosixFilePermissions(dir) : null;
        if (posix(lock)) {
            Files.setPosixFilePermissions(lock, PosixFilePermissions.fromString("rw-r--r--"));
        }
        try (DataDirectory d = new DataDirectory(dir)) {
            assertThat(d.path()).isEqualTo(dir.toAbsolutePath().normalize());
            assertOwnerOnly(lock, EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            if (before != null) {
                assertThat(Files.getPosixFilePermissions(dir)).isEqualTo(before);
            }
        }
    }

    @Test
    void cappedReadRejectsFilesAboveTheLimitAndReadsFilesUpToIt() throws IOException {
        Path dir = tmp.resolve("cap");
        try (DataDirectory d = new DataDirectory(dir)) {
            d.writeAtomically("f", new byte[100]);
            assertThat(d.read("f", 100)).hasSize(100);
            assertThat(d.read("f", 1000)).hasSize(100);
            assertThatThrownBy(() -> d.read("f", 99)).isInstanceOf(DataDirectory.FileTooLargeException.class);
            d.writeAtomically("empty", new byte[0]);
            assertThat(d.read("empty", 0)).isEmpty();
            assertThatThrownBy(() -> d.read("missing", 10)).isInstanceOf(IOException.class)
                    .isNotInstanceOf(DataDirectory.FileTooLargeException.class);
        }
    }

    @Test
    void secondInstanceOnTheSameDirectoryIsRefused() {
        Path dir = tmp.resolve("locked");
        try (DataDirectory first = new DataDirectory(dir)) {
            assertThat(first.path()).exists();
            assertThatThrownBy(() -> new DataDirectory(dir)).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("locked by another");
        }
        new DataDirectory(dir).close(); // released on close
    }
}
