# NetCopy container image.
#
# We deliberately do NOT rebuild the jar inside the image: the release.yml
# workflow stages the shaded jar with a versioned filename and passes its
# path as a build-arg. Rebuilding here would either duplicate the maven run
# or split the image away from the published jar.
#
# Local "docker build .":  pass --build-arg JAR_FILE=target/netcopy.jar
# CI:                      passes release/netcopy-<version>.jar.
ARG JAR_FILE=target/netcopy.jar
ARG VERSION=dev

FROM eclipse-temurin:25-jre-ubi10-minimal AS runtime

# OCI labels filled in further by the workflow's --label flags.
LABEL org.opencontainers.image.title="NetCopy"
LABEL org.opencontainers.image.description="Fast multi-stream file transfer between two trusted hosts in a LAN."
LABEL org.opencontainers.image.source="https://github.com/VirusAlex/NetCopy"
LABEL org.opencontainers.image.licenses="NOASSERTION"

# Run as an unprivileged numeric user. UBI minimal does not ship shadow-utils
# (no groupadd/useradd) and we don't need a real /etc/passwd entry — Docker
# accepts USER as a numeric uid:gid and the JVM does not consult getpwuid().
# On a host bind-mount, either chown the host dir to 10001 or override at
# runtime with `docker run --user $(id -u):$(id -g)`.
RUN mkdir -p /var/lib/netcopy /share /incoming /opt/netcopy \
 && chown -R 10001:10001 /var/lib/netcopy /share /incoming /opt/netcopy

# Re-declare ARGs after FROM so the COPY below sees them.
ARG JAR_FILE
ARG VERSION

# The jar lands at a stable in-image path so the ENTRYPOINT does not depend
# on the version.
COPY --chown=10001:10001 ${JAR_FILE} /opt/netcopy/netcopy.jar

ENV NETCOPY_VERSION=${VERSION}
ENV JAVA_TOOL_OPTIONS=""

USER 10001:10001
WORKDIR /var/lib/netcopy

# 7777 control plane (HTTP + WS), 7778 binary TCP data plane.
EXPOSE 7777 7778

# Conventional volume mount points; override with -v on `docker run`.
#   -v /host/share:/share:ro            -> mounted as a --shared-root
#   -v /host/incoming:/incoming         -> mounted as a --receive-root
#   -v /host/state:/var/lib/netcopy     -> persists jobs/<id>.json across restarts
VOLUME ["/share", "/incoming", "/var/lib/netcopy"]

# Sensible defaults so `docker run -p 7777:7777 -p 7778:7778 ghcr.io/.../netcopy`
# Just Works for a quick test. Override / extend on the command line:
#   docker run ... ghcr.io/.../netcopy --token mySecret --shared-root /share
ENTRYPOINT ["java", "-jar", "/opt/netcopy/netcopy.jar"]
CMD ["--bind", "0.0.0.0", \
     "--port", "7777", \
     "--tcp-port", "7778", \
     "--shared-root", "/share", \
     "--receive-root", "/incoming", \
     "--state-dir", "/var/lib/netcopy"]
