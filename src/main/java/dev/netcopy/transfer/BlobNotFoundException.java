package dev.netcopy.transfer;

/**
 * Thrown by a {@link BlobPuller} when the peer responds with {@code 404 Not Found}: either the
 * {@code manifestId} is unknown to the peer (e.g. it has been evicted from the registry), or the
 * requested {@code fileId} is not present in that manifest.
 *
 * <p>Unchecked, because for a worker mid-transfer this is not a recoverable condition for the
 * current chunk — the caller will surface this up to the job-level controller, which is the only
 * thing positioned to decide whether to abort the job, re-fetch the manifest, or retry.
 */
public final class BlobNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public BlobNotFoundException(String message) {
        super(message);
    }
}
