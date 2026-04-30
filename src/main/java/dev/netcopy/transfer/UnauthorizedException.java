package dev.netcopy.transfer;

import java.io.IOException;

/**
 * Thrown by a {@link BlobPuller} when the peer rejects the request with {@code 401 Unauthorized}.
 *
 * <p>Modelled as a checked {@link IOException} because the {@link BlobPuller#pullChunk} contract
 * already declares {@code throws IOException}, so callers can let it propagate without widening
 * their own signatures. From a worker's perspective an auth failure mid-transfer is fatal — the
 * shared token has either rotated or never matched — and there is no point in retrying the same
 * request.
 */
public final class UnauthorizedException extends IOException {

    private static final long serialVersionUID = 1L;

    public UnauthorizedException(String message) {
        super(message);
    }
}
