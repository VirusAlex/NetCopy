package dev.netcopy.server;

import dev.netcopy.metrics.HostMetrics;
import dev.netcopy.metrics.ServeMetrics;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * {@code GET /api/metrics} — host-level snapshot used by the UI's detail dialog "Performance"
 * section to surface CPU / RAM / disk / GC / top-CPU-threads, plus the source-side
 * {@link ServeMetrics} (per-{@code REQUEST} hash/read/write timing) so a UI talking to BOTH
 * endpoints can compare receiver-side vs source-side numbers in one view.
 *
 * <p>Returns a fresh snapshot on every request — the UI polls every ~2 s while the dialog is
 * open. The endpoint is gated by the same {@code TokenGate} filter as the rest of {@code /api/}.
 */
public final class MetricsRoutes {

    private MetricsRoutes() {}

    /**
     * @param app                the Javalin app
     * @param hostMetrics        shared {@link HostMetrics} singleton (pre-populated with the
     *                           watched paths the host should report free space for)
     * @param serveMetricsSupplier supplier of the local TCP blob server's
     *                             {@link ServeMetrics}; may return {@code null} if the TCP
     *                             server is disabled, and may be {@code null} itself if the
     *                             host has no TCP plane at all. Indirection-via-supplier so
     *                             routes can be registered before the TCP server is started.
     */
    public static void register(Javalin app,
                                HostMetrics hostMetrics,
                                java.util.function.Supplier<ServeMetrics> serveMetricsSupplier) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(hostMetrics, "hostMetrics");
        app.get("/api/metrics", ctx -> handle(ctx, hostMetrics, serveMetricsSupplier));
    }

    private static void handle(Context ctx,
                               HostMetrics hostMetrics,
                               java.util.function.Supplier<ServeMetrics> serveMetricsSupplier) {
        ServeMetrics serveMetrics = serveMetricsSupplier == null ? null : serveMetricsSupplier.get();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("host",  hostMetrics.snapshot());
        body.put("serve", serveMetrics != null ? serveMetrics.snapshot() : null);
        ctx.status(HttpStatus.OK);
        ctx.json(body);
    }
}
