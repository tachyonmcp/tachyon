/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.api.server.extensions;

import dev.tachyonmcp.api.runtime.Extension;
import dev.tachyonmcp.api.runtime.InteractionContext;
import java.util.Set;

/** Pluggable server extension that can add custom methods, capabilities, and lifecycle hooks. */
public interface ServerExtension extends Extension<InteractionContext> {
    /**
     * Returns the server settings to advertise for this extension, e.g. in {@code initialize} or {@code server/discover}.
     *
     * @return the settings advertised for this extension
     */
    default ExtensionSettings serverSettings() {
        return ExtensionSettings.empty();
    }

    /**
     * Controls whether this extension is advertised to clients (e.g. in {@code initialize} or {@code server/discover}).
     * See {@link AdvertiseMode}.
     *
     * @return the advertise mode
     */
    AdvertiseMode advertiseMode();

    /**
     * Declares a dependency on the resources capability. The server advertises resources even when
     * the registry is empty and rejects configuration that explicitly disables resources.
     *
     * @return whether the extension requires resources
     */
    default boolean requiresResources() {
        return false;
    }

    /**
     * Returns the set of JSON-RPC methods this extension handles.
     *
     * @return the set of JSON-RPC methods this extension handles
     */
    default Set<String> methods() {
        return Set.of();
    }

    /**
     * Whether the client must declare this extension before its methods are dispatched. Defaults to
     * {@link ExtensionNegotiation#OPTIONAL}; override with {@link ExtensionNegotiation#REQUIRED} only
     * for a mandatory extension. Read once at server construction.
     *
     * @return the negotiation policy for this extension's methods
     */
    default ExtensionNegotiation negotiation() {
        return ExtensionNegotiation.OPTIONAL;
    }

    /**
     * Bootstraps the extension during server construction, before the transport starts.
     *
     * @param context the server registries and runtime services available to the extension
     */
    default void bootstrap(ExtensionContext context) {}

    /**
     * Called when a client declares this extension: during {@code initialize} for MCP 2025-11-25,
     * or on each declaring request for MCP 2026-07-28. On a stateless server, the declaration and
     * settings apply only to the current request, regardless of TCP connection reuse.
     *
     * @param context the interaction receiving the declaration
     * @param clientSettings the client's extension settings
     */
    default void onConnectionInit(InteractionContext context, ExtensionSettings clientSettings) {}
}
