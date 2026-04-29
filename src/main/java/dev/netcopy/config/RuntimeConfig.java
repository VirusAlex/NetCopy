package dev.netcopy.config;

import java.util.List;

public record RuntimeConfig(
    String bind,
    int port,
    int tcpPort,
    List<String> sharedRoots,
    List<String> receiveRoots,
    String stateDir,
    String token,
    int fileParallelism,
    int chunksPerFile,
    String chunkSize,
    String chunkSizeLarge,
    String largeThreshold,
    boolean followSymlinks
) {
}
