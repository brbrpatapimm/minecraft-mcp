package dev.mcmcp.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import dev.mcmcp.core.SafetyGuard;
import dev.mcmcp.scan.HudContextScanner;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;

import java.util.List;
import java.util.Locale;

/**
 * Inspects and interacts with non-container & mod Screen widgets (buttons, text fields, sliders)
 * safely on the Minecraft main thread, guarded by allowUiControl + allowInputSimulation + Kill Switch.
 */
public final class ScreenUiController {
    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SafetyGuard safetyGuard;

    public ScreenUiController(McpConfig config, MainThreadDispatcher dispatcher, SafetyGuard safetyGuard) {
        this.config = config;
        this.dispatcher = dispatcher;
        this.safetyGuard = safetyGuard;
    }

    public JsonObject handle(JsonObject args) {
        String action = JsonUtil.getString(args, "action", "inspect").toLowerCase(Locale.ROOT).trim();
        return switch (action) {
            case "inspect", "get_ui" -> inspectUi();
            case "click_widget", "click" -> clickWidget(
                    args.has("index") && !args.get("index").isJsonNull() ? args.get("index").getAsInt() : null,
                    JsonUtil.getString(args, "text", ""),
                    JsonUtil.getInt(args, "button", 0)
            );
            case "set_text_field", "set_text" -> setTextField(
                    args.has("index") && !args.get("index").isJsonNull() ? args.get("index").getAsInt() : null,
                    JsonUtil.getString(args, "text", ""),
                    JsonUtil.getString(args, "value", "")
            );
            case "close_screen", "close" -> closeScreen();
            default -> JsonUtil.error(
                    "Unknown screen_ui action: '" + action + "'.",
                    "Valid actions: inspect, click_widget, set_text_field, close_screen."
            );
        };
    }

    public JsonObject inspectUi() {
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("allowUiControl", config.allowUiControl);
            if (screen == null) {
                res.addProperty("hasScreen", false);
                return res;
            }
            res.addProperty("hasScreen", true);
            res.addProperty("screenClass", screen.getClass().getName());
            res.addProperty("simpleName", screen.getClass().getSimpleName());
            res.addProperty("title", screen.getTitle() != null ? HudContextScanner.sanitizeText(screen.getTitle().getString()) : "");
            res.addProperty("width", screen.width);
            res.addProperty("height", screen.height);

            JsonArray widgets = new JsonArray();
            List<? extends GuiEventListener> children = screen.children();
            for (int i = 0; i < children.size(); i++) {
                GuiEventListener child = children.get(i);
                JsonObject w = new JsonObject();
                w.addProperty("index", i);
                w.addProperty("simpleName", child.getClass().getSimpleName());
                w.addProperty("focused", child.isFocused());
                if (child instanceof AbstractWidget aw) {
                    String kind = "widget";
                    if (aw instanceof EditBox) kind = "edit_box";
                    else if (aw instanceof AbstractSliderButton) kind = "slider";
                    else if (aw instanceof AbstractButton) kind = "button";
                    w.addProperty("kind", kind);
                    w.addProperty("text", aw.getMessage() != null ? HudContextScanner.sanitizeText(aw.getMessage().getString()) : "");
                    w.addProperty("x", aw.getX());
                    w.addProperty("y", aw.getY());
                    w.addProperty("width", aw.getWidth());
                    w.addProperty("height", aw.getHeight());
                    w.addProperty("active", aw.active);
                    w.addProperty("visible", aw.visible);
                    if (aw instanceof EditBox eb) {
                        w.addProperty("value", eb.getValue());
                        w.addProperty("editable", eb.isActive());
                    }
                } else {
                    w.addProperty("kind", "listener");
                }
                widgets.add(w);
            }
            res.addProperty("widgetCount", widgets.size());
            res.add("widgets", widgets);
            return res;
        });
    }

    public JsonObject clickWidget(Integer index, String textQuery, int button) {
        requireUiControlAllowed();
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            if (screen == null) {
                throw new IllegalStateException("No Screen is currently open.");
            }
            String beforeScreen = screen.getClass().getSimpleName();
            String beforeTitle = screen.getTitle() != null ? HudContextScanner.sanitizeText(screen.getTitle().getString()) : "";

            List<? extends GuiEventListener> children = screen.children();
            int targetIdx = -1;
            AbstractWidget target = null;

            if (index != null) {
                if (index < 0 || index >= children.size()) {
                    throw new IllegalArgumentException("Widget index out of range: " + index + " (0.." + (children.size() - 1) + ")");
                }
                if (children.get(index) instanceof AbstractWidget aw) {
                    targetIdx = index;
                    target = aw;
                } else {
                    throw new IllegalArgumentException("Child at index " + index + " is not an AbstractWidget.");
                }
            } else if (textQuery != null && !textQuery.isBlank()) {
                String q = textQuery.toLowerCase(Locale.ROOT).trim();
                for (int i = 0; i < children.size(); i++) {
                    if (children.get(i) instanceof AbstractWidget aw && aw.visible) {
                        String msg = aw.getMessage() != null ? HudContextScanner.sanitizeText(aw.getMessage().getString()) : "";
                        if (msg.toLowerCase(Locale.ROOT).contains(q)) {
                            targetIdx = i;
                            target = aw;
                            break;
                        }
                    }
                }
                if (target == null) {
                    throw new IllegalArgumentException("No visible widget matched text '" + textQuery + "'.");
                }
            } else {
                throw new IllegalArgumentException("Provide either 'index' or 'text' to click_widget.");
            }

            if (!target.visible || !target.active) {
                throw new IllegalStateException("Widget #" + targetIdx + " is not clickable (visible=" + target.visible + ", active=" + target.active + ").");
            }

            double cx = target.getX() + target.getWidth() / 2.0;
            double cy = target.getY() + target.getHeight() / 2.0;
            int safeBtn = Math.max(0, Math.min(button, 2));
            MouseButtonEvent clickEv = new MouseButtonEvent(cx, cy, new MouseButtonInfo(safeBtn, 0));
            boolean handled = screen.mouseClicked(clickEv, false);
            screen.mouseReleased(clickEv);

            String afterScreen = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
            String afterTitle = (mc.screen != null && mc.screen.getTitle() != null)
                    ? HudContextScanner.sanitizeText(mc.screen.getTitle().getString()) : "";

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("action", "click_widget");
            res.addProperty("widgetIndex", targetIdx);
            res.addProperty("widgetText", target.getMessage() != null ? HudContextScanner.sanitizeText(target.getMessage().getString()) : "");
            res.addProperty("handled", handled);
            JsonObject receipt = new JsonObject();
            receipt.addProperty("beforeScreen", beforeScreen);
            receipt.addProperty("afterScreen", afterScreen);
            receipt.addProperty("screenChanged", !beforeScreen.equals(afterScreen) || !beforeTitle.equals(afterTitle));
            if (!afterTitle.isEmpty()) receipt.addProperty("afterTitle", afterTitle);
            res.add("receipt", receipt);
            return res;
        });
    }

    public JsonObject setTextField(Integer index, String textQuery, String value) {
        requireUiControlAllowed();
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            if (screen == null) {
                throw new IllegalStateException("No Screen is currently open.");
            }
            List<? extends GuiEventListener> children = screen.children();
            int targetIdx = -1;
            EditBox target = null;

            if (index != null) {
                if (index < 0 || index >= children.size() || !(children.get(index) instanceof EditBox eb)) {
                    throw new IllegalArgumentException("No EditBox found at widget index " + index);
                }
                targetIdx = index;
                target = eb;
            } else {
                String q = textQuery == null ? "" : textQuery.toLowerCase(Locale.ROOT).trim();
                for (int i = 0; i < children.size(); i++) {
                    if (children.get(i) instanceof EditBox eb && eb.visible) {
                        String msg = eb.getMessage() != null ? HudContextScanner.sanitizeText(eb.getMessage().getString()) : "";
                        if (q.isEmpty() || msg.toLowerCase(Locale.ROOT).contains(q) || eb.getValue().toLowerCase(Locale.ROOT).contains(q)) {
                            targetIdx = i;
                            target = eb;
                            break;
                        }
                    }
                }
                if (target == null) {
                    throw new IllegalArgumentException("No visible EditBox matched query '" + textQuery + "'.");
                }
            }

            String beforeValue = target.getValue();
            screen.setFocused(target);
            target.setFocused(true);
            target.setValue(value == null ? "" : value);

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("action", "set_text_field");
            res.addProperty("widgetIndex", targetIdx);
            res.addProperty("beforeValue", beforeValue);
            res.addProperty("afterValue", target.getValue());
            return res;
        });
    }

    public JsonObject closeScreen() {
        requireUiControlAllowed();
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            String before = mc.screen != null ? mc.screen.getClass().getSimpleName() : "none";
            if (mc.screen != null) {
                mc.setScreen(null);
            }
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("action", "close_screen");
            res.addProperty("beforeScreen", before);
            res.addProperty("afterScreen", mc.screen != null ? mc.screen.getClass().getSimpleName() : "none");
            return res;
        });
    }

    private void requireUiControlAllowed() {
        if (safetyGuard.isKillSwitchActive()) {
            throw new IllegalStateException("UI control blocked: MCP Kill Switch is active (press F9 to resume).");
        }
        if (!config.allowInputSimulation || !config.allowUiControl) {
            throw new IllegalStateException("UI control is disabled in config/mcmcp.json (allowUiControl=" + config.allowUiControl + ", allowInputSimulation=" + config.allowInputSimulation + ").");
        }
    }
}