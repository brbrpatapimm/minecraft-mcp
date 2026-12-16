package dev.mcmcp.core;

import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

public final class SafetyGuard {
    public static final long MIN_LEASE_TTL_MS = 3_000L;
    public static final long DEFAULT_LEASE_TTL_MS = 15_000L;
    public static final long MAX_LEASE_TTL_MS = 30_000L;
    private static final int MAX_EXPIRED_HISTORY = 32;

    public enum AccessLevel {
        READ_ONLY,
        EMERGENCY_STOP,
        SAFETY_RESUME,
        LEASE_CONTROL,
        MUTATING
    }

    public record InvocationContext(String sessionId, String leaseToken, boolean fromBatch) {
        public static final InvocationContext EMPTY = new InvocationContext(null, null, false);
    }

    public record AuthDecision(
            boolean allowed,
            long leaseId,
            String errorCode,
            String errorMessage,
            String hint,
            boolean fatalLeaseLoss
    ) {
        public static AuthDecision allow(long leaseId) {
            return new AuthDecision(true, leaseId, null, null, null, false);
        }

        public static AuthDecision deny(String errorCode, String errorMessage, String hint, boolean fatalLeaseLoss) {
            return new AuthDecision(false, 0L, errorCode, errorMessage, hint, fatalLeaseLoss);
        }
    }

    private static final class ActiveLease {
        final long leaseId;
        final long leaseEpoch;
        final String sessionId;
        final String token;
        final String tokenHash;
        long ttlMs;
        long expiresAtNano;
        long expiresAtWallMs;

        ActiveLease(long leaseId, long leaseEpoch, String sessionId, String token, String tokenHash, long ttlMs, long expiresAtNano, long expiresAtWallMs) {
            this.leaseId = leaseId;
            this.leaseEpoch = leaseEpoch;
            this.sessionId = sessionId;
            this.token = token;
            this.tokenHash = tokenHash;
            this.ttlMs = ttlMs;
            this.expiresAtNano = expiresAtNano;
            this.expiresAtWallMs = expiresAtWallMs;
        }
    }

    private static final ThreadLocal<InvocationContext> CURRENT_CONTEXT = new ThreadLocal<>();
    private static final ThreadLocal<Long> CURRENT_LEASE_ID = new ThreadLocal<>();

    private final AtomicBoolean killSwitchActive = new AtomicBoolean(false);
    private final AtomicLong totalRequests = new AtomicLong(0);
    private final AtomicLong lastRequestEpochMs = new AtomicLong(0);
    private final List<Runnable> stopHooks = new CopyOnWriteArrayList<>();
    private final List<LongConsumer> leaseExpiryHooks = new CopyOnWriteArrayList<>();

    private final Object leaseLock = new Object();
    private final SecureRandom secureRandom = new SecureRandom();
    private final LongSupplier nanoClock;
    private long nextLeaseId = 1L;
    private long leaseEpoch = 0L;
    private ActiveLease activeLease = null;
    private final Map<String, String> endedTokenReasons = new LinkedHashMap<>(MAX_EXPIRED_HISTORY + 1, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > MAX_EXPIRED_HISTORY;
        }
    };

    public SafetyGuard() {
        this(System::nanoTime);
    }

    public SafetyGuard(LongSupplier nanoClock) {
        this.nanoClock = nanoClock != null ? nanoClock : System::nanoTime;
    }

    public static void setCurrentContext(InvocationContext ctx, long leaseId) {
        CURRENT_CONTEXT.set(ctx != null ? ctx : InvocationContext.EMPTY);
        CURRENT_LEASE_ID.set(leaseId);
    }

    public static void clearCurrentContext() {
        CURRENT_CONTEXT.remove();
        CURRENT_LEASE_ID.remove();
    }

    public static InvocationContext getCurrentContext() {
        InvocationContext ctx = CURRENT_CONTEXT.get();
        return ctx != null ? ctx : InvocationContext.EMPTY;
    }

    public static long getCurrentLeaseId() {
        Long id = CURRENT_LEASE_ID.get();
        return id != null ? id : 0L;
    }

    public void registerStopHook(Runnable hook) {
        if (hook != null) stopHooks.add(hook);
    }

    public void registerLeaseExpiryHook(LongConsumer hook) {
        if (hook != null) leaseExpiryHooks.add(hook);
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
        long revokedLeaseId = 0L;
        synchronized (leaseLock) {
            if (activeLease != null) {
                revokedLeaseId = activeLease.leaseId;
                endedTokenReasons.put(activeLease.tokenHash, "LEASE_REVOKED");
                activeLease = null;
            }
        }
        if (revokedLeaseId > 0L) {
            fireLeaseExpiryHooks(revokedLeaseId);
        }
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

    public long checkLeaseExpiry() {
        long expiredId = 0L;
        synchronized (leaseLock) {
            if (activeLease != null && nanoClock.getAsLong() >= activeLease.expiresAtNano) {
                expiredId = activeLease.leaseId;
                endedTokenReasons.put(activeLease.tokenHash, "LEASE_EXPIRED");
                activeLease = null;
            }
        }
        if (expiredId > 0L) {
            fireLeaseExpiryHooks(expiredId);
        }
        return expiredId;
    }

    public JsonObject acquireLease(String sessionId, long requestedTtlMs) {
        checkLeaseExpiry();
        if (killSwitchActive.get()) {
            return JsonUtil.errorWithCode(
                    "KILL_SWITCH_ACTIVE",
                    "Cannot acquire lease: MCP Kill Switch is active.",
                    "Press F9 or call safety_control(action='resume') first."
            );
        }
        if (sessionId == null || sessionId.isBlank()) {
            return JsonUtil.errorWithCode(
                    "SESSION_REQUIRED",
                    "Cannot acquire lease without an initialized Mcp-Session-Id.",
                    "Call initialize first and include the Mcp-Session-Id header."
            );
        }
        long ttlMs = clampTtl(requestedTtlMs);
        long nowNano = nanoClock.getAsLong();
        long nowWall = System.currentTimeMillis();

        synchronized (leaseLock) {
            if (activeLease != null && nowNano < activeLease.expiresAtNano) {
                long remainingMs = Math.max(0L, (activeLease.expiresAtNano - nowNano) / 1_000_000L);
                JsonObject err = JsonUtil.errorWithCode(
                        "CLIENT_BUSY_TEST_LEASE",
                        "Minecraft client is currently locked by another active test lease.",
                        "Wait for the active test session to finish or expire (remainingMs=" + remainingMs + ")."
                );
                err.addProperty("remainingMs", remainingMs);
                err.addProperty("leaseEpoch", activeLease.leaseEpoch);
                return err;
            }
            if (activeLease != null) {
                long expiredId = activeLease.leaseId;
                endedTokenReasons.put(activeLease.tokenHash, "LEASE_EXPIRED");
                activeLease = null;
                fireLeaseExpiryHooks(expiredId);
            }

            long id = nextLeaseId++;
            long epoch = ++leaseEpoch;
            String token = generateToken();
            String tokenHash = sha256Hex(token);
            long expiresAtNano = nowNano + ttlMs * 1_000_000L;
            long expiresAtWall = nowWall + ttlMs;
            activeLease = new ActiveLease(id, epoch, sessionId, token, tokenHash, ttlMs, expiresAtNano, expiresAtWall);

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("action", "acquire_lease");
            out.addProperty("leaseId", id);
            out.addProperty("leaseEpoch", epoch);
            out.addProperty("leaseToken", token);
            out.addProperty("ttlMs", ttlMs);
            out.addProperty("remainingMs", ttlMs);
            out.addProperty("expiresAtMs", expiresAtWall);
            return out;
        }
    }

    public JsonObject renewLease(String sessionId, String leaseToken, Long requestedTtlMs) {
        checkLeaseExpiry();
        if (killSwitchActive.get()) {
            return JsonUtil.errorWithCode(
                    "KILL_SWITCH_ACTIVE",
                    "Lease renewal rejected: MCP Kill Switch is active.",
                    "Test session aborted by emergency stop."
            );
        }
        if (leaseToken == null || leaseToken.isBlank()) {
            return JsonUtil.errorWithCode("LEASE_REQUIRED", "Missing leaseToken for renew_lease.");
        }
        String suppliedHash = sha256Hex(leaseToken);
        long nowNano = nanoClock.getAsLong();
        long nowWall = System.currentTimeMillis();

        synchronized (leaseLock) {
            if (activeLease == null) {
                String endedReason = endedTokenReasons.getOrDefault(suppliedHash, "LEASE_EXPIRED");
                return JsonUtil.errorWithCode(
                        endedReason,
                        "Cannot renew lease: lease is no longer active (" + endedReason + ")."
                );
            }
            if (!matchesOwner(activeLease, sessionId, leaseToken)) {
                String endedReason = endedTokenReasons.get(suppliedHash);
                if (endedReason != null) {
                    return JsonUtil.errorWithCode(endedReason, "Lease token is no longer valid (" + endedReason + ").");
                }
                return JsonUtil.errorWithCode(
                        "CLIENT_BUSY_TEST_LEASE",
                        "Lease renewal rejected: token or session does not match active lease owner."
                );
            }
            long ttlMs = requestedTtlMs != null ? clampTtl(requestedTtlMs) : activeLease.ttlMs;
            activeLease.ttlMs = ttlMs;
            activeLease.expiresAtNano = nowNano + ttlMs * 1_000_000L;
            activeLease.expiresAtWallMs = nowWall + ttlMs;

            JsonObject out = new JsonObject();
            out.addProperty("ok", true);
            out.addProperty("action", "renew_lease");
            out.addProperty("leaseId", activeLease.leaseId);
            out.addProperty("leaseEpoch", activeLease.leaseEpoch);
            out.addProperty("ttlMs", ttlMs);
            out.addProperty("remainingMs", ttlMs);
            out.addProperty("expiresAtMs", activeLease.expiresAtWallMs);
            return out;
        }
    }

    public JsonObject releaseLease(String sessionId, String leaseToken) {
        checkLeaseExpiry();
        long releasedId = 0L;
        synchronized (leaseLock) {
            if (activeLease == null) {
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("action", "release_lease");
                out.addProperty("released", false);
                return out;
            }
            if (!matchesOwner(activeLease, sessionId, leaseToken)) {
                return JsonUtil.errorWithCode(
                        "CLIENT_BUSY_TEST_LEASE",
                        "Cannot release lease owned by another session."
                );
            }
            releasedId = activeLease.leaseId;
            endedTokenReasons.put(activeLease.tokenHash, "LEASE_REVOKED");
            activeLease = null;
        }
        if (releasedId > 0L) {
            fireLeaseExpiryHooks(releasedId);
        }
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.addProperty("action", "release_lease");
        out.addProperty("released", true);
        out.addProperty("leaseId", releasedId);
        return out;
    }

    public boolean revokeSessionLease(String sessionId, String reason) {
        if (sessionId == null || sessionId.isBlank()) return false;
        long revokedId = 0L;
        synchronized (leaseLock) {
            if (activeLease != null && sessionId.equals(activeLease.sessionId)) {
                revokedId = activeLease.leaseId;
                endedTokenReasons.put(activeLease.tokenHash, "LEASE_REVOKED");
                activeLease = null;
            }
        }
        if (revokedId > 0L) {
            fireLeaseExpiryHooks(revokedId);
            return true;
        }
        return false;
    }

    public AuthDecision authorizeMutation(String toolName, AccessLevel level, InvocationContext ctx) {
        InvocationContext safeCtx = ctx != null ? ctx : InvocationContext.EMPTY;
        if (level == AccessLevel.READ_ONLY) {
            checkLeaseExpiry();
            long leaseId = resolveMatchingLeaseId(safeCtx);
            return AuthDecision.allow(leaseId);
        }
        if (level == AccessLevel.EMERGENCY_STOP || level == AccessLevel.LEASE_CONTROL) {
            return AuthDecision.allow(resolveMatchingLeaseId(safeCtx));
        }

        checkLeaseExpiry();

        if (level == AccessLevel.MUTATING && killSwitchActive.get()) {
            return AuthDecision.deny(
                    "KILL_SWITCH_ACTIVE",
                    "Mutation tool '" + toolName + "' blocked: MCP Kill Switch is active.",
                    "Press F9 or call safety_control(action='resume') to resume.",
                    true
            );
        }

        String suppliedToken = safeCtx.leaseToken();
        boolean hasSuppliedToken = suppliedToken != null && !suppliedToken.isBlank();
        String suppliedHash = hasSuppliedToken ? sha256Hex(suppliedToken) : null;

        synchronized (leaseLock) {
            if (activeLease != null && nanoClock.getAsLong() >= activeLease.expiresAtNano) {
                long expiredId = activeLease.leaseId;
                endedTokenReasons.put(activeLease.tokenHash, "LEASE_EXPIRED");
                activeLease = null;
                fireLeaseExpiryHooks(expiredId);
            }

            if (activeLease != null) {
                if (matchesOwner(activeLease, safeCtx.sessionId(), suppliedToken)) {
                    return AuthDecision.allow(activeLease.leaseId);
                }
                if (hasSuppliedToken) {
                    String ended = endedTokenReasons.get(suppliedHash);
                    if (ended != null) {
                        return AuthDecision.deny(
                                ended,
                                "Mutation tool '" + toolName + "' rejected: test lease is no longer active (" + ended + ").",
                                "Abort current test run; do not continue mutations after lease loss.",
                                true
                        );
                    }
                }
                long remainingMs = Math.max(0L, (activeLease.expiresAtNano - nanoClock.getAsLong()) / 1_000_000L);
                return AuthDecision.deny(
                        "CLIENT_BUSY_TEST_LEASE",
                        "Mutation tool '" + toolName + "' rejected: client is locked by an active test lease.",
                        "Read-only observation is still permitted; active lease expires in ~" + remainingMs + "ms.",
                        false
                );
            }

            // No active lease currently exists:
            // Hard fence: if caller presented a lease token (runner mode), NEVER fall back to unleased mode.
            if (hasSuppliedToken) {
                String ended = endedTokenReasons.getOrDefault(suppliedHash, "LEASE_EXPIRED");
                return AuthDecision.deny(
                        ended,
                        "Mutation tool '" + toolName + "' rejected: supplied lease token is not active (" + ended + ").",
                        "Lease was lost or expired; runner must stop mutating.",
                        true
                );
            }

            return AuthDecision.allow(0L);
        }
    }

    public JsonObject getLeaseStatusJson() {
        checkLeaseExpiry();
        long nowNano = nanoClock.getAsLong();
        JsonObject out = new JsonObject();
        synchronized (leaseLock) {
            out.addProperty("leaseEpoch", leaseEpoch);
            if (activeLease == null) {
                out.addProperty("active", false);
                out.addProperty("leaseId", 0L);
                out.addProperty("remainingMs", 0L);
            } else {
                long remainingMs = Math.max(0L, (activeLease.expiresAtNano - nowNano) / 1_000_000L);
                out.addProperty("active", true);
                out.addProperty("leaseId", activeLease.leaseId);
                out.addProperty("ownerSessionMasked", maskSession(activeLease.sessionId));
                out.addProperty("ttlMs", activeLease.ttlMs);
                out.addProperty("remainingMs", remainingMs);
                out.addProperty("expiresAtMs", activeLease.expiresAtWallMs);
            }
        }
        return out;
    }

    public boolean isLeaseActive() {
        checkLeaseExpiry();
        synchronized (leaseLock) {
            return activeLease != null;
        }
    }

    private long resolveMatchingLeaseId(InvocationContext ctx) {
        synchronized (leaseLock) {
            if (activeLease != null && matchesOwner(activeLease, ctx.sessionId(), ctx.leaseToken())) {
                return activeLease.leaseId;
            }
            return 0L;
        }
    }

    private void fireLeaseExpiryHooks(long expiredLeaseId) {
        for (LongConsumer hook : leaseExpiryHooks) {
            try {
                hook.accept(expiredLeaseId);
            } catch (Throwable ignored) {
            }
        }
    }

    private static boolean matchesOwner(ActiveLease lease, String sessionId, String token) {
        if (lease == null || sessionId == null || token == null) return false;
        return constantTimeEquals(lease.sessionId, sessionId) && constantTimeEquals(lease.token, token);
    }

    private static long clampTtl(long requestedTtlMs) {
        if (requestedTtlMs <= 0L) return DEFAULT_LEASE_TTL_MS;
        return Math.max(MIN_LEASE_TTL_MS, Math.min(MAX_LEASE_TTL_MS, requestedTtlMs));
    }

    private String generateToken() {
        byte[] bytes = new byte[16];
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    private static String maskSession(String sessionId) {
        if (sessionId == null || sessionId.length() <= 8) return "***";
        return sessionId.substring(0, 4) + "..." + sessionId.substring(sessionId.length() - 4);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int res = 0;
        for (int i = 0; i < a.length(); i++) {
            res |= a.charAt(i) ^ b.charAt(i);
        }
        return res == 0;
    }
}