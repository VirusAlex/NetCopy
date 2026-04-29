package dev.netcopy.state;

import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Live handle to a {@code <target>.netcopy/} sidecar: target path, sidecar dir, open
 * {@code data.partial} channel, in-memory bitmap and persisted meta. Instances are produced by
 * {@link SidecarStore#createOrOpen} and {@link SidecarStore#findExisting}, and must be closed
 * via {@link SidecarStore#close} when no longer needed.
 */
public final class Sidecar {

    private final Path dir;
    private final Path target;
    private final Path partial;
    private final FileChannel channel;
    private final ChunkBitmap bitmap;
    private final SidecarMeta meta;

    Sidecar(Path dir, Path target, Path partial,
            FileChannel channel, ChunkBitmap bitmap, SidecarMeta meta) {
        this.dir = Objects.requireNonNull(dir, "dir");
        this.target = Objects.requireNonNull(target, "target");
        this.partial = Objects.requireNonNull(partial, "partial");
        this.channel = Objects.requireNonNull(channel, "channel");
        this.bitmap = Objects.requireNonNull(bitmap, "bitmap");
        this.meta = Objects.requireNonNull(meta, "meta");
    }

    /** {@code <target>.netcopy} directory holding all sidecar files. */
    public Path dir() {
        return dir;
    }

    /** Final destination path of the file (NOT the partial). */
    public Path target() {
        return target;
    }

    /** {@code <target>.netcopy/data.partial}, the sparse pre-allocated payload file. */
    public Path partial() {
        return partial;
    }

    /** Open write channel on {@link #partial()}. Owned by the sidecar; closed via SidecarStore. */
    public FileChannel channel() {
        return channel;
    }

    /** Done-bitmap; thread-safe for concurrent {@link ChunkBitmap#set} calls. */
    public ChunkBitmap bitmap() {
        return bitmap;
    }

    /** Immutable transfer descriptor as persisted in {@code meta.json}. */
    public SidecarMeta meta() {
        return meta;
    }
}
