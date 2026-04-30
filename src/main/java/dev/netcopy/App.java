package dev.netcopy;

import dev.netcopy.config.PathResolver;
import dev.netcopy.config.RuntimeConfig;
import dev.netcopy.config.TokenGate;
import dev.netcopy.hash.HashCache;
import dev.netcopy.progress.InMemoryProgressBus;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.server.BlobHttpRoutes;
import dev.netcopy.server.BrowseRoutes;
import dev.netcopy.server.HashRoutes;
import dev.netcopy.server.ManifestRegistry;
import dev.netcopy.server.ManifestRoutes;
import dev.netcopy.server.ProgressWebSocket;
import dev.netcopy.server.tcp.BlobTcpServer;
import dev.netcopy.transfer.ManifestPlanner;
import dev.netcopy.util.ByteUnits;
import io.javalin.Javalin;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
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
            sharedRoots, receiveRoots, stateDir,
            effectiveToken,
            fileParallelism, chunksPerFile,
            chunkSize, chunkSizeLarge, largeThreshold,
            followSymlinks
        );

        log.info("Starting NetCopy on {}:{} (tcp blob: {})", config.bind(), config.port(),
                 config.tcpPort() > 0 ? String.valueOf(config.tcpPort()) : "disabled");

        // ---- Service composition ---------------------------------------------------------------

        TokenGate tokenGate = new TokenGate(effectiveToken);
        PathResolver resolver = new PathResolver(toPaths(config.sharedRoots()), toPaths(config.receiveRoots()));
        HashCache hashCache = new HashCache();
        ProgressBus progressBus = new InMemoryProgressBus();
        ManifestRegistry manifestRegistry = new ManifestRegistry();
        ExecutorService backgroundExec = Executors.newVirtualThreadPerTaskExecutor();

        ManifestPlanner.PlanConfig planConfig = new ManifestPlanner.PlanConfig(
            ByteUnits.parse(config.chunkSize()),
            ByteUnits.parse(config.largeThreshold()),
            ByteUnits.parse(config.chunkSizeLarge()),
            config.followSymlinks()
        );

        // ---- Javalin (control plane: GUI, REST, WS) --------------------------------------------

        Javalin app = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
        });

        // Auth filter for /api/* (except whitelist) and /ws/* — must run before route handlers.
        app.before(ctx -> {
            String path = ctx.path();
            boolean needsAuth = (path.startsWith("/api/") && !AUTH_BYPASS.contains(path))
                || path.startsWith("/ws/");
            if (!needsAuth) return;
            String supplied = ctx.header("X-NetCopy-Token");
            if (supplied == null) {
                // Fallback for WebSocket clients that cannot set custom headers in the browser.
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

        BrowseRoutes.register(app, resolver);
        ManifestRoutes.register(app, resolver, manifestRegistry, planConfig);
        BlobHttpRoutes.register(app, resolver, manifestRegistry::get);
        HashRoutes.register(app, resolver, manifestRegistry, hashCache, backgroundExec);
        ProgressWebSocket.register(app, progressBus);

        app.start(config.bind(), config.port());

        // ---- Custom TCP data plane (optional) --------------------------------------------------

        BlobTcpServer tcpServer = null;
        if (config.tcpPort() > 0) {
            tcpServer = new BlobTcpServer(config.bind(), config.tcpPort(), tokenGate, resolver,
                                          manifestRegistry::get);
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
