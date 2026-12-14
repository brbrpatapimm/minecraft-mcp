package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import java.util.List;
import net.minecraft.class_1703;
import net.minecraft.class_1735;
import net.minecraft.class_310;
import net.minecraft.class_339;
import net.minecraft.class_342;
import net.minecraft.class_364;
import net.minecraft.class_437;
import net.minecraft.class_465;

public final class GuiInspector {
    private final MainThreadDispatcher dispatcher;

    public GuiInspector(MainThreadDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    public JsonObject inspectGui(JsonObject args) {
        boolean includeEmptySlots = JsonUtil.getBool(args, "includeEmptySlots", false);

        return dispatcher.call(() -> {
            class_310 mc = class_310.method_1551();
            class_437 screen = mc.field_1755;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("windowWidth", mc.method_22683().method_4486());
            res.addProperty("windowHeight", mc.method_22683().method_4502());
            res.addProperty("guiScale", mc.method_22683().method_4495());

            if (screen == null) {
                res.addProperty("hasScreen", false);
                return res;
            }

            res.addProperty("hasScreen", true);
            res.addProperty("class", screen.getClass().getName());
            res.addProperty("simpleName", screen.getClass().getSimpleName());
            res.addProperty("title", screen.method_25440() != null ? screen.method_25440().getString() : "");
            res.addProperty("width", screen.field_22789);
            res.addProperty("height", screen.field_22790);

            JsonArray widgets = new JsonArray();
            List<? extends class_364> children = screen.method_25396();
            for (int i = 0; i < children.size(); i++) {
                class_364 child = children.get(i);
                JsonObject w = new JsonObject();
                w.addProperty("index", i);
                w.addProperty("class", child.getClass().getName());
                w.addProperty("simpleName", child.getClass().getSimpleName());
                w.addProperty("focused", child.method_25370());

                if (child instanceof class_339 aw) {
                    w.addProperty("isWidget", true);
                    w.addProperty("message", aw.method_25369() != null ? aw.method_25369().getString() : "");
                    w.addProperty("x", aw.method_46426());
                    w.addProperty("y", aw.method_46427());
                    w.addProperty("width", aw.method_25368());
                    w.addProperty("height", aw.method_25364());
                    w.addProperty("active", aw.field_22763);
                    w.addProperty("visible", aw.field_22764);
                    if (aw instanceof class_342 eb) {
                        w.addProperty("editBoxValue", eb.method_1882());
                    }
                } else {
                    w.addProperty("isWidget", false);
                }
                widgets.add(w);
            }
            res.add("widgets", widgets);

            if (screen instanceof class_465<?> containerScreen) {
                class_1703 menu = containerScreen.method_17577();
                JsonObject container = new JsonObject();
                container.addProperty("containerId", menu.field_7763);
                container.addProperty("menuClass", menu.getClass().getName());
                container.addProperty("slotCount", menu.field_7761.size());
                container.add("carried", WorldScanner.serializeItemStack(menu.method_34255()));

                JsonArray slotsArr = new JsonArray();
                for (int i = 0; i < menu.field_7761.size(); i++) {
                    class_1735 slot = menu.field_7761.get(i);
                    if (!includeEmptySlots && !slot.method_7681()) continue;
                    JsonObject so = new JsonObject();
                    so.addProperty("index", i);
                    so.addProperty("containerSlot", slot.method_34266());
                    so.addProperty("x", slot.field_7873);
                    so.addProperty("y", slot.field_7872);
                    so.addProperty("active", slot.method_7682());
                    so.add("item", WorldScanner.serializeItemStack(slot.method_7677()));
                    slotsArr.add(so);
                }
                container.add("slots", slotsArr);
                res.add("container", container);
            }

            return res;
        });
    }
}