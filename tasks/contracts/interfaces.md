# Frozen contracts — публичные API между блоками

Эти сигнатуры **зафиксированы**. Любое изменение требует согласования с тимлидом, потому что от них зависят другие задачи в параллельных волнах.

> Примечание: package paths указаны полностью, чтобы агент мог скопировать как есть. Где указано «sealed», финальный набор `permits` зафиксирован.

---

## fs/SafeFileOps (T1.1)

Единственный класс, выполняющий запись на диск. Никаких других точек входа в файловые мутации.

```java
package dev.netcopy.fs;

import dev.netcopy.config.PathResolver;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.List;

public final class SafeFileOps {
    private SafeFileOps() {}

    /** Создаёт директорию (и родителей), требует {@code dir} быть под одним из {@code receiveRoots}. */
    public static void createDirectories(Path dir, List<Path> receiveRoots);

    /** Открывает FileChannel на запись для partial-файла. Создаёт sparse-файл указанного размера. */
    public static FileChannel openWritePartial(Path partial, long preallocatedSize);

    /** Атомарно переименовывает {@code partial} в {@code target}. При conflict=OVERWRITE используется
     *  REPLACE_EXISTING (whitelisted единственный путь в коде). При SKIP/RENAME — без замены. */
    public static void atomicRename(Path partial, Path target, ConflictPolicy policy);

    /** Создаёт symlink {@code link} с relative-target {@code target}. */
    public static void createSymbolicLink(Path link, String target);
}
```

```java
package dev.netcopy.fs;

public enum ConflictPolicy {
    SKIP,       // не трогаем существующий файл
    RENAME,     // foo.txt -> foo (1).txt
    OVERWRITE   // atomic move с REPLACE_EXISTING (требует явного UI confirm)
}
```

## config/PathResolver (T1.1)

```java
package dev.netcopy.config;

import java.nio.file.Path;
import java.util.List;

public final class PathResolver {
    public PathResolver(List<Path> sharedRoots, List<Path> receiveRoots);

    /** Резолвит {@code userPath} (relative или /-absolute с / в начале) под {@code root}.
     *  Бросает SecurityException если результат уходит за пределы {@code root}. */
    public Path resolve(Path root, String userPath);

    /** Возвращает root по индексу из списка sharedRoots. */
    public Path sharedRoot(int idx);

    /** Возвращает root по индексу из списка receiveRoots. */
    public Path receiveRoot(int idx);

    public List<Path> sharedRoots();
    public List<Path> receiveRoots();
}
```

---

## hash/Hasher (T1.2)

```java
package dev.netcopy.hash;

import java.nio.ByteBuffer;

public sealed interface Hasher permits Xxh3Hasher {
    void update(ByteBuffer buf);
    void update(byte[] arr, int off, int len);
    /** 16 байт (xxh3-128). После digest() инстанс не переиспользуется. */
    byte[] digest();
    /** Hex (lower-case, 32 символа). */
    default String hexDigest() { /* ... */ return ""; }
}
```

```java
package dev.netcopy.hash;
public final class Xxh3Hasher implements Hasher { public Xxh3Hasher(); /* impl */ }
```

```java
package dev.netcopy.hash;

import java.nio.file.Path;

public final class HashCache {
    /** Возвращает hash если кеш-запись свежая для (absPath, size, mtime). null если нет. */
    public byte[] get(Path absPath, long size, long mtime);
    /** Записывает в кеш. */
    public void put(Path absPath, long size, long mtime, byte[] hash);
    public void invalidate(Path absPath);
}
```

```java
package dev.netcopy.hash;

public final class ChunkVerifier {
    /** Сравнивает expected с фактически вычисленным. Throws ChunkHashMismatch если не равны. */
    public static void verify(byte[] expected, byte[] actual);
}
```

---

## progress/ProgressBus + ProgressEvent (T1.3)

```java
package dev.netcopy.progress;

import java.util.function.Consumer;

public interface ProgressBus {
    void publish(ProgressEvent ev);
    AutoCloseable subscribe(String transferId, Consumer<ProgressEvent> handler); // null transferId = all
}
```

```java
package dev.netcopy.progress;

import java.util.List;

public sealed interface ProgressEvent
    permits ProgressEvent.ManifestReady,
            ProgressEvent.TransferStarted,
            ProgressEvent.TransferProgress,
            ProgressEvent.ChunkCompleted,
            ProgressEvent.FileCompleted,
            ProgressEvent.FileSkipped,
            ProgressEvent.TransferPaused,
            ProgressEvent.TransferCompleted,
            ProgressEvent.TransferFailed {

    String transferId();
    long timestamp();

    record ManifestReady(String transferId, long timestamp, String manifestId, long totalBytes, int totalFiles) implements ProgressEvent {}
    record TransferStarted(String transferId, long timestamp, String protocol) implements ProgressEvent {}
    record TransferProgress(String transferId, long timestamp, long bytesDone, long totalBytes,
                            int filesDone, int totalFiles, long currentThroughputBps, long avgThroughputBps,
                            List<FileSnapshot> currentFiles) implements ProgressEvent {}
    record ChunkCompleted(String transferId, long timestamp, String fileId, int chunkIdx, long bytes) implements ProgressEvent {}
    record FileCompleted(String transferId, long timestamp, String fileId, String relPath, long size, String hashHex) implements ProgressEvent {}
    record FileSkipped(String transferId, long timestamp, String fileId, String relPath, String reason) implements ProgressEvent {}
    record TransferPaused(String transferId, long timestamp, String reason) implements ProgressEvent {}
    record TransferCompleted(String transferId, long timestamp, long totalDurationMs, long avgThroughputBps, String protocol) implements ProgressEvent {}
    record TransferFailed(String transferId, long timestamp, String reason, String detail) implements ProgressEvent {}

    record FileSnapshot(String fileId, String relPath, long bytesDone, long size) {}
}
```

---

## state/SidecarStore (T1.4)

Sidecar = `<file>.netcopy/` рядом с целевым файлом. Содержит `data.partial`, `meta.json`, `chunks.bitmap`.

```java
package dev.netcopy.state;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

public interface SidecarStore {
    /** Создаёт или открывает sidecar dir для целевого файла. Если уже существует — переоткрывает,
     *  проверяя совместимость с {@code source} (size+mtime источника). */
    Sidecar createOrOpen(Path target, long size, List<Chunk> plan, FileMeta source);

    Optional<Sidecar> findExisting(Path target);

    /** Помечает chunk done, обновляет bitmap и (по необходимости) fsync. */
    void markChunkDone(Sidecar s, int chunkIdx, byte[] chunkHash);

    /** Закрывает FileChannel-ы sidecar-а. НЕ удаляет sidecar dir. */
    void close(Sidecar s);

    /** Все ли чанки помечены done? */
    boolean isComplete(Sidecar s);

    record Chunk(int idx, long offset, long len) {}
    record FileMeta(String relPath, long size, long mtime, byte[] expectedHash) {}
}
```

```java
package dev.netcopy.state;

import java.nio.channels.FileChannel;
import java.nio.file.Path;

public final class Sidecar {
    public Path dir();         // <file>.netcopy
    public Path target();      // финальный путь файла
    public Path partial();     // <file>.netcopy/data.partial
    public FileChannel channel();  // открытый канал на partial
    public ChunkBitmap bitmap();
    public SidecarMeta meta();
}
```

```java
package dev.netcopy.state;

public final class ChunkBitmap {
    public ChunkBitmap(int chunkCount);
    public void set(int idx);
    public boolean get(int idx);
    public int countDone();
    public int total();
    public void flush();           // atomic write to chunks.bitmap on disk
    public static ChunkBitmap load(java.nio.file.Path bitmapFile, int expectedCount);
}
```

```java
package dev.netcopy.state;

import java.util.List;

public record SidecarMeta(
    String relPath, long size, long sourceMtime,
    int chunkCount, List<SidecarStore.Chunk> plan,
    byte[] expectedHash    // null if not yet known
) {}
```

---

## state/JobStore (T1.5)

Один JSON на job в `<state-dir>/jobs/<id>.json`.

```java
package dev.netcopy.state;

import java.util.List;
import java.util.Optional;

public interface JobStore {
    /** Создаёт новый job с id (генерится JsonJobStore-ом) и сохраняет файл. Возвращает id. */
    String create(JobState job);
    Optional<JobState> load(String id);
    /** Атомарно перезаписывает <state-dir>/jobs/<id>.json через tmp+rename. */
    void save(JobState job);
    List<JobState> listAll();
    /** Удаляет ТОЛЬКО файл состояния, никаких пользовательских файлов. Используется для cleanup completed/cancelled jobs. */
    void delete(String id);
}
```

```java
package dev.netcopy.state;

public record JobState(
    String id,
    Direction direction,           // INBOUND (мы пуллер) | OUTBOUND (нас пуллят, не персистится)
    String peerUrl,                // http://host:port
    int peerTcpPort,               // 0 = TCP недоступен
    BlobProtocol protocol,         // HTTP | TCP
    String manifestJson,           // полный manifest как опубликован
    int targetRootIdx,
    String targetSubdir,
    dev.netcopy.fs.ConflictPolicy conflictPolicy,
    int fileParallelism,
    int chunksPerFile,
    JobLifecycle state,            // PLANNED | RUNNING | PAUSED | COMPLETED | FAILED | CANCELLED
    long createdAt,
    long updatedAt,
    Long completedAt,              // nullable
    Long totalDurationMs,          // nullable
    Long avgThroughputBps          // nullable
) {
    public enum Direction { INBOUND, OUTBOUND }
    public enum BlobProtocol { HTTP, TCP }
    public enum JobLifecycle { PLANNED, RUNNING, PAUSED, COMPLETED, FAILED, CANCELLED }
}
```

---

## server/tcp/Frame (T1.6)

Бинарный framing: `[4-byte BE length][1-byte type][payload]`. Length — длина payload (не считая 5 байт header-а).

```java
package dev.netcopy.server.tcp;

import java.util.UUID;

public sealed interface Frame
    permits Frame.Hello, Frame.HelloOk, Frame.Request,
            Frame.DataHead, Frame.Data, Frame.DataEnd,
            Frame.Err, Frame.Bye {

    byte type();

    record Hello(byte protoVer, String token) implements Frame {
        @Override public byte type() { return 0x01; }
    }
    record HelloOk(byte serverProtoVer) implements Frame {
        @Override public byte type() { return 0x02; }
    }
    record Request(int reqId, UUID manifestId, String fileId, long offset, long length) implements Frame {
        @Override public byte type() { return 0x03; }
    }
    record DataHead(int reqId, long length, byte[] xxh3) implements Frame {
        @Override public byte type() { return 0x04; }
    }
    record Data(int reqId, byte[] bytes) implements Frame {
        @Override public byte type() { return 0x05; }
    }
    record DataEnd(int reqId) implements Frame {
        @Override public byte type() { return 0x06; }
    }
    record Err(int reqId, int code, String message) implements Frame {
        @Override public byte type() { return 0x07; }
    }
    record Bye() implements Frame {
        @Override public byte type() { return 0x08; }
    }
}
```

```java
package dev.netcopy.server.tcp;

import java.io.IOException;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;

public final class FrameCodec {
    /** Пишет frame в channel. Для DATA-фрейма не дублирует payload в heap, если channel — SocketChannel. */
    public static void write(WritableByteChannel ch, Frame frame) throws IOException;
    /** Читает один frame целиком. Возвращает null при EOF. Bounds-check на length. */
    public static Frame read(ReadableByteChannel ch) throws IOException;

    /** Допустимые коды ошибок (отдаются в Err frame). */
    public static final int ERR_INCOMPATIBLE_VERSION = 1001;
    public static final int ERR_UNAUTHORIZED         = 1002;
    public static final int ERR_NOT_FOUND            = 1010;
    public static final int ERR_BAD_REQUEST          = 1020;
    public static final int ERR_INTERNAL             = 1500;
}
```

---

## transfer/BlobPuller (T3.1)

```java
package dev.netcopy.transfer;

import java.io.IOException;
import java.nio.channels.FileChannel;

public sealed interface BlobPuller permits HttpBlobPuller, TcpBlobPuller {
    /** Тянет байты [offset, offset+length) для (manifestId, fileId) с peer-а.
     *  Пишет напрямую в {@code partialChannel.write(buf, offset)} с положительным offset.
     *  Считает xxh3-128 принятых байт и возвращает.
     *  Бросает HashMismatchException если peer передал X-Chunk-Hash и тот не сошёлся. */
    byte[] pullChunk(String manifestId, String fileId,
                     long offset, long length,
                     FileChannel partialChannel) throws IOException;
    /** Закрывает все ресурсы (HTTP client / TCP sockets). */
    void close();
}
```

---

## transfer/ThroughputMeter (T1.7)

```java
package dev.netcopy.transfer;

public final class ThroughputMeter {
    public ThroughputMeter();
    public void onBytes(long bytes);
    /** EWMA в bytes/sec, окно ~1 секунда. */
    public long currentBps();
    /** Среднее с момента старта или последнего reset. */
    public long avgBps();
    /** Длительность с начала первого onBytes (мс). */
    public long durationMs();
    public void reset();
}
```

---

## Что МОЖЕТ меняться без согласования

- Внутренние private/package-private классы и методы
- Имена полей в JSON-сериализациях, *если* `data-formats.md` обновлён вместе с реализацией
- Ошибки/исключения внутри методов (но не сигнатуры)
- Логирование, метрики
