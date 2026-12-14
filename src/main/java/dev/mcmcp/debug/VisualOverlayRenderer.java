package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.SafetyGuard;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.class_12178;
import net.minecraft.class_12179;
import net.minecraft.class_12180;
import net.minecraft.class_12187;
import net.minecraft.class_238;
import net.minecraft.class_243;
import net.minecraft.class_2960;
import net.minecraft.class_310;
import net.minecraft.class_332;
import net.minecraft.class_9779;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

public final class VisualOverlayRenderer {
    public enum ShapeType { BOX, LINE, ARROW, POINT, TEXT3D }

    public record ShapeOverlay(
            String id,
            ShapeType type,
            double x1, double y1, double z1,
            double x2, double y2, double z2,
            String text,
            int argbColor,
            int fillColor,
            float width,
            boolean alwaysOnTop,
            long expiresAtMs
    ) {}

    public record HudEntry(
            String id,
            String text,
            int argbColor,
            long expiresAtMs
    ) {}

    private final Map<String, ShapeOverlay> shapes = new ConcurrentHashMap<>();
    private final Map<String, HudEntry> hudLines = new ConcurrentHashMap<>();
    private final McpConfig config;
    private final SafetyGuard safetyGuard;
    private final IntSupplier activeScriptCountSupplier;

    public VisualOverlayRenderer(McpConfig config, SafetyGuard safetyGuard, IntSupplier activeScriptCountSupplier) {
        this.config = config;
        this.safetyGuard = safetyGuard;
        this.activeScriptCountSupplier = activeScriptCountSupplier;
    }

    public void register() {
        WorldRenderEvents.END_EXTRACTION.register(ctx -> render3DOverlays());
        HudElementRegistry.addLast(
                class_2960.method_60655("mcmcp", "debug_hud"),
                this::renderHud
        );
    }

    public JsonObject setOverlay(JsonObject args) {
        String id = JsonUtil.getString(args, "id", "ov_" + System.nanoTime());
        String typeStr = JsonUtil.getString(args, "type", "box").toUpperCase();
        long durationMs = JsonUtil.getInt(args, "durationMs", 15000);
        long expiresAt = durationMs <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + durationMs;
        int color = parseColor(JsonUtil.getString(args, "color", "#FF00E5FF"), 0xFF00E5FF);
        int fill = parseColor(JsonUtil.getString(args, "fillColor", "#3300E5FF"), 0x00000000);
        float width = JsonUtil.getFloat(args, "width", 2.0f);
        boolean alwaysOnTop = JsonUtil.getBool(args, "alwaysOnTop", true);

        if ("HUD".equals(typeStr) || "HUD_TEXT".equals(typeStr)) {
            String text = JsonUtil.getString(args, "text", "");
            hudLines.put(id, new HudEntry(id, text, color, expiresAt));
            JsonObject res = JsonUtil.ok("HUD overlay updated");
            res.addProperty("id", id);
            return res;
        }

        ShapeType type = switch (typeStr) {
            case "LINE" -> ShapeType.LINE;
            case "ARROW" -> ShapeType.ARROW;
            case "POINT" -> ShapeType.POINT;
            case "TEXT", "LABEL", "TEXT3D" -> ShapeType.TEXT3D;
            default -> ShapeType.BOX;
        };

        double x1 = JsonUtil.getDouble(args, "x", JsonUtil.getDouble(args, "minX", JsonUtil.getDouble(args, "x1", 0)));
        double y1 = JsonUtil.getDouble(args, "y", JsonUtil.getDouble(args, "minY", JsonUtil.getDouble(args, "y1", 0)));
        double z1 = JsonUtil.getDouble(args, "z", JsonUtil.getDouble(args, "minZ", JsonUtil.getDouble(args, "z1", 0)));
        double x2 = JsonUtil.getDouble(args, "maxX", JsonUtil.getDouble(args, "x2", x1 + 1.0));
        double y2 = JsonUtil.getDouble(args, "maxY", JsonUtil.getDouble(args, "y2", y1 + 1.0));
        double z2 = JsonUtil.getDouble(args, "maxZ", JsonUtil.getDouble(args, "z2", z1 + 1.0));
        String text = JsonUtil.getString(args, "text", "");

        if (!args.has("fillColor") && type == ShapeType.BOX) {
            fill = (color & 0x00FFFFFF) | 0x33000000;
        }

        shapes.put(id, new ShapeOverlay(id, type, x1, y1, z1, x2, y2, z2, text, color, fill, width, alwaysOnTop, expiresAt));
        JsonObject res = JsonUtil.ok("3D overlay set");
        res.addProperty("id", id);
        res.addProperty("type", type.name());
        res.addProperty("activeShapes", shapes.size());
        return res;
    }

    public JsonObject clearOverlay(JsonObject args) {
        String id = JsonUtil.getString(args, "id", "");
        if (!id.isEmpty()) {
            boolean removed = shapes.remove(id) != null || hudLines.remove(id) != null;
            JsonObject res = JsonUtil.ok(removed ? "Removed overlay " + id : "Overlay not found: " + id);
            res.addProperty("removed", removed);
            return res;
        }
        int total = shapes.size() + hudLines.size();
        shapes.clear();
        hudLines.clear();
        JsonObject res = JsonUtil.ok("Cleared all overlays");
        res.addProperty("cleared", total);
        return res;
    }

    public void clearAll() {
        shapes.clear();
        hudLines.clear();
    }

    public JsonObject listOverlays() {
        pruneExpired();
        JsonArray arr = new JsonArray();
        for (ShapeOverlay s : shapes.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", s.id());
            o.addProperty("type", s.type().name());
            o.addProperty("text", s.text());
            arr.add(o);
        }
        for (HudEntry h : hudLines.values()) {
            JsonObject o = new JsonObject();
            o.addProperty("id", h.id());
            o.addProperty("type", "HUD");
            o.addProperty("text", h.text());
            arr.add(o);
        }
        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("count", arr.size());
        res.add("overlays", arr);
        return res;
    }

    private void pruneExpired() {
        long now = System.currentTimeMillis();
        shapes.entrySet().removeIf(e -> e.getValue().expiresAtMs() < now);
        hudLines.entrySet().removeIf(e -> e.getValue().expiresAtMs() < now);
    }

    private void render3DOverlays() {
        if (shapes.isEmpty()) return;
        pruneExpired();
        if (shapes.isEmpty()) return;

        class_310 mc = class_310.method_1551();
        if (mc.field_1687 == null || mc.field_1769 == null) return;

        try (class_12180.class_12181 ignored = mc.field_1769.method_75414()) {
            for (ShapeOverlay s : shapes.values()) {
                class_12178 props = switch (s.type()) {
                    case BOX -> {
                        class_238 box = new class_238(
                                Math.min(s.x1(), s.x2()), Math.min(s.y1(), s.y2()), Math.min(s.z1(), s.z2()),
                                Math.max(s.x1(), s.x2()), Math.max(s.y1(), s.y2()), Math.max(s.z1(), s.z2())
                        );
                        class_12179 style = (s.fillColor() >>> 24) > 0
                                ? class_12179.method_75537(s.argbColor(), s.width(), s.fillColor())
                                : class_12179.method_75536(s.argbColor(), s.width());
                        yield class_12180.method_75541(box, style);
                    }
                    case LINE -> class_12180.method_75546(new class_243(s.x1(), s.y1(), s.z1()), new class_243(s.x2(), s.y2(), s.z2()), s.argbColor(), s.width());
                    case ARROW -> class_12180.method_75556(new class_243(s.x1(), s.y1(), s.z1()), new class_243(s.x2(), s.y2(), s.z2()), s.argbColor(), s.width());
                    case POINT -> class_12180.method_75544(new class_243(s.x1(), s.y1(), s.z1()), s.argbColor(), Math.max(4.0f, s.width() * 3.0f));
                    case TEXT3D -> class_12180.method_75551(
                            s.text().isEmpty() ? s.id() : s.text(),
                            new class_243(s.x1(), s.y1(), s.z1()),
                            class_12187.class_12188.method_75566(s.argbColor()).method_75565(Math.max(0.2f, s.width() * 0.25f))
                    );
                };
                if (props != null && s.alwaysOnTop()) {
                    props.method_75533();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private void renderHud(class_332 graphics, class_9779 deltaTracker) {
        class_310 mc = class_310.method_1551();
        if (mc.field_1772 == null || mc.field_1690.field_1842) return;
        pruneExpired();

        int y = 6;
        if (config.showHudStatus) {
            boolean killed = safetyGuard.isKillSwitchActive();
            int scripts = activeScriptCountSupplier.getAsInt();
            String badge = killed
                    ? "MCP :" + config.port + " [KILLED]"
                    : "MCP :" + config.port + (scripts > 0 ? " | Scripts:" + scripts : "") + (shapes.isEmpty() ? "" : " | 3D:" + shapes.size());
            int bg = killed ? 0xAA661111 : 0x8811161F;
            int fg = killed ? 0xFFFF6B6B : 0xFF5CE1E6;
            int w = mc.field_1772.method_1727(badge);
            graphics.method_25294(4, y - 2, 4 + w + 8, y + 10, bg);
            graphics.method_51433(mc.field_1772, badge, 8, y, fg, true);
            y += 14;
        }

        if (!hudLines.isEmpty()) {
            List<HudEntry> entries = new ArrayList<>(hudLines.values());
            for (HudEntry h : entries) {
                if (h.text() == null || h.text().isEmpty()) continue;
                int w = mc.field_1772.method_1727(h.text());
                graphics.method_25294(4, y - 2, 4 + w + 8, y + 10, 0x880B0F17);
                graphics.method_51433(mc.field_1772, h.text(), 8, y, h.argbColor(), true);
                y += 12;
            }
        }
    }

    public static int parseColor(String hex, int fallback) {
        if (hex == null || hex.isBlank()) return fallback;
        String clean = hex.trim();
        if (clean.startsWith("#")) clean = clean.substring(1);
        if (clean.startsWith("0x") || clean.startsWith("0X")) clean = clean.substring(2);
        try {
            long val = Long.parseLong(clean, 16);
            if (clean.length() <= 6) {
                return (int) (0xFF000000L | val);
            }
            return (int) val;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}