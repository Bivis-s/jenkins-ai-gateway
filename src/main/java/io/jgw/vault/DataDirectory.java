package io.jgw.vault;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The data directory: exclusive process lock ({@code .lock}), the vault file, the init marker and the
 * setup-code file. All writes are atomic (temp file + fsync + atomic rename, plain rename where atomic is
 * unsupported) and owner-only (POSIX 600; owner-only ACL on Windows, best effort). The {@code .lock} file is
 * owner-only as well, and a data directory created by the gateway is owner-only (POSIX 700; on Windows an
 * owner-only ACL inherited by new files, best effort). An existing directory's permissions are left unchanged.
 */
final class DataDirectory implements AutoCloseable {

    static final String VAULT_FILE = "vault.bin";
    static final String MARKER_FILE = "vault.initialized";
    static final String SETUP_CODE_FILE = "setup-code";
    static final String LOCK_FILE = ".lock";

    private static final Logger log = LoggerFactory.getLogger(DataDirectory.class);

    private final Path dir;
    private final FileChannel lockChannel;
    private final FileLock lock;

    /**
     * Creates the directory if needed and takes the exclusive lock.
     *
     * @throws IllegalStateException if another process (or another vault instance in this JVM) holds it
     */
    DataDirectory(Path dir) {
        this.dir = dir.toAbsolutePath().normalize();
        try {
            createOwnerOnlyDirectory(this.dir);
            lockChannel = openLockFile(this.dir.resolve(LOCK_FILE));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open the data directory " + this.dir, e);
        }
        FileLock l;
        try {
            l = lockChannel.tryLock();
        } catch (OverlappingFileLockException e) {
            l = null;
        } catch (IOException e) {
            closeQuietly();
            throw new UncheckedIOException("Cannot lock the data directory " + this.dir, e);
        }
        if (l == null) {
            closeQuietly();
            throw new IllegalStateException("The data directory " + this.dir
                    + " is locked by another Jenkins AI Gateway process (only one instance per data volume).");
        }
        lock = l;
    }

    Path path() {
        return dir;
    }

    private static boolean posix(Path p) {
        return p.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    /** Creates {@code dir} (and missing parents) if needed; only the data directory itself is made owner-only. */
    private static void createOwnerOnlyDirectory(Path dir) throws IOException {
        if (Files.isDirectory(dir)) {
            return;
        }
        Path parent = dir.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            if (posix(dir)) {
                Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)));
            } else {
                Files.createDirectory(dir);
                restrictAcl(dir, true);
            }
        } catch (FileAlreadyExistsException e) {
            if (!Files.isDirectory(dir)) {
                throw e;
            }
        }
    }

    /** Opens (creating if needed) the lock file with owner-only permissions; an existing file is tightened too. */
    private static FileChannel openLockFile(Path lockFile) throws IOException {
        Set<OpenOption> opts = Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (posix(lockFile)) {
            Set<PosixFilePermission> ownerOnly = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
            FileChannel ch = FileChannel.open(lockFile, opts, PosixFilePermissions.asFileAttribute(ownerOnly));
            try {
                if (!Files.getPosixFilePermissions(lockFile).equals(ownerOnly)) {
                    Files.setPosixFilePermissions(lockFile, ownerOnly); // an existing file with wider permissions
                }
            } catch (IOException | RuntimeException e) {
                log.debug("Could not restrict the permissions of the lock file", e);
            }
            return ch;
        }
        FileChannel ch = FileChannel.open(lockFile, opts);
        restrictAcl(lockFile, false);
        return ch;
    }

    Path resolve(String name) {
        return dir.resolve(name);
    }

    boolean exists(String name) {
        return Files.exists(dir.resolve(name));
    }

    /** The file is larger than the caller's cap; nothing beyond the cap was allocated. */
    static final class FileTooLargeException extends IOException {
        FileTooLargeException(String name) {
            super(name + " exceeds the size limit");
        }
    }

    /**
     * Reads {@code name}, allocating at most {@code maxBytes + 1} bytes. A file larger than {@code maxBytes} is
     * rejected with {@link FileTooLargeException} before anything is read; a file that grows while it is read
     * (files are only ever replaced atomically, so this means outside interference) fails with an
     * {@link IOException}.
     */
    byte[] read(String name, int maxBytes) throws IOException {
        try (FileChannel ch = FileChannel.open(dir.resolve(name), StandardOpenOption.READ)) {
            long size = ch.size();
            if (size > maxBytes) {
                throw new FileTooLargeException(name);
            }
            ByteBuffer buf = ByteBuffer.allocate((int) size + 1); // one spare byte detects growth
            while (buf.hasRemaining() && ch.read(buf) >= 0) {
                // keep reading
            }
            if (!buf.hasRemaining()) {
                throw new IOException(name + " changed while it was read");
            }
            byte[] out = new byte[buf.position()];
            buf.flip().get(out);
            return out;
        }
    }

    /** Atomically replaces {@code name} with {@code content}, owner-only permissions. */
    void writeAtomically(String name, byte[] content) throws IOException {
        Path target = dir.resolve(name);
        Path tmp = dir.resolve(name + ".tmp");
        Files.deleteIfExists(tmp);
        try (FileChannel ch = openOwnerOnly(tmp)) {
            ByteBuffer buf = ByteBuffer.wrap(content);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(true);
        }
        move(tmp, target);
        fsyncDirectory();
    }

    void delete(String name) throws IOException {
        Files.deleteIfExists(dir.resolve(name));
        fsyncDirectory();
    }

    void deleteQuietly(String name) {
        try {
            delete(name);
        } catch (IOException e) {
            log.warn("Could not delete {} in the data directory", name);
        }
    }

    private FileChannel openOwnerOnly(Path p) throws IOException {
        Set<OpenOption> opts = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        boolean posix = p.getFileSystem().supportedFileAttributeViews().contains("posix");
        FileChannel ch;
        if (posix) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
            ch = FileChannel.open(p, opts, attr);
        } else {
            ch = FileChannel.open(p, opts);
            restrictAcl(p, false);
        }
        return ch;
    }

    /**
     * Best effort on non-POSIX file systems: a single ACL entry granting the owner full access (for a directory,
     * inherited by the files and directories created in it).
     */
    private static void restrictAcl(Path p, boolean directory) {
        AclFileAttributeView view = Files.getFileAttributeView(p, AclFileAttributeView.class);
        if (view == null) {
            return;
        }
        try {
            UserPrincipal owner = view.getOwner();
            AclEntry.Builder builder = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) {
                builder.setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
            }
            AclEntry entry = builder.build();
            view.setAcl(List.of(entry));
        } catch (IOException | RuntimeException e) {
            log.debug("Could not restrict the ACL of a data file", e);
        }
    }

    private static void move(Path tmp, Path target) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                try {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (AccessDeniedException e) {
                last = e; // Windows: target briefly opened by a scanner/indexer
            } catch (FileSystemException e) {
                if (e.getMessage() == null || !e.getMessage().contains("used by another process")) {
                    throw e;
                }
                last = e;
            }
            try {
                Thread.sleep(20L * (attempt + 1));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        throw last;
    }

    private void fsyncDirectory() {
        try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
            ch.force(true);
        } catch (IOException | RuntimeException e) {
            // not supported on Windows; the rename itself is durable enough there
        }
    }

    @Override
    public void close() {
        try {
            if (lock != null && lock.isValid()) {
                lock.release();
            }
        } catch (IOException e) {
            // ignore
        }
        closeQuietly();
    }

    private void closeQuietly() {
        try {
            lockChannel.close();
        } catch (IOException e) {
            // ignore
        }
    }
}
