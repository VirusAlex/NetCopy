package dev.netcopy.state;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * JSON-on-disk implementation of {@link JobStore}.
 *
 * <p>Layout: {@code <stateDir>/jobs/<id>.json} (one file per job). Each
 * {@link #save(JobState)} performs a full rewrite of that single file via
 * tmp+rename so a crash mid-write either leaves the previous version intact
 * or replaces it atomically.
 *
 * <p>This class is the only callsite of {@link Files#move(Path, Path,
 * java.nio.file.CopyOption...)} with {@code REPLACE_EXISTING} in the
 * {@code state} package; it is whitelisted in the ArchUnit no-delete/no-move
 * gate alongside {@code SafeFileOps} and {@code FileFinalizer}.
 */
public final class JsonJobStore implements JobStore {

    private static final String SUFFIX = ".json";
    private static final String TMP_SUFFIX = ".json.tmp";

    /** {@code rwx------} for the jobs directory on POSIX filesystems. Job-state files contain
     *  the full manifest (absolute paths, file sizes, mtimes); on multi-user hosts other local
     *  users should not be able to read what NetCopy is currently transferring. No-op on
     *  Windows (the FS doesn't support PosixFileAttributeView). */
    private static final Set<PosixFilePermission> DIR_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE);

    /** {@code rw-------} for the per-job JSON files. Same rationale as DIR_PERMS. */
    private static final Set<PosixFilePermission> FILE_PERMS = EnumSet.of(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE);

    /** Whether the JVM's default filesystem supports POSIX permissions (Linux, macOS = yes;
     *  Windows = no). Computed once at class init. */
    private static final boolean POSIX_FS;
    static {
        FileSystem fs = FileSystems.getDefault();
        POSIX_FS = fs.supportedFileAttributeViews().contains("posix");
    }

    private final Path jobsDir;
    private final ObjectMapper mapper;

    public JsonJobStore(Path stateDir) {
        Objects.requireNonNull(stateDir, "stateDir");
        this.jobsDir = stateDir.resolve("jobs");
        this.mapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        ensureJobsDir();
    }

    @Override
    public String create(JobState job) {
        Objects.requireNonNull(job, "job");
        String id = (job.id() == null || job.id().isBlank())
            ? UUID.randomUUID().toString()
            : job.id();
        JobState withId = job.id() != null && !job.id().isBlank()
            ? job
            : new JobState(
                id,
                job.direction(),
                job.peerUrl(),
                job.peerTcpPort(),
                job.protocol(),
                job.manifestJson(),
                job.targetRootIdx(),
                job.targetSubdir(),
                job.conflictPolicy(),
                job.fileParallelism(),
                job.chunksPerFile(),
                job.state(),
                job.createdAt(),
                job.updatedAt(),
                job.completedAt(),
                job.totalDurationMs(),
                job.avgThroughputBps(),
                JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
            );
        writeAtomic(withId);
        return id;
    }

    @Override
    public Optional<JobState> load(String id) {
        Objects.requireNonNull(id, "id");
        Path file = jobsDir.resolve(id + SUFFIX);
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            byte[] bytes = Files.readAllBytes(file);
            JobState job = mapper.readValue(bytes, JobState.class);
            if (job.schemaVersion() > JobState.CURRENT_SCHEMA_VERSION) {
                // See loadFile() for rationale.
                org.slf4j.LoggerFactory.getLogger(JsonJobStore.class).warn(
                    "Refusing to load job {}: schemaVersion {} > supported {} "
                        + "(file written by a newer NetCopy release; downgrade is unsafe).",
                    id, job.schemaVersion(), JobState.CURRENT_SCHEMA_VERSION);
                return Optional.empty();
            }
            return Optional.of(job);
        } catch (NoSuchFileException nsfe) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load job " + id, e);
        }
    }

    @Override
    public void save(JobState job) {
        Objects.requireNonNull(job, "job");
        if (job.id() == null || job.id().isBlank()) {
            throw new IllegalArgumentException("save requires a non-blank id; use create() for new jobs");
        }
        writeAtomic(job);
    }

    @Override
    public List<JobState> listAll() {
        ensureJobsDir();
        List<JobState> result = new ArrayList<>();
        try (Stream<Path> stream = Files.list(jobsDir)) {
            stream
                .filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().endsWith(SUFFIX))
                .filter(p -> !p.getFileName().toString().endsWith(TMP_SUFFIX))
                .forEach(p -> loadFile(p).ifPresent(result::add));
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to list jobs in " + jobsDir, e);
        }
        return result;
    }

    @Override
    public void delete(String id) {
        Objects.requireNonNull(id, "id");
        Path file = jobsDir.resolve(id + SUFFIX);
        try {
            Files.delete(file);
        } catch (NoSuchFileException ignored) {
            // already gone — idempotent
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to delete job state " + id, e);
        }
    }

    // -- internals -----------------------------------------------------------

    private Optional<JobState> loadFile(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            JobState job = mapper.readValue(bytes, JobState.class);
            if (job.schemaVersion() > JobState.CURRENT_SCHEMA_VERSION) {
                // Future-format file. Refuse to interpret — the schema may have changed
                // semantics in incompatible ways (e.g. a field with a new meaning).
                // Listing skips this entry; resume won't touch it; nothing is destroyed.
                org.slf4j.LoggerFactory.getLogger(JsonJobStore.class).warn(
                    "Refusing to load job {}: schemaVersion {} > supported {} "
                        + "(file written by a newer NetCopy release; downgrade is unsafe).",
                    file.getFileName(), job.schemaVersion(), JobState.CURRENT_SCHEMA_VERSION);
                return Optional.empty();
            }
            return Optional.of(job);
        } catch (IOException e) {
            // Skip unreadable/corrupt entries rather than failing listAll().
            return Optional.empty();
        }
    }

    private void writeAtomic(JobState job) {
        ensureJobsDir();
        Path finalPath = jobsDir.resolve(job.id() + SUFFIX);
        Path tmpPath = jobsDir.resolve(job.id() + TMP_SUFFIX);
        byte[] bytes;
        try {
            bytes = mapper.writeValueAsBytes(job);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to serialize job " + job.id(), e);
        }
        try {
            Files.write(
                tmpPath,
                bytes,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            );
            // Tighten perms on the tmp file before the rename — perms move with it. On
            // Windows POSIX_FS is false and this is a no-op (the FS uses ACLs). Best-effort:
            // a permission failure here doesn't block the write.
            if (POSIX_FS) {
                try {
                    Files.setPosixFilePermissions(tmpPath, FILE_PERMS);
                } catch (IOException ignored) { /* best-effort; default umask survives */ }
            }
            try {
                Files.move(
                    tmpPath,
                    finalPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                );
            } catch (AtomicMoveNotSupportedException atomicNotSupported) {
                // Some filesystems (notably older Windows network shares) reject
                // ATOMIC_MOVE + REPLACE_EXISTING together. Fall back to a plain
                // replace; we are still the single writer of this file.
                Files.move(tmpPath, finalPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            // Best-effort cleanup of the leftover tmp file; ignored on failure.
            try {
                Files.deleteIfExists(tmpPath);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw new UncheckedIOException("Failed to write job state " + job.id(), e);
        }
    }

    private void ensureJobsDir() {
        try {
            if (POSIX_FS) {
                FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(DIR_PERMS);
                Files.createDirectories(jobsDir, attr);
                // createDirectories applies the attr only to dirs it CREATES — if the dir
                // exists already (left over from a previous run with default perms) we
                // tighten it now. Best-effort.
                try {
                    Files.setPosixFilePermissions(jobsDir, DIR_PERMS);
                } catch (IOException ignored) { /* best-effort */ }
            } else {
                Files.createDirectories(jobsDir);
            }
        } catch (java.nio.file.AccessDeniedException e) {
            // The most common cause when running with --user "$(id -u):$(id -g)" against a
            // named Docker volume: the volume's mount point was created as root by Docker
            // (or by an earlier run without --user that left files owned by uid 10001),
            // and our user can't write into it. Surface a clear hint so the user doesn't
            // have to dig through the trace and the README to figure out the fix.
            throw new UncheckedIOException(
                "Failed to create jobs dir " + jobsDir + ": access denied. "
                    + "If you're running the Docker image with --user, prefer a host bind-mount "
                    + "for the state directory (e.g. -v ~/.netcopy/state:/var/lib/netcopy) over "
                    + "a Docker named volume — Docker creates volume mountpoints as root, which "
                    + "blocks unprivileged container users from writing into them. See README "
                    + "section 'File ownership: run as the host user'.",
                e);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to create jobs dir " + jobsDir, e);
        }
    }
}
