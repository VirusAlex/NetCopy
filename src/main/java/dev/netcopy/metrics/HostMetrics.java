package dev.netcopy.metrics;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One-shot host-level snapshot used by {@code GET /api/metrics}. Pulls everything we can get
 * from JMX without parsing OS-specific files: CPU load (process + system), JVM heap, system RAM,
 * GC stats, and free disk per provided path. Also reports the top-N JVM threads by cumulative
 * CPU time — most useful for spotting "we're at 25 % CPU because one thread is pegged".
 *
 * <p>Cross-platform via {@link com.sun.management.OperatingSystemMXBean} (Linux/Mac/Windows).
 * {@code getSystemLoadAverage} is -1 on Windows and we surface it as {@code null} in JSON so
 * the UI doesn't render a misleading "-1.0".
 */
public final class HostMetrics {

    private static final com.sun.management.OperatingSystemMXBean OS_BEAN =
        (com.sun.management.OperatingSystemMXBean)
            ManagementFactory.getOperatingSystemMXBean();

    private static final MemoryMXBean MEMORY_BEAN = ManagementFactory.getMemoryMXBean();
    private static final ThreadMXBean THREAD_BEAN = ManagementFactory.getThreadMXBean();

    /** How many threads to include in {@code topThreads}. Cheap, but kept bounded so the
     *  endpoint doesn't dump thousands of platform/virtual carrier entries on a busy run. */
    private static final int TOP_THREADS = 10;

    private final List<Path> watchedPaths;

    /**
     * @param watchedPaths the directories we care about for free-space reporting — typically
     *                     the configured shared roots and receive roots, plus the state dir.
     */
    public HostMetrics(List<Path> watchedPaths) {
        // Defensive copy; null entries are fine if the caller hasn't fully initialised yet.
        this.watchedPaths = (watchedPaths == null) ? List.of() : List.copyOf(watchedPaths);
    }

    /** JSON-friendly snapshot for the {@code /api/metrics} response. */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timestamp", System.currentTimeMillis());
        out.put("cpu",       cpuSnapshot());
        out.put("memory",    memorySnapshot());
        out.put("gc",        gcSnapshot());
        out.put("disk",      diskSnapshot());
        out.put("topThreads", topThreadsSnapshot());
        return out;
    }

    private static Map<String, Object> cpuSnapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("processLoad", clamp(OS_BEAN.getProcessCpuLoad()));
        m.put("systemLoad",  clamp(OS_BEAN.getCpuLoad()));
        double load = OS_BEAN.getSystemLoadAverage();
        m.put("loadAverage", load < 0 ? null : load);
        m.put("availableProcessors", OS_BEAN.getAvailableProcessors());
        m.put("processCpuTimeMs", OS_BEAN.getProcessCpuTime() / 1_000_000L);
        return m;
    }

    private static Map<String, Object> memorySnapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        MemoryUsage heap = MEMORY_BEAN.getHeapMemoryUsage();
        MemoryUsage non  = MEMORY_BEAN.getNonHeapMemoryUsage();
        m.put("heapUsed",     heap.getUsed());
        m.put("heapCommitted", heap.getCommitted());
        m.put("heapMax",      heap.getMax() < 0 ? null : heap.getMax());
        m.put("nonHeapUsed",  non.getUsed());
        m.put("systemFree",   OS_BEAN.getFreeMemorySize());
        m.put("systemTotal",  OS_BEAN.getTotalMemorySize());
        return m;
    }

    private static List<Map<String, Object>> gcSnapshot() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("name",   gc.getName());
            g.put("count",  gc.getCollectionCount());
            g.put("timeMs", gc.getCollectionTime());
            out.add(g);
        }
        return out;
    }

    private List<Map<String, Object>> diskSnapshot() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Path p : watchedPaths) {
            if (p == null) continue;
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("path", p.toString());
            try {
                FileStore fs = Files.getFileStore(p);
                d.put("usable", fs.getUsableSpace());
                d.put("total",  fs.getTotalSpace());
                d.put("name",   fs.name());
                d.put("type",   fs.type());
            } catch (IOException ex) {
                d.put("error", ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
            out.add(d);
        }
        return out;
    }

    private static List<Map<String, Object>> topThreadsSnapshot() {
        if (!THREAD_BEAN.isThreadCpuTimeSupported()) {
            return List.of();
        }
        // Make sure CPU time accounting is on. Idempotent and cheap.
        if (!THREAD_BEAN.isThreadCpuTimeEnabled()) {
            try {
                THREAD_BEAN.setThreadCpuTimeEnabled(true);
            } catch (UnsupportedOperationException ignored) {
                return List.of();
            }
        }
        long[] ids = THREAD_BEAN.getAllThreadIds();
        // Pre-fetch ThreadInfo so the names line up with the cpu times below; some JVMs return
        // null for ThreadInfo on terminated threads, hence the null-check.
        ThreadInfo[] infos = THREAD_BEAN.getThreadInfo(ids);
        List<long[]> rows = new ArrayList<>(ids.length);
        for (int i = 0; i < ids.length; i++) {
            ThreadInfo info = infos[i];
            if (info == null) continue;
            long cpuNs = THREAD_BEAN.getThreadCpuTime(ids[i]);
            if (cpuNs < 0) continue;
            rows.add(new long[]{ ids[i], cpuNs });
        }
        rows.sort(Comparator.comparingLong((long[] a) -> a[1]).reversed());
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < Math.min(TOP_THREADS, rows.size()); i++) {
            long[] row = rows.get(i);
            ThreadInfo info = THREAD_BEAN.getThreadInfo(row[0]);
            if (info == null) continue;
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name",  info.getThreadName());
            t.put("state", info.getThreadState().name());
            t.put("cpuMs", row[1] / 1_000_000L);
            out.add(t);
        }
        return Collections.unmodifiableList(out);
    }

    private static double clamp(double v) {
        // OS bean returns -1 when a value isn't yet available (first ~second after start, or
        // when the OS hasn't had time to compute a delta). Hide that quirk from the UI.
        if (Double.isNaN(v)) return 0.0;
        if (v < 0) return 0.0;
        if (v > 1) return 1.0;
        return v;
    }
}
