/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.core.server.security;

import dev.tachyonmcp.api.annotations.InternalApi;
import dev.tachyonmcp.api.server.ServerFeature;
import dev.tachyonmcp.api.server.security.SecurityContext;
import dev.tachyonmcp.core.server.session.DispatchContext;
import java.util.Set;

/**
 * The one definition of a feature's required scopes: what a registration may declare, and what an access
 * must hold. Scopes are a step-up, not a filter: the feature stays listed, and a caller without all of
 * them is answered {@code 403 insufficient_scope} on every path that reaches the feature. Hiding is the
 * {@link AccessPolicy}'s job.
 */
@InternalApi
public final class RequiredScopes {

    private RequiredScopes() {}

    /**
     * Refuses a caller that lacks any scope {@code feature} requires.
     *
     * @param context the request being served
     * @param feature a tool, resource, resource template or prompt descriptor
     * @throws AuthenticationException {@code 403} naming the required scopes, in declaration order
     */
    public static void check(DispatchContext context, ServerFeature.Descriptor feature) {
        if (!held(context.securityContext(), feature)) {
            throw AuthenticationException.insufficientScope(feature.requiredScopes());
        }
    }

    /**
     * Whether {@code caller} holds every scope {@code feature} requires.
     *
     * @param caller the caller of a request or stream
     * @param feature a tool, resource, resource template or prompt descriptor
     * @return {@code true} if it requires none, or the caller holds them all
     */
    public static boolean held(SecurityContext caller, ServerFeature.Descriptor feature) {
        return caller.scopes().containsAll(feature.requiredScopes());
    }

    /**
     * Checks the scopes a feature declares when it is registered.
     *
     * @param kind what is registered, for the message: {@code Tool}, {@code Prompt}, ...
     * @param name the feature's name
     * @param required the scopes it declares
     * @param authenticated whether the server authenticates requests; nobody could hold scopes otherwise
     * @throws IllegalArgumentException if a scope is not an RFC 6749 §3.3 scope-token
     * @throws IllegalStateException if scopes are declared and the server does not authenticate
     */
    public static void validateRegistration(String kind, String name, Set<String> required, boolean authenticated) {
        required.forEach(ScopeTokens::require);
        if (!required.isEmpty() && !authenticated) {
            throw new IllegalStateException(kind + " '" + name + "' declares required scopes " + required
                    + ", which requires the server to authenticate requests: configure security(...)");
        }
    }
}
