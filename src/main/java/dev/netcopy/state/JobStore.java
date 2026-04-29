package dev.netcopy.state;

import java.util.List;
import java.util.Optional;

/**
 * Job-level persistence: one JSON file per job under
 * {@code <state-dir>/jobs/<id>.json}.
 *
 * <p>Updates are infrequent (lifecycle transitions, completion stats), so a
 * full-file rewrite on each {@link #save(JobState)} call via tmp+rename is
 * acceptable and keeps the store crash-safe.
 *
 * <p>Implementations MUST never delete or relocate user data; {@link #delete(String)}
 * removes only the state file under {@code <state-dir>/jobs/}.
 */
public interface JobStore {

    /**
     * Persists a new job. If {@link JobState#id()} is null/blank a fresh
     * UUID is generated; otherwise the supplied id is used as-is.
     *
     * @return the (possibly generated) job id under which the state was saved.
     */
    String create(JobState job);

    /** Loads a job by id, or returns empty if no such file exists. */
    Optional<JobState> load(String id);

    /**
     * Atomically rewrites {@code <state-dir>/jobs/<id>.json} via tmp file + rename.
     */
    void save(JobState job);

    /** Returns all jobs currently stored under {@code <state-dir>/jobs/}. */
    List<JobState> listAll();

    /**
     * Deletes ONLY {@code <state-dir>/jobs/<id>.json}. Never touches user files.
     * Used to clean up completed/cancelled jobs.
     */
    void delete(String id);
}
