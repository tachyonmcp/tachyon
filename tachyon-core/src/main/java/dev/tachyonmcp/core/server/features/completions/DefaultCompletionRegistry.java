/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.core.server.features.completions;

import dev.tachyonmcp.api.annotations.InternalApi;
import dev.tachyonmcp.api.server.config.Mode;
import dev.tachyonmcp.api.server.features.completions.AsyncCompletionFn;
import dev.tachyonmcp.api.server.features.completions.CompletionFn;
import dev.tachyonmcp.api.server.features.completions.Completions;
import dev.tachyonmcp.core.server.internal.HandlerFutures;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Registry of completion handlers, keyed independently by prompt name and by resource
 * URI/template.
 */
@InternalApi
public class DefaultCompletionRegistry implements CompletionRegistry {

    private static final Logger logger = LoggerFactory.getLogger(DefaultCompletionRegistry.class);

    private record Registration(AsyncCompletionFn fn) {
        Registration {
            Objects.requireNonNull(fn);
        }
    }

    private final ConcurrentHashMap<String, Registration> promptFns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Registration> resourceFns = new ConcurrentHashMap<>();
    private final Mode mode;
    private final ReentrantLock lock = new ReentrantLock();

    public DefaultCompletionRegistry() {
        this(Mode.AUTO);
    }

    public DefaultCompletionRegistry(Mode mode) {
        this.mode = mode;
    }

    @Override
    public Completions registerForPrompt(String promptName, CompletionFn fn) {
        return registerForPromptAsync(promptName, adapt(fn));
    }

    @Override
    public Completions registerForPromptAsync(String promptName, AsyncCompletionFn fn) {
        if (mode == Mode.OFF) {
            logger.debug("Completion '{}' not registered: completions capability is OFF", promptName);
            return this;
        }
        locked(() -> promptFns.put(promptName, new Registration(fn)));

        return this;
    }

    @Override
    public Completions registerForResource(String uriOrTemplate, CompletionFn fn) {
        return registerForResourceAsync(uriOrTemplate, adapt(fn));
    }

    @Override
    public Completions registerForResourceAsync(String uriOrTemplate, AsyncCompletionFn fn) {
        if (mode == Mode.OFF) {
            logger.debug("Completion for '{}' not registered: completions capability is OFF", uriOrTemplate);
            return this;
        }
        locked(() -> resourceFns.put(uriOrTemplate, new Registration(fn)));
        return this;
    }

    @Override
    public boolean registerForPromptIfAbsent(String promptName, CompletionFn fn) {
        if (mode == Mode.OFF) {
            logger.debug("Completion '{}' not registered: completions capability is OFF", promptName);
            return false;
        }
        if (locked(() -> promptFns.putIfAbsent(promptName, new Registration(adapt(fn)))) == null) return true;
        logger.debug("Derived completion for prompt '{}' skipped: a handler is already registered", promptName);
        return false;
    }

    @Override
    public boolean registerForResourceIfAbsent(String uriOrTemplate, CompletionFn fn) {
        if (mode == Mode.OFF) {
            logger.debug("Completion for '{}' not registered: completions capability is OFF", uriOrTemplate);
            return false;
        }
        if (locked(() -> resourceFns.putIfAbsent(uriOrTemplate, new Registration(adapt(fn)))) == null) return true;
        logger.debug("Derived completion for resource '{}' skipped: a handler is already registered", uriOrTemplate);
        return false;
    }

    private static AsyncCompletionFn adapt(CompletionFn fn) {
        return (context, request) -> {
            HandlerFutures.assumeVirtualThread();
            return HandlerFutures.completedOrFailed(() -> fn.apply(context, request));
        };
    }

    @Override
    public boolean unregisterForPrompt(String promptName) {
        return locked(() -> promptFns.remove(promptName)) != null;
    }

    @Override
    public boolean unregisterForResource(String uriOrTemplate) {
        return locked(() -> resourceFns.remove(uriOrTemplate)) != null;
    }

    @Override
    public <T> T removeGuarded(Supplier<T> removal) {
        return locked(removal);
    }

    @Override
    public Set<String> resourceReferences() {
        return Set.copyOf(resourceFns.keySet());
    }

    private <T> @Nullable T locked(Supplier<@Nullable T> action) {
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    Optional<AsyncCompletionFn> findForPrompt(String name, BooleanSupplier permitted) {
        return authorized(promptFns, name, permitted);
    }

    Optional<AsyncCompletionFn> findForResource(String uri, BooleanSupplier permitted) {
        return authorized(resourceFns, uri, permitted);
    }

    private static Optional<AsyncCompletionFn> authorized(
            ConcurrentHashMap<String, Registration> handlers, String key, BooleanSupplier permitted) {
        // Policy runs outside the writer lock. Even re-registering the same function creates a new guard boundary.
        var registration = handlers.get(key);
        if (!permitted.getAsBoolean() || registration == null || handlers.get(key) != registration) {
            return Optional.empty();
        }
        return Optional.of(registration.fn());
    }

    /**
     * Returns whether no completion handlers are registered.
     */
    @Override
    public boolean isEmpty() {
        return promptFns.isEmpty() && resourceFns.isEmpty();
    }
}
