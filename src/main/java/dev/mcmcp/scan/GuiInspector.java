package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.Slot;

import java.util.List;

public final class GuiInspector {
    private final MainThreadDispatcher dispatcher;

    public GuiInspector(MainThreadDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    public JsonObject inspectGui(JsonObject args) {
        boolean includeEmptySlots = JsonUtil.getBool(args, "includeEmptySlots", false);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            Screen screen = mc.screen;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("windowWidth", mc.getWindow().getGuiScaledWidth());
            res.addProperty("windowHeight", mc.getWindow().getGuiScaledHeight());
            res.addProperty("guiScale", mc.getWindow().getGuiScale());

            if (screen == null) {
                res.addProperty("hasScreen", false);
                return res;
            }

            res.addProperty("hasScreen", true);
            res.addProperty("class", screen.getClass().getName());
            res.addProperty("simpleName", screen.getClass().getSimpleName());
            res.addProperty("title", screen.getTitle() != null ? screen.getTitle().getString() : "");
            res.addProperty("width", screen.width);
            res.addProperty("height", screen.height);

            JsonArray widgets = new JsonArray();
            List<? extends GuiEventListener> children = screen.children();
            for (int i = 0; i < children.size(); i++) {
                GuiEventListener child = children.get(i);
                JsonObject w = new JsonObject();
                w.addProperty("index", i);
                w.addProperty("class", child.getClass().getName());
                w.addProperty("simpleName", child.getClass().getSimpleName());
                w.addProperty("focused", child.isFocused());

                if (child instanceof AbstractWidget aw) {
                    w.addProperty("isWidget", true);
                    w.addProperty("message", aw.getMessage() != null ? aw.getMessage().getString() : "");
                    w.addProperty("x", aw.getX());
                    w.addProperty("y", aw.getY());
                    w.addProperty("width", aw.getWidth());
                    w.addProperty("height", aw.getHeight());
                    w.addProperty("active", aw.active);
                    w.addProperty("visible", aw.visible);
                    if (aw instanceof EditBox eb) {
                        w.addProperty("editBoxValue", eb.getValue());
                    }
                } else {
                    w.addProperty("isWidget", false);
                }
                widgets.add(w);
            }
            res.add("widgets", widgets);

            if (screen instanceof AbstractContainerScreen<?> containerScreen) {
                AbstractContainerMenu menu = containerScreen.getMenu();
                JsonObject container = new JsonObject();
                container.addProperty("containerId", menu.containerId);
                container.addProperty("menuClass", menu.getClass().getName());
                container.addProperty("slotCount", menu.slots.size());
                container.add("carried", WorldScanner.serializeItemStack(menu.getCarried()));

                JsonArray slotsArr = new JsonArray();
                for (int i = 0; i < menu.slots.size(); i++) {
                    Slot slot = menu.slots.get(i);
                    if (!includeEmptySlots && !slot.hasItem()) continue;
                    JsonObject so = new JsonObject();
                    so.addProperty("index", i);
                    so.addProperty("containerSlot", slot.getContainerSlot());
                    so.addProperty("x", slot.x);
                    so.addProperty("y", slot.y);
                    so.addProperty("active", slot.isActive());
                    so.add("item", WorldScanner.serializeItemStack(slot.getItem()));
                    slotsArr.add(so);
                }
                container.add("slots", slotsArr);
                res.add("container", container);
            }

            return res;
        });
    }
}