package dev.netcopy;

import dev.netcopy.config.PathResolver;
import dev.netcopy.config.RuntimeConfig;
import dev.netcopy.config.TokenGate;
import dev.netcopy.fs.SafeFileOps;
import dev.netcopy.hash.HashCache;
import dev.netcopy.progress.InMemoryProgressBus;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.server.BlobHttpRoutes;
import dev.netcopy.server.BrowseRoutes;
import dev.netcopy.server.HashRoutes;
import dev.netcopy.server.ManifestRegistry;
import dev.netcopy.server.ManifestRoutes;
import dev.netcopy.server.ProgressWebSocket;
import dev.netcopy.server.RelayRoutes;
import dev.netcopy.server.MetricsRoutes;
import dev.netcopy.server.TransferRoutes;
import dev.netcopy.server.tcp.BlobTcpServer;
import dev.netcopy.state.FileSidecarStore;
import dev.netcopy.state.JsonJobStore;
import dev.netcopy.state.SidecarStore;
import dev.netcopy.transfer.ManifestPlanner;
import dev.netcopy.transfer.ResumeManager;
import dev.netcopy.transfer.TransferEngine;
import dev.netcopy.util.ByteUnits;
import io.javalin.Javalin;
import io.javalin.http.HttpStatus;
import io.javalin.http.staticfiles.Location;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Command(
    name = "netcopy",
    mixinStandardHelpOptions = true,
    versionProvider = App.VersionProvider.class,
    description = "Fast multi-stream file transfer between two trusted hosts in a LAN."
)
public final class App implements Callable<Integer> {

    private static final Logger log = LoggerFactory.getLogger(App.class);

    /** Endpoints that bypass the token-auth filter (liveness probes, static UI, WS handshake). */
    private static final Set<String> AUTH_BYPASS = Set.of("/api/health", "/");

    @Option(names = "--bind", description = "HTTP bind address (default: ${DEFAULT-VALUE}).")
    String bind = "0.0.0.0";

    @Option(names = "--port", description = "HTTP port (default: ${DEFAULT-VALUE}).")
    int port = 7777;

    @Option(names = "--tcp-port", description = "TCP blob server port; 0 disables (default: ${DEFAULT-VALUE}).")
    int tcpPort = 7778;

    @Option(names = "--shared-root", description = "Shared root directory (repeatable, read-only outbound).")
    List<String> sharedRoots = List.of();

    @Option(names = "--receive-root", description = "Receive root directory (repeatable, write target).")
    List<String> receiveRoots = List.of();

    @Option(names = "--state-dir", description = "Directory for jobs/<id>.json state files (default: $XDG_STATE_HOME/netcopy).")
    String stateDir;

    @Option(names = "--token", description = "Shared auth token. If absent, a random one is generated and printed to stdout.")
    String token;

    @Option(names = "--file-parallelism", description = "Max files transferred in parallel (default: ${DEFAULT-VALUE}).")
    int fileParallelism = 4;

    @Option(names = "--chunks-per-file", description = "Max chunks transferred in parallel per file (default: ${DEFAULT-VALUE}).")
    int chunksPerFile = 8;

    @Option(names = "--chunk-size", description = "Chunk size for files below large threshold (default: ${DEFAULT-VALUE}).")
    String chunkSize = "8MB";

    @Option(names = "--chunk-size-large", description = "Chunk size for files above large threshold (default: ${DEFAULT-VALUE}).")
    String chunkSizeLarge = "32MB";

    @Option(names = "--large-threshold", description = "Threshold above which large chunk size applies (default: ${DEFAULT-VALUE}).")
    String largeThreshold = "1GB";

    @Option(names = "--follow-symlinks", description = "Follow symlinks during transfers (default: ${DEFAULT-VALUE}).")
    boolean followSymlinks = false;

    public static void main(String[] args) {
        int exit = new CommandLine(new App()).execute(args);
        System.exit(exit);
    }

    @Override
    public Integer call() {
        String effectiveToken = (token == null || token.isBlank()) ? generateToken() : token;
        if (token == null || token.isBlank()) {
            System.out.println();
            System.out.println("=== NetCopy auth token (use this on the peer to connect) ===");
            System.out.println(effectiveToken);
            System.out.println("===========================================================");
            System.out.println();
        }

        RuntimeConfig config = new RuntimeConfig(
            bind, port, tcpPort,
            sharedRoots, receiveRoots, resolveStateDir(stateDir),
            effectiveToken,
            fileParallelism, chunksPerFile,
            chunkSize, chunkSizeLarge, largeThreshold,
            followSymlinks
        );

        log.info("Starting NetCopy on {}:{} (tcp blob: {})", config.bind(), config.port(),
                 config.tcpPort() > 0 ? String.valueOf(config.tcpPort()) : "disabled");
        log.info("State directory: {}", config.stateDir());

        // ---- Service composition ---------------------------------------------------------------

        TokenGate tokenGate = new TokenGate(effectiveToken);
        PathResolver resolver = new PathResolver(toPaths(config.sharedRoots()), toPaths(config.receiveRoots()));
        HashCache hashCache = new HashCache();
        ProgressBus progressBus = new InMemoryProgressBus();
        ManifestRegistry manifestRegistry = new ManifestRegistry();
        // Pre-v0.4.0 the registry's background TTL eviction was never started — entries
        // accumulated forever on long-running daemons. 15 min sweep is well under the 24h
        // default TTL so eviction is timely without burning CPU on a quiet box.
        manifestRegistry.startBackgroundCleanup(Duration.ofMinutes(15));
        ExecutorService backgroundExec = Executors.newVirtualThreadPerTaskExecutor();

        ManifestPlanner.PlanConfig planConfig = new ManifestPlanner.PlanConfig(
            ByteUnits.parse(config.chunkSize()),
            ByteUnits.parse(config.largeThreshold()),
            ByteUnits.parse(config.chunkSizeLarge()),
            config.followSymlinks()
        );

        // Persistent state for resume.
        //
        // JsonJobStore's constructor takes the STATE-DIR (e.g. /var/lib/netcopy) and appends
        // its own "jobs/" subdir internally. We used to pre-resolve "jobs/" here and pass that
        // to the store, which then appended ANOTHER "jobs/" — files ended up at
        // <stateDir>/jobs/jobs/<id>.json. Read+write both used the doubled path so things
        // appeared to work, but the layout was wrong and confused anyone inspecting the volume.
        // Pass the state dir straight through.
        Path stateDirPath = Paths.get(config.stateDir());
        JsonJobStore jobStore = new JsonJobStore(stateDirPath);
        SidecarStore sidecarStore = new FileSidecarStore();

        TransferEngine engine = new TransferEngine(jobStore, sidecarStore, progressBus, resolver, hashCache);
        new ResumeManager(jobStore).restore();

        // ---- Javalin (control plane: GUI, REST, WS) --------------------------------------------

        Javalin app = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
            // Cap body size so an authenticated client can't OOM us by posting a 10 GB
            // manifest. 64 MiB is comfortably above any realistic manifest (each entry is
            // ~200 bytes of JSON, so 64 MiB is ~300k files) but well below "trivial DoS".
            // Javalin's default in 6.x is ~1 MiB which is too low for big-tree manifests.
            cfg.http.maxRequestSize = 64L * 1024L * 1024L;
            // Serve the SPA from src/main/resources/web/ (classpath).
            cfg.staticFiles.add(staticCfg -> {
                staticCfg.hostedPath = "/";
                staticCfg.directory = "/web";
                staticCfg.location = Location.CLASSPATH;
            });
            // Permissive CORS: NetCopy lives on a trusted LAN with token-based
            // auth, and the UI on host A legitimately needs to fetch /api on
            // host B. The actual access control is the X-NetCopy-Token header,
            // not the Origin — without a valid token every request gets 401
            // regardless of where it came from. So Access-Control-Allow-Origin
            // is "*", but Allow-Credentials stays false (we don't use cookies).
            cfg.bundledPlugins.enableCors(cors -> cors.addRule(rule -> {
                rule.anyHost();
                rule.exposeHeader("X-Chunk-Hash");
            }));
        });

        // Auth filter for /api/* (except whitelist) and /ws/* — must run before route handlers.
        app.before(ctx -> {
            String path = ctx.path();
            boolean needsAuth = (path.startsWith("/api/") && !AUTH_BYPASS.contains(path))
                || path.startsWith("/ws/");
            if (!needsAuth) return;
            // Skip auth on CORS preflight: the browser strips custom headers
            // (including X-NetCopy-Token) from OPTIONS preflight requests, so
            // forcing 401 here would break every cross-origin fetch. The CORS
            // plugin already short-circuits the actual response; we just need
            // to not get in its way.
            if ("OPTIONS".equalsIgnoreCase(ctx.method().name())) return;
            String supplied = ctx.header("X-NetCopy-Token");
            if (supplied == null && path.startsWith("/ws/")) {
                // Browsers can't set custom headers on the WebSocket handshake, so the WS
                // route accepts ?token=... as a fallback. Deliberately scoped to /ws/* —
                // letting REST routes accept the token in the query string would leak it
                // into proxy / browser-history / Apache-style access logs.
                supplied = ctx.queryParam("token");
            }
            if (!tokenGate.matches(supplied)) {
                ctx.status(HttpStatus.UNAUTHORIZED).result("unauthorized");
                ctx.skipRemainingHandlers();
            }
        });

        app.get("/api/health", ctx -> ctx.json(java.util.Map.of(
            "status", "ok",
            "version", versionString(),
            "host", System.getProperty("user.name", "unknown")
        )));

        // Peer self-description. UI calls this after the user types a peer's
        // URL+token so it can learn the peer's TCP blob port (for protocol=tcp
        // transfers) and the peer's hostname (for label / auto-naming). The
        // endpoint sits behind the standard auth filter — peer's token must
        // already be valid.
        final int finalTcpPort = config.tcpPort();
        app.get("/api/peer/info", ctx -> ctx.json(java.util.Map.of(
            "hostname", System.getenv().getOrDefault("HOSTNAME",
                          System.getProperty("user.name", "netcopy")),
            "version", versionString(),
            "tcpPort", finalTcpPort,
            "sharedRootCount", config.sharedRoots().size(),
            "receiveRootCount", config.receiveRoots().size()
        )));

        BrowseRoutes.register(app, resolver);
        ManifestRoutes.register(app, resolver, manifestRegistry, planConfig);
        BlobHttpRoutes.register(app, resolver, manifestRegistry::get);
        HashRoutes.register(app, resolver, manifestRegistry, hashCache, backgroundExec);
        ProgressWebSocket.register(app, progressBus);
        TransferRoutes.register(app, engine);
        RelayRoutes.register(app);

        // Host-level metrics (CPU, memory, disk, GC, top threads). Watched paths cover both
        // shared roots and receive roots so the disk-free panel reports for every directory the
        // app writes to or serves from.
        java.util.List<java.nio.file.Path> watchedPaths = new java.util.ArrayList<>();
        watchedPaths.addAll(resolver.sharedRoots());
        watchedPaths.addAll(resolver.receiveRoots());
        watchedPaths.add(java.nio.file.Paths.get(config.stateDir()));
        dev.netcopy.metrics.HostMetrics hostMetrics =
            new dev.netcopy.metrics.HostMetrics(watchedPaths);
        // ServeMetrics lives on the (optional) TCP server which is created AFTER routes are
        // wired up, so we hand the route a supplier that resolves lazily.
        java.util.concurrent.atomic.AtomicReference<dev.netcopy.metrics.ServeMetrics>
            serveMetricsRef = new java.util.concurrent.atomic.AtomicReference<>();
        MetricsRoutes.register(app, hostMetrics, serveMetricsRef::get);

        app.start(config.bind(), config.port());

        // ---- Custom TCP data plane (optional) --------------------------------------------------

        BlobTcpServer tcpServer = null;
        if (config.tcpPort() > 0) {
            tcpServer = new BlobTcpServer(config.bind(), config.tcpPort(), tokenGate, resolver,
                                          manifestRegistry::get);
            serveMetricsRef.set(tcpServer.serveMetrics());
            try {
                tcpServer.start();
            } catch (java.io.IOException e) {
                log.error("Failed to start TCP blob server on {}:{}: {}",
                          config.bind(), config.tcpPort(), e.toString());
                return 1;
            }
            log.info("TCP blob server listening on {}:{}", config.bind(), tcpServer.boundPort());
        }

        // ---- Shutdown hook ----------------------------------------------------------------------

        BlobTcpServer tcpServerForShutdown = tcpServer;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { engine.close(); } catch (Exception ignored) {}
            try { app.stop(); } catch (Exception ignored) {}
            if (tcpServerForShutdown != null) {
                try { tcpServerForShutdown.close(); } catch (Exception ignored) {}
            }
            try { manifestRegistry.close(); } catch (Exception ignored) {}
            backgroundExec.shutdownNow();
        }, "netcopy-shutdown"));

        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
    }

    /**
     * Resolves --state-dir or, if the flag is absent, falls back to
     * $XDG_STATE_HOME/netcopy with the standard $HOME/.local/state/netcopy default.
     */
    private static String resolveStateDir(String configured) {
        if (configured != null && !configured.isBlank()) return configured;
        String xdg = System.getenv("XDG_STATE_HOME");
        Path base;
        if (xdg != null && !xdg.isBlank()) {
            base = Paths.get(xdg);
        } else {
            String home = System.getProperty("user.home");
            base = Paths.get(home, ".local", "state");
        }
        return base.resolve("netcopy").toString();
    }

    private static List<Path> toPaths(List<String> raw) {
        return raw.stream().map(Paths::get).toList();
    }

    private static String generateToken() {
        byte[] buf = new byte[32];
        new SecureRandom().nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    static String versionString() {
        String v = App.class.getPackage().getImplementationVersion();
        return v != null ? v : "0.1.0-SNAPSHOT";
    }

    public static final class VersionProvider implements CommandLine.IVersionProvider {
        @Override public String[] getVersion() {
            return new String[]{ "netcopy " + versionString() };
        }
    }
}
