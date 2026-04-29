package dev.netcopy;

import dev.netcopy.config.RuntimeConfig;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;

@Command(
    name = "netcopy",
    mixinStandardHelpOptions = true,
    versionProvider = App.VersionProvider.class,
    description = "Fast multi-stream file transfer between two trusted hosts in a LAN."
)
public final class App implements Callable<Integer> {

    private static final Logger log = LoggerFactory.getLogger(App.class);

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
                 config.tcpPort() > 0 ? config.tcpPort() : "disabled");

        Javalin app = Javalin.create(cfg -> {
            cfg.showJavalinBanner = false;
        }).get("/api/health", ctx -> ctx.json(java.util.Map.of(
            "status", "ok",
            "version", versionString(),
            "host", System.getProperty("user.name", "unknown")
        )));

        app.start(config.bind(), config.port());

        Runtime.getRuntime().addShutdownHook(new Thread(app::stop, "netcopy-shutdown"));

        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return 0;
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
