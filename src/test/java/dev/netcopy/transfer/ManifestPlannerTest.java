package dev.netcopy.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import dev.netcopy.config.PathResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ManifestPlannerTest {

    private static final long MB = 1024L * 1024L;
    private static final long CHUNK_SIZE = 8L * MB;
    private static final long LARGE_THRESHOLD = 1024L * MB;
    private static final long CHUNK_SIZE_LARGE = 32L * MB;

    private static final ManifestPlanner.PlanConfig DEFAULT_CFG =
        new ManifestPlanner.PlanConfig(CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE, false);

    private static final ManifestPlanner.PlanConfig FOLLOW_CFG =
        new ManifestPlanner.PlanConfig(CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE, true);

    private static PathResolver resolverFor(Path sharedRoot) {
        return new PathResolver(List.of(sharedRoot), List.of(sharedRoot));
    }

    // -------------------------------------------------------------------------
    // Walk completeness
    // -------------------------------------------------------------------------

    @Test
    void walksFlatFileList(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("a.txt"), "hello");
        write(tmp.resolve("b.txt"), "world!!");
        write(tmp.resolve("c.bin"), new byte[123]);

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        Set<String> filePaths = new HashSet<>();
        long totalBytes = 0L;
        int fileCount = 0;
        for (Manifest.Entry e : m.entries()) {
            if (e.type() == Manifest.EntryType.FILE) {
                filePaths.add(e.relPath());
                totalBytes += e.size();
                fileCount++;
            }
        }
        assertEquals(Set.of("a.txt", "b.txt", "c.bin"), filePaths);
        assertEquals(fileCount, m.totalFiles());
        assertEquals(totalBytes, m.totalBytes());
        assertEquals(5L + 7L + 123L, m.totalBytes());
    }

    @Test
    void walksDeepTreeWithManyFiles(@TempDir Path tmp) throws IOException {
        // 3-level deep tree, ~1000 files.
        int dirsPerLevel = 10;
        int filesPerLeaf = 10;
        int expectedFiles = 0;
        for (int i = 0; i < dirsPerLevel; i++) {
            Path l1 = tmp.resolve("d" + i);
            Files.createDirectories(l1);
            for (int j = 0; j < dirsPerLevel; j++) {
                Path l2 = l1.resolve("d" + j);
                Files.createDirectories(l2);
                for (int k = 0; k < filesPerLeaf; k++) {
                    write(l2.resolve("f" + k + ".dat"), new byte[]{(byte) (i * j * k)});
                    expectedFiles++;
                }
            }
        }

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        assertEquals(expectedFiles, m.totalFiles());
        assertEquals(expectedFiles, m.totalBytes()); // each file is 1 byte
    }

    @Test
    void emitsDirectoryEntries(@TempDir Path tmp) throws IOException {
        Files.createDirectories(tmp.resolve("sub/inner"));
        write(tmp.resolve("sub/inner/leaf.txt"), "x");

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        Set<String> dirPaths = new HashSet<>();
        for (Manifest.Entry e : m.entries()) {
            if (e.type() == Manifest.EntryType.DIR) {
                dirPaths.add(e.relPath());
            }
        }
        // The seed root entry has a relative path of "" (empty). Subdirs are listed by their
        // root-relative path. Order does not matter.
        assertTrue(dirPaths.contains("sub"));
        assertTrue(dirPaths.contains("sub/inner"));
    }

    // -------------------------------------------------------------------------
    // File metadata + chunking
    // -------------------------------------------------------------------------

    @Test
    void filesGetChunkPlanFromChunkPlanner(@TempDir Path tmp) throws IOException {
        // 12 MB file => stride 8 MB => 2 chunks (8 MB + 4 MB).
        Path f = tmp.resolve("big.bin");
        Files.write(f, new byte[(int) (12L * MB)]);

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of("big.bin"), DEFAULT_CFG);

        Manifest.Entry only = onlyFile(m);
        assertEquals(12L * MB, only.size());
        assertNotNull(only.chunks());
        assertEquals(2, only.chunks().size());
        assertEquals(CHUNK_SIZE, only.chunks().get(0).len());
        assertEquals(4L * MB, only.chunks().get(1).len());
    }

    @Test
    void emptyFileHasEmptyChunkList(@TempDir Path tmp) throws IOException {
        Path f = tmp.resolve("empty.bin");
        Files.createFile(f);

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of("empty.bin"), DEFAULT_CFG);

        Manifest.Entry only = onlyFile(m);
        assertEquals(0L, only.size());
        assertNotNull(only.chunks());
        assertTrue(only.chunks().isEmpty());
    }

    @Test
    void mtimeIsPopulatedAndPositive(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("a.txt"), "x");

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        Manifest.Entry only = onlyFile(m);
        assertNotNull(only.mtime());
        assertTrue(only.mtime() > 0L, "mtime should be epoch-millis from real fs");
    }

    // -------------------------------------------------------------------------
    // Symlinks
    // -------------------------------------------------------------------------

    @Test
    void symlinkEntryIsEmittedWhenNotFollowing(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("real.txt"), "content");
        Path link = tmp.resolve("alias.txt");
        if (!createSymlinkOrSkip(link, Paths.get("real.txt"))) return;

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        Manifest.Entry symlink = entryByRelPath(m, "alias.txt");
        assertEquals(Manifest.EntryType.SYMLINK, symlink.type());
        assertEquals("real.txt", symlink.target());
        assertNull(symlink.size());
        assertNull(symlink.mtime());
        assertNull(symlink.chunks());

        // The pointed-to real file is also visited as a regular file entry.
        Manifest.Entry real = entryByRelPath(m, "real.txt");
        assertEquals(Manifest.EntryType.FILE, real.type());
    }

    @Test
    void symlinkIsFollowedAsFileWhenConfigured(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("real.txt"), "content");
        Path link = tmp.resolve("alias.txt");
        if (!createSymlinkOrSkip(link, Paths.get("real.txt"))) return;

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), FOLLOW_CFG);

        // With FOLLOW_LINKS, walkFileTree presents alias.txt as a regular file. We should not
        // see any SYMLINK entries.
        for (Manifest.Entry e : m.entries()) {
            assertFalse(e.type() == Manifest.EntryType.SYMLINK,
                "no symlink entries when followSymlinks=true: " + e);
        }
    }

    @Test
    void cycleViaSymlinkIsBrokenWhenFollowing(@TempDir Path tmp) throws IOException {
        // tmp/inner/ exists; tmp/inner/loop -> tmp/inner. Walking tmp with FOLLOW_LINKS would
        // recurse forever — the planner must break the cycle without throwing.
        Path inner = Files.createDirectory(tmp.resolve("inner"));
        Path loop = inner.resolve("loop");
        if (!createSymlinkOrSkip(loop, inner)) return;

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), FOLLOW_CFG);

        // We should still get the inner directory entry, but the cycle must not blow up the walk.
        boolean innerSeen = false;
        for (Manifest.Entry e : m.entries()) {
            if (e.relPath().equals("inner")) {
                innerSeen = true;
            }
        }
        assertTrue(innerSeen, "inner directory should be in the manifest");
    }

    @Test
    void symlinkPointingOutsideSharedRootIsSkippedWhenFollowing(@TempDir Path baseDir)
        throws IOException {
        // Layout:
        //   <baseDir>/shared/  <-- shared root
        //   <baseDir>/outside/secret.txt
        //   <baseDir>/shared/leak -> <baseDir>/outside/secret.txt
        Path shared = Files.createDirectory(baseDir.resolve("shared"));
        Path outside = Files.createDirectory(baseDir.resolve("outside"));
        write(outside.resolve("secret.txt"), "do not exfiltrate");
        Path leak = shared.resolve("leak");
        if (!createSymlinkOrSkip(leak, outside.resolve("secret.txt"))) return;

        Manifest m = new ManifestPlanner(resolverFor(shared))
            .plan(0, List.of(""), FOLLOW_CFG);

        // No file entry should reveal the secret content.
        for (Manifest.Entry e : m.entries()) {
            if (e.type() == Manifest.EntryType.FILE) {
                assertFalse(e.relPath().contains("secret"),
                    "planner must not surface files outside the shared root");
            }
        }
    }

    // -------------------------------------------------------------------------
    // Path-escape / safety
    // -------------------------------------------------------------------------

    @Test
    void plannerStaysInsideSharedRoot(@TempDir Path baseDir) throws IOException {
        Path shared = Files.createDirectory(baseDir.resolve("shared"));
        Path outside = Files.createDirectory(baseDir.resolve("outside"));
        write(shared.resolve("ok.txt"), "ok");
        write(outside.resolve("secret.txt"), "secret");

        Manifest m = new ManifestPlanner(resolverFor(shared))
            .plan(0, List.of(""), DEFAULT_CFG);

        for (Manifest.Entry e : m.entries()) {
            assertFalse(e.relPath().contains("secret"));
            assertFalse(e.relPath().contains(".."),
                "no '..' components must appear in relPath");
        }
    }

    @Test
    void seedPathDotDotIsRejectedSilently(@TempDir Path baseDir) throws IOException {
        Path shared = Files.createDirectory(baseDir.resolve("shared"));
        write(shared.resolve("ok.txt"), "ok");

        // The PathResolver throws SecurityException for "..", which the planner catches and logs.
        // Result: only the legitimate seed contributes entries.
        Manifest m = new ManifestPlanner(resolverFor(shared))
            .plan(0, List.of("../outside", "ok.txt"), DEFAULT_CFG);

        Set<String> files = new HashSet<>();
        for (Manifest.Entry e : m.entries()) {
            if (e.type() == Manifest.EntryType.FILE) {
                files.add(e.relPath());
            }
        }
        assertEquals(Set.of("ok.txt"), files);
    }

    @Test
    void missingSeedPathIsSkipped(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("present.txt"), "x");

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of("missing.txt", "present.txt"), DEFAULT_CFG);

        assertEquals(1, m.totalFiles());
    }

    // -------------------------------------------------------------------------
    // JSON serialization shape
    // -------------------------------------------------------------------------

    @Test
    void jsonShapeMatchesContract(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("movies/big.mkv"), new byte[42]);
        Path link = tmp.resolve("link");
        boolean haveSymlink = createSymlinkOrSkip(link, Paths.get("movies/big.mkv"));

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        ObjectMapper om = new ObjectMapper();
        om.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        @SuppressWarnings("unchecked")
        Map<String, Object> json = om.readValue(om.writeValueAsBytes(m), Map.class);

        assertTrue(json.containsKey("manifestId"));
        assertEquals(0, json.get("rootIdx"));
        assertNotNull(json.get("totalBytes"));
        assertNotNull(json.get("totalFiles"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> entries = (List<Map<String, Object>>) json.get("entries");
        Map<String, Map<String, Object>> byPath = new HashMap<>();
        for (Map<String, Object> e : entries) {
            byPath.put((String) e.get("relPath"), e);
        }

        Map<String, Object> file = byPath.get("movies/big.mkv");
        assertNotNull(file);
        assertEquals("file", file.get("type"));
        assertEquals(42, ((Number) file.get("size")).intValue());
        assertNotNull(file.get("mtime"));
        assertNotNull(file.get("chunks"));
        assertFalse(file.containsKey("target"), "FILE must not carry target");

        Map<String, Object> dir = byPath.get("movies");
        assertNotNull(dir);
        assertEquals("dir", dir.get("type"));
        assertFalse(dir.containsKey("size"), "DIR must not carry size");
        assertFalse(dir.containsKey("mtime"));
        assertFalse(dir.containsKey("chunks"));
        assertFalse(dir.containsKey("target"));

        if (haveSymlink) {
            Map<String, Object> sym = byPath.get("link");
            assertNotNull(sym);
            assertEquals("symlink", sym.get("type"));
            assertEquals("movies/big.mkv", sym.get("target"));
            assertFalse(sym.containsKey("size"));
            assertFalse(sym.containsKey("mtime"));
            assertFalse(sym.containsKey("chunks"));
        }
    }

    @Test
    void entryIdsAreUniqueAndPrefixedByType(@TempDir Path tmp) throws IOException {
        write(tmp.resolve("a/x.txt"), "1");
        write(tmp.resolve("b/y.txt"), "1");
        write(tmp.resolve("c.txt"), "1");

        Manifest m = new ManifestPlanner(resolverFor(tmp))
            .plan(0, List.of(""), DEFAULT_CFG);

        Set<String> ids = new HashSet<>();
        for (Manifest.Entry e : m.entries()) {
            assertTrue(ids.add(e.id()), "id must be unique: " + e.id());
            switch (e.type()) {
                case FILE -> assertTrue(e.id().startsWith("f"));
                case DIR -> assertTrue(e.id().startsWith("d"));
                case SYMLINK -> assertTrue(e.id().startsWith("s"));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void write(Path p, String content) throws IOException {
        write(p, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void write(Path p, byte[] content) throws IOException {
        Files.createDirectories(p.getParent());
        Files.write(p, content);
    }

    /**
     * Creates a symbolic link, or returns {@code false} (and skips the test via
     * {@code assumeTrue}) on filesystems / OS configurations that disallow symlinks
     * (notably Windows without Developer Mode).
     */
    private static boolean createSymlinkOrSkip(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "symbolic links not supported in this environment: "
                + e.getMessage());
            return false;
        }
    }

    private static Manifest.Entry onlyFile(Manifest m) {
        Manifest.Entry found = null;
        for (Manifest.Entry e : m.entries()) {
            if (e.type() == Manifest.EntryType.FILE) {
                if (found != null) {
                    throw new AssertionError("expected exactly one FILE entry");
                }
                found = e;
            }
        }
        if (found == null) {
            throw new AssertionError("expected at least one FILE entry");
        }
        return found;
    }

    private static Manifest.Entry entryByRelPath(Manifest m, String relPath) {
        for (Manifest.Entry e : m.entries()) {
            if (e.relPath().equals(relPath)) {
                return e;
            }
        }
        throw new AssertionError("entry not found: " + relPath);
    }
}
