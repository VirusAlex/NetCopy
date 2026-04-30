package dev.netcopy.transfer;

import dev.netcopy.state.JobState;
import dev.netcopy.state.JobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.UncheckedIOException;
import java.util.List;
import java.util.Objects;

/**
 * Boot-time helper invoked from {@link dev.netcopy.App} that brings the persisted job set into a
 * sane state after a process restart.
 *
 * <h2>Strategy</h2>
 * Any job persisted as {@link JobState.JobLifecycle#RUNNING} is, by definition, lying — there is
 * no in-memory puller for it after a restart. We rewrite such jobs to
 * {@link JobState.JobLifecycle#PAUSED} so the UI shows them with a "Resume" button instead of a
 * misleading running spinner.
 *
 * <p>We deliberately do <em>not</em> auto-restart anything. The peer's auth token lives only in
 * memory (it is never persisted alongside the job), so a useful resume requires a deliberate user
 * action. Auto-restart would also surprise users whose machine just rebooted — they want to
 * choose what to resume.
 *
 * <p>{@link JobState.JobLifecycle#PAUSED}, {@link JobState.JobLifecycle#PLANNED},
 * {@link JobState.JobLifecycle#FAILED} and {@link JobState.JobLifecycle#CANCELLED} are left
 * untouched: they already accurately describe their post-crash situation. Completed jobs are
 * untouched too.
 */
public final class ResumeManager {

    private static final Logger log = LoggerFactory.getLogger(ResumeManager.class);

    private final JobStore jobStore;

    public ResumeManager(JobStore jobStore) {
        this.jobStore = Objects.requireNonNull(jobStore, "jobStore");
    }

    /**
     * Walks every persisted job and demotes any {@code RUNNING} entries to {@code PAUSED}. The
     * actual resume — re-issuing the puller — happens later when the user invokes
     * {@link TransferEngine#resume(String)}.
     *
     * @return the number of jobs that were demoted to PAUSED.
     */
    public int restore() {
        List<JobState> jobs;
        try {
            jobs = jobStore.listAll();
        } catch (UncheckedIOException ex) {
            log.warn("ResumeManager: cannot list jobs at boot: {}", ex.toString());
            return 0;
        }
        int demoted = 0;
        long now = System.currentTimeMillis();
        for (JobState job : jobs) {
            if (job.state() != JobState.JobLifecycle.RUNNING) {
                continue;
            }
            JobState paused = new JobState(
                job.id(), job.direction(), job.peerUrl(), job.peerTcpPort(), job.protocol(),
                job.manifestJson(), job.targetRootIdx(), job.targetSubdir(),
                job.conflictPolicy(), job.fileParallelism(), job.chunksPerFile(),
                JobState.JobLifecycle.PAUSED,
                job.createdAt(), now, job.completedAt(),
                job.totalDurationMs(), job.avgThroughputBps(),
                JobState.CURRENT_SCHEMA_VERSION  // schemaVersion (v0.4.0+)
            );
            try {
                jobStore.save(paused);
                demoted += 1;
                log.info("ResumeManager: demoted job {} from RUNNING to PAUSED", job.id());
            } catch (UncheckedIOException ex) {
                log.warn("ResumeManager: failed to demote job {}: {}", job.id(), ex.toString());
            }
        }
        return demoted;
    }
}
