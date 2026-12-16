package dev.mcmcp.core;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

public final class BufferIntegrity {
    private BufferIntegrity() {}

    public record BufferSnapshot(
            long latestId,
            Long oldestId,
            long bufferEpoch,
            long evictedCount,
            int capacity,
            int buffered
    ) {}

    public record GapReport(
            boolean bufferGap,
            String gapReason,
            Long missingFrom,
            Long missingTo
    ) {
        public static final GapReport NONE = new GapReport(false, null, null, null);
    }

    public static GapReport evaluateGap(BufferSnapshot snap, long sinceId, Long expectedEpoch) {
        if (snap == null) return GapReport.NONE;
        if (expectedEpoch != null && expectedEpoch != snap.bufferEpoch()) {
            return new GapReport(true, "explicit_clear", null, null);
        }
        if (sinceId < 0L) {
            return GapReport.NONE;
        }
        if (snap.oldestId() != null && snap.oldestId() > sinceId + 1L) {
            return new GapReport(true, "ring_overflow", sinceId + 1L, snap.oldestId() - 1L);
        }
        if (snap.oldestId() == null && snap.latestId() > sinceId) {
            return new GapReport(true, "empty_after_advance", sinceId + 1L, snap.latestId());
        }
        return GapReport.NONE;
    }

    public static void attachMetadata(JsonObject out, BufferSnapshot snap, GapReport gap) {
        if (out == null || snap == null) return;
        out.addProperty("buffered", snap.buffered());
        out.addProperty("capacity", snap.capacity());
        out.addProperty("latestId", snap.latestId());
        if (snap.oldestId() != null) {
            out.addProperty("oldestId", snap.oldestId());
        } else {
            out.add("oldestId", JsonNull.INSTANCE);
        }
        out.addProperty("bufferEpoch", snap.bufferEpoch());
        out.addProperty("evictedCount", snap.evictedCount());
        attachGap(out, gap);
    }

    public static void attachChatMetadata(JsonObject out, BufferSnapshot snap, GapReport gap) {
        if (out == null || snap == null) return;
        out.addProperty("latestChatSeq", snap.latestId());
        if (snap.oldestId() != null) {
            out.addProperty("oldestChatSeq", snap.oldestId());
        } else {
            out.add("oldestChatSeq", JsonNull.INSTANCE);
        }
        out.addProperty("chatBuffered", snap.buffered());
        out.addProperty("chatCapacity", snap.capacity());
        out.addProperty("bufferEpoch", snap.bufferEpoch());
        out.addProperty("evictedCount", snap.evictedCount());
        attachGap(out, gap);
    }

    public static void attachGap(JsonObject out, GapReport gap) {
        GapReport safe = gap != null ? gap : GapReport.NONE;
        out.addProperty("bufferGap", safe.bufferGap());
        if (safe.bufferGap()) {
            if (safe.gapReason() != null) out.addProperty("gapReason", safe.gapReason());
            if (safe.missingFrom() != null) out.addProperty("missingFrom", safe.missingFrom());
            if (safe.missingTo() != null) out.addProperty("missingTo", safe.missingTo());
        }
    }
}