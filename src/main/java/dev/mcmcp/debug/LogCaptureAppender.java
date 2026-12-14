package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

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
    private final AtomicLong nextId = new AtomicLong(1);
    private volatile boolean attached = false;

    public LogCaptureAppender(int maxEntries) {
        super(APPENDER_NAME, null, null, true, Property.EMPTY_ARRAY);
        this.maxEntries = Math.max(100, maxEntries);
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
        LogEntry entry = new LogEntry(
                nextId.getAndIncrement(),
                event.getTimeMillis(),
                event.getLevel() != null ? event.getLevel().name() : "INFO",
                event.getLoggerName() != null ? event.getLoggerName() : "",
                event.getThreadName() != null ? event.getThreadName() : "",
                msg,
                throwableStr
        );
        synchronized (buffer) {
            while (buffer.size() >= maxEntries) {
                buffer.removeFirst();
            }
            buffer.addLast(entry);
        }
    }

    public JsonObject query(String minLevel, String loggerFilter, String regexFilter, long sinceId, int limit, boolean includeErrorsOnly) {
        int safeLimit = Math.max(1, Math.min(limit <= 0 ? 100 : limit, 500));
        int minRank = levelRank(includeErrorsOnly ? "WARN" : minLevel);
        String loggerLower = (loggerFilter == null || loggerFilter.isBlank()) ? null : loggerFilter.toLowerCase(Locale.ROOT);
        Pattern pattern = (regexFilter == null || regexFilter.isBlank()) ? null : Pattern.compile(regexFilter, Pattern.CASE_INSENSITIVE);

        JsonArray items = new JsonArray();
        int totalMatched = 0;
        long latestId = 0;
        int bufferedCount;

        synchronized (buffer) {
            bufferedCount = buffer.size();
            if (!buffer.isEmpty()) {
                latestId = buffer.peekLast().id();
            }
            // Iterate newest-last in order, collect matching tail
            Deque<LogEntry> matched = new ArrayDeque<>();
            for (LogEntry e : buffer) {
                if (e.id() <= sinceId) continue;
                if (levelRank(e.level()) < minRank) continue;
                if (loggerLower != null && !e.logger().toLowerCase(Locale.ROOT).contains(loggerLower)) continue;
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
                items.add(e.toJson());
            }
        }

        JsonObject res = new JsonObject();
        res.addProperty("attached", attached);
        res.addProperty("buffered", bufferedCount);
        res.addProperty("latestId", latestId);
        res.addProperty("matched", totalMatched);
        res.addProperty("returned", items.size());
        res.add("entries", items);
        return res;
    }

    public void clear() {
        synchronized (buffer) {
            buffer.clear();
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