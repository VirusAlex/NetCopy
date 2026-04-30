package dev.netcopy.server;

import dev.netcopy.transfer.Manifest;

import java.util.Optional;
import java.util.UUID;

/**
 * Read-only view over the in-memory registry of manifests, narrowed to the single operation the
 * blob HTTP data plane needs: "given a manifest id, give me its {@link Manifest} if it exists".
 *
 * <p>The wider registry that owns this state ({@code ManifestRegistry}) is built by another task
 * (T2.2). This functional interface is the seam between the two components: tests pass an
 * inline lambda backed by a {@link java.util.Map}, and at wire-up time the application code
 * passes {@code manifestRegistry::get} as a method reference.
 *
 * <p>The contract is intentionally minimal — there is no "list", no "register", no "remove".
 * The blob server has no business mutating manifest state, and confining the dependency to a
 * single read method keeps the seam easy to mock and easy to reason about.
 */
@FunctionalInterface
public interface ManifestLookup {

    /**
     * Returns the manifest with the given id, or {@link Optional#empty()} if no such manifest is
     * currently registered. Implementations must never return {@code null}.
     *
     * @param manifestId the manifest id to look up; must not be {@code null}.
     */
    Optional<Manifest> get(UUID manifestId);
}
