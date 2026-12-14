package dev.mcmcp.core;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import net.minecraft.class_310;

public final class MainThreadDispatcher {
    private final int defaultTimeoutMs;

    public MainThreadDispatcher(int defaultTimeoutMs) {
        this.defaultTimeoutMs = Math.max(500, defaultTimeoutMs);
    }

    public <T> T call(Supplier<T> task) {
        return call(task, defaultTimeoutMs);
    }

    public <T> T call(Supplier<T> task, long timeoutMs) {
        class_310 mc = class_310.method_1551();
        if (mc == null) {
            throw new IllegalStateException("Minecraft client instance is not initialized yet.");
        }
        if (mc.method_18854()) {
            return task.get();
        }

        CompletableFuture<T> future = new CompletableFuture<>();
        mc.execute(() -> {
            try {
                future.complete(task.get());
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });

        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new RuntimeException("Timed out waiting " + timeoutMs + "ms for Minecraft render thread (game may be paused/loading or frozen).");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted waiting for Minecraft render thread.", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(cause != null ? cause.getMessage() : "Execution error on render thread", cause);
        }
    }

    public void run(Runnable task) {
        call(() -> {
            task.run();
            return null;
        });
    }
}