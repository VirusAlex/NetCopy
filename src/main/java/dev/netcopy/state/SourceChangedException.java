package dev.netcopy.state;

/**
 * Thrown by {@link SidecarStore#createOrOpen} when the existing {@code meta.json} for the target
 * sidecar does not match the source identity ({@code size} and/or {@code sourceMtime}) supplied
 * by the caller. Callers should treat this as a signal that the source file has changed since
 * the previous attempt and the partial download is no longer valid.
 */
public class SourceChangedException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public SourceChangedException(String message) {
        super(message);
    }
}
