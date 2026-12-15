package dev.mcmcp.core;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

public final class SafetyGuard {
    private final AtomicBoolean killSwitchActive = new AtomicBoolean(false);
    private final AtomicLong totalRequests = new AtomicLong(0);
    private final AtomicLong lastRequestEpochMs = new AtomicLong(0);
    private final List<Runnable> stopHooks = new CopyOnWriteArrayList<>();

    public void registerStopHook(Runnable hook) {
        stopHooks.add(hook);
    }

    public void recordRequest() {
        totalRequests.incrementAndGet();
        lastRequestEpochMs.set(System.currentTimeMillis());
    }

    public long getTotalRequests() {
        return totalRequests.get();
    }

    public long getLastRequestEpochMs() {
        return lastRequestEpochMs.get();
    }

    public boolean isKillSwitchActive() {
        return killSwitchActive.get();
    }

    public void setKillSwitch(boolean active) {
        killSwitchActive.set(active);
    }

    public void emergencyStopAll() {
        killSwitchActive.set(true);
        for (Runnable hook : stopHooks) {
            try {
                hook.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public void resume() {
        killSwitchActive.set(false);
    }

    public void requireInputAllowed() {
        if (killSwitchActive.get()) {
            throw new IllegalStateException("Input blocked by kill switch.");
        }
    }
}