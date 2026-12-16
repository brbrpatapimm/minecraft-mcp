package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deduplicates recurring WARN/ERROR/FATAL logs and exceptions into stable fingerprints,
 * automatically correlating each error group with recent EventMonitor events, PacketInspector
 * packets, and active screen state at the time of failure.
 */
public final class ErrorFingerprinter {

    @FunctionalInterface
    public interface ContextProvider {
        JsonObject capturePreErrorContext();
    }

    private static final Pattern UUID_PATTERN = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern HEX_ADDR_PATTERN = Pattern.compile("@[0-9a-fA-F]{4,}");
    private static final Pattern HEX_LITERAL_PATTERN = Pattern.compile("\\b0x[0-9a-fA-F]{4,}\\b");
    private static final Pattern PREFIXED_HEX_ID_PATTERN = Pattern.compile("(?<=[_:\\-])(?=[0-9a-fA-F]*\\d)[0-9a-fA-F]{6,}(?=\\b|['\"\\s,.;:)\\]])");
    private static final Pattern NUMBER_PATTERN = Pattern.compile("-?\\b\\d+(?:\\.\\d+)?\\b");
    private static final Pattern FRAME_PATTERN = Pattern.compile("^\\s*at\\s+(?:[A-Za-z0-9_.$@/\\-]+/)?([A-Za-z0-9_.$]+)\\.([A-Za-z0-9_$<>]+)\\(");
    private static final Pattern LAMBDA_SUFFIX_PATTERN = Pattern.compile("\\$\\$Lambda[\\w$/\\-]+");
    private static final Pattern EXCEPTION_HEADER_PATTERN = Pattern.compile("^\\s*(?:Caused by:\\s*)?([a-zA-Z0-9_.$]+(?:Exception|Error|Throwable|AssertionError))");

    private final int maxGroups;
    private final Map<String, ErrorGroup> groups;
    private volatile SymbolResolver symbolResolver;
    private volatile CrashAnalyzer crashAnalyzer;
    private volatile ContextProvider contextProvider;
    private long totalOccurrences = 0L;

    public ErrorFingerprinter(int maxGroups) {
        this.maxGroups = Math.max(32, maxGroups);
        this.groups = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, ErrorGroup> eldest) {
                return size() > ErrorFingerprinter.this.maxGroups;
            }
        };
    }

    public void setSymbolResolver(SymbolResolver symbolResolver) {
        this.symbolResolver = symbolResolver;
    }

    public void setCrashAnalyzer(CrashAnalyzer crashAnalyzer) {
        this.crashAnalyzer = crashAnalyzer;
    }

    public void setContextProvider(ContextProvider contextProvider) {
        this.contextProvider = contextProvider;
    }

    /**
     * Records a log entry if it is WARN/ERROR/FATAL or carries a throwable.
     * Returns the computed fingerprint, or null if skipped.
     */
    public String record(long logId, long timestampMs, String level, String logger, String thread, String message, String throwable) {
        String lvl = level != null ? level.toUpperCase(Locale.ROOT) : "INFO";
        boolean hasThrowable = throwable != null && !throwable.isBlank();
        if (!hasThrowable && !"WARN".equals(lvl) && !"ERROR".equals(lvl) && !"FATAL".equals(lvl)) {
            return null;
        }

        String exceptionClass = extractExceptionClass(throwable);
        String signatureKey = computeSignatureKey(logger, message, throwable, exceptionClass);
        String fingerprint = shortSha256(signatureKey);

        boolean shouldCaptureContext;
        ErrorGroup group;
        synchronized (groups) {
            totalOccurrences++;
            group = groups.get(fingerprint);
            if (group == null) {
                group = new ErrorGroup(fingerprint, signatureKey, lvl, logger, exceptionClass, timestampMs);
                groups.put(fingerprint, group);
                shouldCaptureContext = true;
            } else {
                // Upgrade severity if an existing WARN fingerprint later fires as ERROR/FATAL
                if (severityRank(lvl) > severityRank(group.level)) {
                    group.level = lvl;
                }
                shouldCaptureContext = group.count < 3 || (group.count & (group.count - 1)) == 0;
            }
            group.count++;
            group.lastSeenMs = timestampMs;
            group.lastLogId = logId;
            group.lastThread = thread != null ? thread : "";
            group.sampleMessage = truncate(message != null ? message : "", 500);
            if (hasThrowable && (group.sampleThrowable == null || group.sampleThrowable.isEmpty())) {
                group.sampleThrowable = truncate(throwable, 2400);
            }
        }

        // Enrich outside lock to avoid holding buffer/group lock during analysis or context peek
        if (shouldCaptureContext) {
            JsonObject ctx = null;
            ContextProvider provider = this.contextProvider;
            if (provider != null) {
                try {
                    ctx = provider.capturePreErrorContext();
                } catch (Throwable ignored) {
                }
            }
            List<String> suspects = null;
            String category = null;
            CrashAnalyzer analyzer = this.crashAnalyzer;
            if (analyzer != null && (hasThrowable || "ERROR".equals(lvl) || "FATAL".equals(lvl))) {
                try {
                    if (hasThrowable) {
                        suspects = analyzer.extractQuickSuspects(throwable);
                        category = analyzer.classifyThrowableQuick(throwable, message);
                    }
                } catch (Throwable ignored) {
                }
            }
            synchronized (groups) {
                if (ctx != null) {
                    group.lastContext = ctx;
                }
                if (suspects != null && !suspects.isEmpty()) {
                    group.suspectedMods = suspects;
                }
                if (category != null) {
                    group.category = category;
                }
            }
        }

        return fingerprint;
    }

    public JsonObject query(String minLevel, int minCount, String search, String sortBy, int limit, boolean includeContext, boolean includeThrowable) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 30 : limit, 100));
        int minRank = severityRank(minLevel);
        int safeMinCount = Math.max(1, minCount);
        String needle = (search == null || search.isBlank()) ? null : search.toLowerCase(Locale.ROOT);
        String sort = (sortBy == null || sortBy.isBlank()) ? "lastSeen" : sortBy.toLowerCase(Locale.ROOT);

        List<GroupSnapshot> snapshot;
        long totalOcc;
        int totalGrp;
        synchronized (groups) {
            snapshot = new ArrayList<>(groups.size());
            for (ErrorGroup g : groups.values()) {
                snapshot.add(g.snapshot(symbolResolver, includeContext, includeThrowable));
            }
            totalOcc = totalOccurrences;
            totalGrp = groups.size();
        }

        List<GroupSnapshot> filtered = new ArrayList<>();
        for (GroupSnapshot g : snapshot) {
            if (severityRank(g.level) < minRank) continue;
            if (g.count < safeMinCount) continue;
            if (needle != null) {
                boolean match = g.fingerprint.toLowerCase(Locale.ROOT).contains(needle)
                        || (g.logger != null && g.logger.toLowerCase(Locale.ROOT).contains(needle))
                        || (g.exceptionClass != null && g.exceptionClass.toLowerCase(Locale.ROOT).contains(needle))
                        || (g.sampleMessage != null && g.sampleMessage.toLowerCase(Locale.ROOT).contains(needle))
                        || (g.suspectedMods != null && g.suspectedMods.stream().anyMatch(m -> m.toLowerCase(Locale.ROOT).contains(needle)));
                if (!match) continue;
            }
            filtered.add(g);
        }

        if ("count".equals(sort)) {
            filtered.sort(Comparator.comparingLong((GroupSnapshot g) -> g.count).reversed()
                    .thenComparing(Comparator.comparingLong((GroupSnapshot g) -> g.lastSeenMs).reversed()));
        } else {
            filtered.sort(Comparator.comparingLong((GroupSnapshot g) -> g.lastSeenMs).reversed()
                    .thenComparing(Comparator.comparingLong((GroupSnapshot g) -> g.count).reversed()));
        }

        JsonArray arr = new JsonArray();
        int count = Math.min(filtered.size(), safeLimit);
        for (int i = 0; i < count; i++) {
            arr.add(filtered.get(i).json);
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("totalGroups", totalGrp);
        res.addProperty("totalOccurrences", totalOcc);
        res.addProperty("matched", filtered.size());
        res.addProperty("returned", arr.size());
        res.add("groups", arr);
        return res;
    }

    public JsonObject getGroupByFingerprint(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) return null;
        synchronized (groups) {
            ErrorGroup g = groups.get(fingerprint.trim());
            return g != null ? g.toJson(symbolResolver, true, true) : null;
        }
    }

    public void clear() {
        synchronized (groups) {
            groups.clear();
            totalOccurrences = 0L;
        }
    }

    public static String computeSignatureKey(String logger, String message, String throwable, String exceptionClass) {
        if (throwable != null && !throwable.isBlank()) {
            StringBuilder sb = new StringBuilder();
            sb.append(exceptionClass != null ? exceptionClass : "Throwable");
            int frames = 0;
            for (String line : throwable.split("\\R")) {
                Matcher m = FRAME_PATTERN.matcher(line);
                if (!m.find()) continue;
                String cls = LAMBDA_SUFFIX_PATTERN.matcher(m.group(1)).replaceAll("\\$\\$Lambda");
                String method = m.group(2);
                if (cls.startsWith("java.") || cls.startsWith("jdk.") || cls.startsWith("sun.")) {
                    continue;
                }
                sb.append('|').append(cls).append('#').append(method);
                if (++frames >= 3) break;
            }
            if (frames == 0) {
                sb.append('|').append(normalizeMessage(message));
            }
            return sb.toString();
        }
        String normLogger = logger != null ? logger.trim() : "";
        return normLogger + "|" + normalizeMessage(message);
    }

    public static String normalizeMessage(String message) {
        if (message == null || message.isBlank()) return "";
        String s = UUID_PATTERN.matcher(message).replaceAll("<UUID>");
        s = HEX_ADDR_PATTERN.matcher(s).replaceAll("@<HEX>");
        s = HEX_LITERAL_PATTERN.matcher(s).replaceAll("0x<HEX>");
        s = PREFIXED_HEX_ID_PATTERN.matcher(s).replaceAll("<HEX>");
        s = NUMBER_PATTERN.matcher(s).replaceAll("<N>");
        s = s.replaceAll("\\s+", " ").trim();
        return truncate(s, 180);
    }

    private static String extractExceptionClass(String throwable) {
        if (throwable == null || throwable.isBlank()) return null;
        String last = null;
        for (String line : throwable.split("\\R")) {
            Matcher m = EXCEPTION_HEADER_PATTERN.matcher(line);
            if (m.find()) {
                last = m.group(1);
            }
        }
        return last;
    }

    private static String shortSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(12);
            for (int i = 0; i < 6; i++) {
                hex.append(String.format("%02x", hash[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static int severityRank(String level) {
        if (level == null || level.isBlank()) return 0;
        return switch (level.toUpperCase(Locale.ROOT)) {
            case "WARN" -> 1;
            case "ERROR" -> 2;
            case "FATAL" -> 3;
            default -> 0;
        };
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private record GroupSnapshot(
            String fingerprint,
            String level,
            String logger,
            String exceptionClass,
            long count,
            long lastSeenMs,
            String sampleMessage,
            List<String> suspectedMods,
            JsonObject json
    ) {}

    private static final class ErrorGroup {
        final String fingerprint;
        final String signatureKey;
        String level;
        final String logger;
        final String exceptionClass;
        final long firstSeenMs;
        long lastSeenMs;
        long lastLogId;
        long count = 0L;
        String lastThread = "";
        String sampleMessage = "";
        String sampleThrowable = null;
        String category = null;
        List<String> suspectedMods = List.of();
        JsonObject lastContext = null;

        ErrorGroup(String fingerprint, String signatureKey, String level, String logger, String exceptionClass, long firstSeenMs) {
            this.fingerprint = fingerprint;
            this.signatureKey = signatureKey;
            this.level = level;
            this.logger = logger != null ? logger : "";
            this.exceptionClass = exceptionClass;
            this.firstSeenMs = firstSeenMs;
            this.lastSeenMs = firstSeenMs;
        }

        GroupSnapshot snapshot(SymbolResolver resolver, boolean includeContext, boolean includeThrowable) {
            List<String> suspectsCopy = suspectedMods != null ? List.copyOf(suspectedMods) : List.of();
            return new GroupSnapshot(
                    fingerprint,
                    level,
                    logger,
                    exceptionClass,
                    count,
                    lastSeenMs,
                    sampleMessage,
                    suspectsCopy,
                    toJson(resolver, includeContext, includeThrowable)
            );
        }

        JsonObject toJson(SymbolResolver resolver, boolean includeContext, boolean includeThrowable) {
            JsonObject o = new JsonObject();
            o.addProperty("fingerprint", fingerprint);
            o.addProperty("level", level);
            o.addProperty("count", count);
            o.addProperty("logger", logger);
            if (resolver != null) {
                String readable = resolver.toReadable(logger);
                if (readable != null && !readable.equals(logger)) {
                    o.addProperty("readableLogger", readable);
                }
            }
            if (exceptionClass != null) {
                o.addProperty("exceptionClass", exceptionClass);
            }
            if (category != null) {
                o.addProperty("category", category);
            }
            o.addProperty("firstSeenMs", firstSeenMs);
            o.addProperty("lastSeenMs", lastSeenMs);
            o.addProperty("lastLogId", lastLogId);
            o.addProperty("lastThread", lastThread);
            o.addProperty("sampleMessage", sampleMessage);
            if (suspectedMods != null && !suspectedMods.isEmpty()) {
                JsonArray sm = new JsonArray();
                for (String m : suspectedMods) sm.add(m);
                o.add("suspectedMods", sm);
            }
            if (includeThrowable && sampleThrowable != null && !sampleThrowable.isEmpty()) {
                o.addProperty("sampleThrowable", sampleThrowable);
            }
            if (includeContext && lastContext != null) {
                o.add("preErrorContext", lastContext);
            }
            return o;
        }
    }
}