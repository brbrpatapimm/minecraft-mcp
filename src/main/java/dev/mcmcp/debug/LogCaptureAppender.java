package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.BufferIntegrity;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class LogCaptureAppender extends AbstractAppender {
    private static final String APPENDER_NAME = "McMcpLogCapture";

    public record LogEntry(
            long id,
            long timestampMs,
            String level,
            String logger,
            String thread,
            String message,
            String throwable
    ) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("timestampMs", timestampMs);
            o.addProperty("level", level);
            o.addProperty("logger", logger);
            o.addProperty("thread", thread);
            o.addProperty("message", message);
            if (throwable != null && !throwable.isEmpty()) {
                o.addProperty("throwable", throwable);
            }
            return o;
        }
    }

    private final int maxEntries;
    private final Deque<LogEntry> buffer = new ArrayDeque<>();
    private long nextId = 1L;
    private long bufferEpoch = 1L;
    private long evictedCount = 0L;
    private volatile boolean attached = false;
    private volatile SymbolResolver symbolResolver;
    private volatile ErrorFingerprinter errorFingerprinter;

    public LogCaptureAppender(int maxEntries) {
        super(APPENDER_NAME, null, null, true, Property.EMPTY_ARRAY);
        this.maxEntries = Math.max(100, maxEntries);
    }

    public void setSymbolResolver(SymbolResolver symbolResolver) {
        this.symbolResolver = symbolResolver;
    }

    public void setErrorFingerprinter(ErrorFingerprinter errorFingerprinter) {
        this.errorFingerprinter = errorFingerprinter;
    }

    public ErrorFingerprinter getErrorFingerprinter() {
        return errorFingerprinter;
    }

    public synchronized void attach() {
        if (attached) return;
        try {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            Configuration config = ctx.getConfiguration();
            this.start();
            config.addAppender(this);
            LoggerConfig root = config.getRootLogger();
            root.addAppender(this, Level.ALL, null);
            ctx.updateLoggers();
            attached = true;
        } catch (Throwable ignored) {
            // Non-Log4j2 context fallback
        }
    }

    public synchronized void detach() {
        if (!attached) return;
        try {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            Configuration config = ctx.getConfiguration();
            config.getRootLogger().removeAppender(APPENDER_NAME);
            ctx.updateLoggers();
            this.stop();
        } catch (Throwable ignored) {
        } finally {
            attached = false;
        }
    }

    @Override
    public void append(LogEvent event) {
        if (event == null) return;
        String msg = event.getMessage() != null ? event.getMessage().getFormattedMessage() : "";
        String throwableStr = null;
        Throwable thrown = event.getThrown();
        if (thrown != null) {
            StringWriter sw = new StringWriter();
            thrown.printStackTrace(new PrintWriter(sw));
            String full = sw.toString();
            throwableStr = full.length() > 4000 ? full.substring(0, 4000) + "\n...[truncated]" : full;
        }
        recordEntry(
                event.getTimeMillis(),
                event.getLevel() != null ? event.getLevel().name() : "INFO",
                event.getLoggerName() != null ? event.getLoggerName() : "",
                event.getThreadName() != null ? event.getThreadName() : "",
                msg,
                throwableStr
        );
    }

    public LogEntry recordEntry(long timestampMs, String level, String logger, String thread, String message, String throwableStr) {
        LogEntry entry;
        synchronized (buffer) {
            long id = nextId++;
            entry = new LogEntry(
                    id,
                    timestampMs,
                    level != null ? level : "INFO",
                    logger != null ? logger : "",
                    thread != null ? thread : "",
                    message != null ? message : "",
                    throwableStr
            );
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
                evictedCount++;
            }
            buffer.addLast(entry);
        }
        ErrorFingerprinter fp = this.errorFingerprinter;
        if (fp != null && (entry.throwable() != null || levelRank(entry.level()) >= 4)) {
            recordFingerprintAsyncSafe(fp, entry);
        }
        return entry;
    }

    private static void recordFingerprintAsyncSafe(ErrorFingerprinter fp, LogEntry entry) {
        try {
            fp.record(entry.id(), entry.timestampMs(), entry.level(), entry.logger(), entry.thread(), entry.message(), entry.throwable());
        } catch (Throwable ignored) {
        }
    }

    public List<LogEntry> getRecentErrorEntries(int limit, boolean requireThrowable) {
        int safe = Math.max(1, Math.min(limit <= 0 ? 10 : limit, 50));
        Deque<LogEntry> matched = new ArrayDeque<>();
        synchronized (buffer) {
            for (LogEntry e : buffer) {
                boolean hasThrowable = e.throwable() != null && !e.throwable().isBlank();
                if (requireThrowable && !hasThrowable) continue;
                if (!hasThrowable && levelRank(e.level()) < 4) continue;
                if (matched.size() >= safe) matched.removeFirst();
                matched.addLast(e);
            }
        }
        return List.copyOf(matched);
    }

    private BufferIntegrity.BufferSnapshot snapshotLocked() {
        Long oldest = buffer.isEmpty() ? null : buffer.peekFirst().id();
        return new BufferIntegrity.BufferSnapshot(Math.max(0L, nextId - 1L), oldest, bufferEpoch, evictedCount, maxEntries, buffer.size());
    }

    public JsonObject query(String minLevel, String loggerFilter, String regexFilter, long sinceId, int limit, boolean includeErrorsOnly) {
        return query(minLevel, loggerFilter, regexFilter, sinceId, limit, includeErrorsOnly, null);
    }

    public JsonObject query(String minLevel, String loggerFilter, String regexFilter, long sinceId, int limit, boolean includeErrorsOnly, Long expectedEpoch) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500));
        int minRank = levelRank(includeErrorsOnly ? "WARN" : minLevel);
        String loggerLower = (loggerFilter == null || loggerFilter.isBlank()) ? null : loggerFilter.toLowerCase(Locale.ROOT);
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);

        JsonArray items = new JsonArray();
        int totalMatched = 0;
        BufferIntegrity.BufferSnapshot snap;
        BufferIntegrity.GapReport gap;

        synchronized (buffer) {
            snap = snapshotLocked();
            gap = BufferIntegrity.evaluateGap(snap, sinceId, expectedEpoch);
            // Iterate newest-last in order, collect matching tail
            Deque<LogEntry> matched = new ArrayDeque<>();
            for (LogEntry e : buffer) {
                if (e.id() <= sinceId) continue;
                if (levelRank(e.level()) < minRank) continue;
                String formattedLogger = symbolResolver != null ? symbolResolver.formatClassName(e.logger()) : e.logger();
                if (loggerLower != null && !e.logger().toLowerCase(Locale.ROOT).contains(loggerLower)
                        && !formattedLogger.toLowerCase(Locale.ROOT).contains(loggerLower)) continue;
                if (pattern != null) {
                    boolean hit = pattern.matcher(e.message()).find()
                            || (e.throwable() != null && pattern.matcher(e.throwable()).find());
                    if (!hit) continue;
                }
                totalMatched++;
                if (matched.size() >= safeLimit) {
                    matched.removeFirst();
                }
                matched.addLast(e);
            }
            for (LogEntry e : matched) {
                JsonObject obj = e.toJson();
                if (symbolResolver != null && e.logger() != null && !e.logger().isEmpty()) {
                    obj.addProperty("logger", symbolResolver.formatClassName(e.logger()));
                }
                items.add(obj);
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("source", "live");
        res.addProperty("attached", attached);
        BufferIntegrity.attachMetadata(res, snap, gap);
        res.addProperty("matched", totalMatched);
        res.addProperty("returned", items.size());
        res.add("entries", items);
        return res;
    }

    public JsonObject readCrashReports(int limit, int maxChars) {
        Path dir = FabricLoader.getInstance().getGameDir().resolve("crash-reports");
        return readCrashReportsFromDir(dir, limit, maxChars);
    }

    public static JsonObject readCrashReportsFromDir(Path crashDir, int limit, int maxChars) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 3 : limit, 10));
        int safeChars = Math.max(500, Math.min(maxChars <= 0 ? 4000 : maxChars, 16000));
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("source", "crash_reports");
        res.addProperty("directory", crashDir.toAbsolutePath().toString());
        JsonArray reports = new JsonArray();
        if (!Files.isDirectory(crashDir)) {
            res.addProperty("count", 0);
            res.add("reports", reports);
            return res;
        }
        try (Stream<Path> stream = Files.list(crashDir)) {
            List<Path> files = stream
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".txt"))
                    .sorted(Comparator.comparingLong((Path p) -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }).reversed())
                    .limit(safeLimit)
                    .toList();
            for (Path f : files) {
                JsonObject item = new JsonObject();
                item.addProperty("file", f.getFileName().toString());
                item.addProperty("path", f.toAbsolutePath().toString());
                try {
                    item.addProperty("lastModifiedMs", Files.getLastModifiedTime(f).toMillis());
                    String content = Files.readString(f, StandardCharsets.UTF_8);
                    item.addProperty("totalChars", content.length());
                    // Extract description line if present
                    String desc = "";
                    for (String line : content.split("\\R")) {
                        if (line.startsWith("Description:")) {
                            desc = line.substring("Description:".length()).trim();
                            break;
                        }
                    }
                    if (!desc.isEmpty()) item.addProperty("description", desc);
                    if (content.length() > safeChars) {
                        item.addProperty("content", content.substring(0, safeChars) + "\n...[truncated]");
                        item.addProperty("truncated", true);
                    } else {
                        item.addProperty("content", content);
                        item.addProperty("truncated", false);
                    }
                } catch (IOException ioe) {
                    item.addProperty("error", ioe.getMessage());
                }
                reports.add(item);
            }
        } catch (IOException e) {
            res.addProperty("error", "Failed to list crash reports: " + e.getMessage());
        }
        res.addProperty("count", reports.size());
        res.add("reports", reports);
        return res;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
            bufferEpoch++;
        }
    }

    private static int levelRank(String level) {
        if (level == null || level.isBlank()) return 0;
        return switch (level.toUpperCase(Locale.ROOT)) {
            case "TRACE" -> 1;
            case "DEBUG" -> 2;
            case "INFO" -> 3;
            case "WARN" -> 4;
            case "ERROR" -> 5;
            case "FATAL" -> 6;
            default -> 0;
        };
    }
}