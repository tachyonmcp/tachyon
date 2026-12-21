/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.core.server.features.completions;

import dev.tachyonmcp.api.annotations.InternalApi;
import dev.tachyonmcp.api.server.features.completions.CompletionFn;
import dev.tachyonmcp.api.server.features.completions.Completions;
import java.util.Set;
import java.util.function.Supplier;

@InternalApi
public interface CompletionRegistry extends Completions {

    boolean isEmpty();

    /**
     * Registers a derived completion function for a prompt only when that prompt has no handler
     * yet. Used for generated fallbacks (such as enum-constant completion) so an explicitly
     * declared handler — registered by any service, before or after — always wins.
     *
     * @param promptName the prompt name
     * @param fn the fallback completion function
     * @return {@code true} if the function was registered, {@code false} if one was already present
     */
    boolean registerForPromptIfAbsent(String promptName, CompletionFn fn);

    /**
     * Registers a derived completion function for a resource URI or template only when that
     * reference has no handler yet.
     *
     * @param uriOrTemplate the resource URI or template
     * @param fn the fallback completion function
     * @return {@code true} if the function was registered, {@code false} if one was already present
     */
    boolean registerForResourceIfAbsent(String uriOrTemplate, CompletionFn fn);

    /**
     * Runs {@code removal} under the lock every completion registration and removal takes. A feature
     * registry removes a feature and the completions it guards inside one such call, so no completion is
     * registered between the two removals and left behind without its guard.
     *
     * @param removal removes the guarded completions first, then the feature
     * @param <T> the removal's result
     * @return what {@code removal} returned
     */
    <T> T removeGuarded(Supplier<T> removal);

    /**
     * Returns the resource URIs and URI templates completions are registered for, as of now.
     *
     * @return a snapshot of the references
     */
    Set<String> resourceReferences();
}
