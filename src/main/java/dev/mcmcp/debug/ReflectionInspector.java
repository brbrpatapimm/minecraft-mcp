package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.mcmcp.config.McpConfig;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;
import net.minecraft.client.Minecraft;

import java.lang.annotation.Annotation;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.security.CodeSource;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ReflectionInspector {
    private static final Pattern INDEX_SEGMENT = Pattern.compile("^([^\\[]+)\\[(.+)]$");

    private final McpConfig config;
    private final MainThreadDispatcher dispatcher;
    private final SymbolResolver symbolResolver;

    public ReflectionInspector(McpConfig config, MainThreadDispatcher dispatcher) {
        this(config, dispatcher, new SymbolResolver());
    }

    public ReflectionInspector(McpConfig config, MainThreadDispatcher dispatcher, SymbolResolver symbolResolver) {
        this.config = config;
        this.dispatcher = dispatcher;
        this.symbolResolver = symbolResolver != null ? symbolResolver : new SymbolResolver();
    }

    public SymbolResolver getSymbolResolver() {
        return symbolResolver;
    }

    public JsonObject listMods(String filter) {
        String filterLower = (filter == null || filter.isBlank()) ? null : filter.toLowerCase(Locale.ROOT);
        JsonArray mods = new JsonArray();

        FabricLoader.getInstance().getAllMods().stream()
                .sorted(Comparator.comparing(m -> m.getMetadata().getId()))
                .forEach(mod -> {
                    ModMetadata meta = mod.getMetadata();
                    if (filterLower != null
                            && !meta.getId().toLowerCase(Locale.ROOT).contains(filterLower)
                            && !meta.getName().toLowerCase(Locale.ROOT).contains(filterLower)) {
                        return;
                    }
                    JsonObject o = new JsonObject();
                    o.addProperty("id", meta.getId());
                    o.addProperty("name", meta.getName());
                    o.addProperty("version", meta.getVersion().getFriendlyString());
                    o.addProperty("type", meta.getType());
                    o.addProperty("environment", meta.getEnvironment().name());
                    if (meta.getDescription() != null && !meta.getDescription().isBlank()) {
                        String desc = meta.getDescription();
                        o.addProperty("description", desc.length() > 200 ? desc.substring(0, 200) + "..." : desc);
                    }
                    JsonArray origins = new JsonArray();
                    mod.getRootPaths().forEach(p -> origins.add(p.toString()));
                    o.add("rootPaths", origins);
                    mods.add(o);
                });

        JsonObject res = new JsonObject();
        res.addProperty("totalLoaded", FabricLoader.getInstance().getAllMods().size());
        res.addProperty("returned", mods.size());
        res.add("mods", mods);
        return res;
    }

    public JsonObject inspectObject(String path, int depth, int maxCollectionItems, boolean includeStatic, boolean includeMethods) {
        if (!config.allowReflection) {
            throw new IllegalStateException("Reflection inspection is disabled in config/mcmcp.json (allowReflection=false)");
        }
        int safeDepth = Math.max(0, Math.min(depth <= 0 ? 1 : depth, 4));
        int safeMaxItems = Math.max(1, Math.min(maxCollectionItems <= 0 ? 25 : maxCollectionItems, 200));

        return dispatcher.call(() -> {
            Object target = resolvePath(path);
            JsonObject res = new JsonObject();
            res.addProperty("path", path);
            if (target == null) {
                res.addProperty("null", true);
                res.add("value", JsonNull.INSTANCE);
                return res;
            }
            if (target instanceof Class<?> clazz) {
                res.addProperty("isClass", true);
                res.addProperty("className", clazz.getName());
                res.add("staticFields", inspectClassStaticFields(clazz, safeDepth, safeMaxItems));
                if (includeMethods) {
                    res.add("methods", listMethods(clazz));
                }
                return res;
            }

            res.addProperty("className", target.getClass().getName());
            String objReadable = symbolResolver.toReadable(target.getClass().getName());
            if (objReadable != null && !objReadable.equals(target.getClass().getName())) {
                res.addProperty("readableClassName", objReadable);
            }
            String superName = target.getClass().getSuperclass() != null ? target.getClass().getSuperclass().getName() : null;
            res.addProperty("superClass", superName);
            if (superName != null) {
                String superReadable = symbolResolver.toReadable(superName);
                if (superReadable != null && !superReadable.equals(superName)) {
                    res.addProperty("readableSuperClass", superReadable);
                }
            }
            IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
            res.add("value", serializeObject(target, safeDepth, safeMaxItems, includeStatic, visited));
            if (includeMethods) {
                res.add("methods", listMethods(target.getClass()));
            }
            return res;
        });
    }

    public JsonObject inspectClass(String className, boolean includeStaticValues, boolean includeMethods) {
        if (!config.allowReflection) {
            throw new IllegalStateException("Reflection inspection is disabled in config/mcmcp.json");
        }
        return dispatcher.call(() -> {
            Class<?> cls = loadClass(className);
            JsonObject res = new JsonObject();
            res.addProperty("className", cls.getName());
            String readableCls = symbolResolver.toReadable(cls.getName());
            if (readableCls != null && !readableCls.equals(cls.getName())) {
                res.addProperty("readableClassName", readableCls);
            }
            res.addProperty("modifiers", Modifier.toString(cls.getModifiers()));
            res.addProperty("superClass", cls.getSuperclass() != null ? cls.getSuperclass().getName() : null);

            JsonArray ifaces = new JsonArray();
            for (Class<?> i : cls.getInterfaces()) {
                ifaces.add(i.getName());
            }
            res.add("interfaces", ifaces);

            JsonArray fields = new JsonArray();
            Class<?> cur = cls;
            while (cur != null && cur != Object.class) {
                for (Field f : cur.getDeclaredFields()) {
                    JsonObject fo = new JsonObject();
                    fo.addProperty("name", f.getName());
                    String readableField = symbolResolver.toReadableMember(cur.getName(), f.getName());
                    if (readableField != null && !readableField.equals(f.getName())) {
                        fo.addProperty("readableName", readableField);
                    }
                    fo.addProperty("type", f.getType().getName());
                    String readableType = symbolResolver.toReadable(f.getType().getName());
                    if (readableType != null && !readableType.equals(f.getType().getName())) {
                        fo.addProperty("readableType", readableType);
                    }
                    fo.addProperty("declaringClass", cur.getName());
                    fo.addProperty("modifiers", Modifier.toString(f.getModifiers()));
                    if (includeStaticValues && Modifier.isStatic(f.getModifiers())) {
                        try {
                            f.setAccessible(true);
                            fo.add("value", serializeObject(f.get(null), 0, 10, false, new IdentityHashMap<>()));
                        } catch (Throwable t) {
                            fo.addProperty("error", t.getClass().getSimpleName() + ": " + t.getMessage());
                        }
                    }
                    fields.add(fo);
                }
                cur = cur.getSuperclass();
            }
            res.add("fields", fields);

            if (includeMethods) {
                res.add("methods", listMethods(cls));
            }
            return res;
        });
    }

    public Object resolvePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Object path cannot be empty. Examples: 'player', 'level', 'screen', 'minecraft.options', 'class:net.minecraft.client.Minecraft'");
        }
        String path = rawPath.trim();

        // Special class:fqcn[.staticField...] syntax
        if (path.startsWith("class:")) {
            String rest = path.substring("class:".length());
            // Find the longest valid class name prefix
            String[] parts = rest.split("\\.");
            Class<?> foundClass = null;
            int consumed = 0;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) sb.append('.');
                sb.append(parts[i]);
                try {
                    foundClass = Class.forName(sb.toString(), false, Thread.currentThread().getContextClassLoader());
                    consumed = i + 1;
                } catch (ClassNotFoundException ignored) {
                }
            }
            if (foundClass == null) {
                throw new IllegalArgumentException("Class not found for path: " + rawPath);
            }
            if (consumed >= parts.length) {
                return foundClass;
            }
            // First segment after class is static field
            Object current = readFieldOrIndex(null, foundClass, parts[consumed]);
            for (int i = consumed + 1; i < parts.length; i++) {
                if (current == null) return null;
                current = readFieldOrIndex(current, current.getClass(), parts[i]);
            }
            return current;
        }

        String[] segments = path.split("\\.");
        Object current = resolveRoot(segments[0]);
        for (int i = 1; i < segments.length; i++) {
            if (current == null) return null;
            current = readFieldOrIndex(current, current.getClass(), segments[i]);
        }
        return current;
    }

    private Object resolveRoot(String rootSeg) {
        Minecraft mc = Minecraft.getInstance();
        String base = rootSeg;
        String indexKey = null;
        Matcher m = INDEX_SEGMENT.matcher(rootSeg);
        if (m.matches()) {
            base = m.group(1);
            indexKey = m.group(2);
        }

        Object obj = switch (base.toLowerCase(Locale.ROOT)) {
            case "minecraft", "mc" -> mc;
            case "player" -> mc.player;
            case "level", "world" -> mc.level;
            case "screen" -> mc.screen;
            case "options" -> mc.options;
            case "gamerenderer" -> mc.gameRenderer;
            case "levelrenderer" -> mc.levelRenderer;
            case "gamemode" -> mc.gameMode;
            case "connection" -> mc.getConnection();
            case "camera" -> mc.getCameraEntity();
            case "hitresult" -> mc.hitResult;
            case "gui" -> mc.gui;
            case "fabricloader", "loader" -> FabricLoader.getInstance();
            default -> throw new IllegalArgumentException("Unknown root '" + base + "'. Valid roots: minecraft, player, level, screen, options, gameRenderer, levelRenderer, gameMode, connection, camera, hitResult, gui, fabricLoader, or class:<FQCN>");
        };

        if (indexKey != null && obj != null) {
            return applyIndex(obj, indexKey);
        }
        return obj;
    }

    private Object readFieldOrIndex(Object target, Class<?> targetClass, String segment) {
        String fieldName = segment;
        String indexKey = null;
        Matcher m = INDEX_SEGMENT.matcher(segment);
        if (m.matches()) {
            fieldName = m.group(1);
            indexKey = m.group(2);
        }

        Field field = findField(targetClass, fieldName);
        if (field == null) {
            throw new IllegalArgumentException("Field '" + fieldName + "' not found on " + targetClass.getName());
        }
        try {
            field.setAccessible(true);
            Object val = field.get(Modifier.isStatic(field.getModifiers()) ? null : target);
            if (indexKey != null && val != null) {
                return applyIndex(val, indexKey);
            }
            return val;
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot access field '" + fieldName + "': " + e.getMessage(), e);
        }
    }

    private Object applyIndex(Object container, String key) {
        if (container instanceof Map<?, ?> map) {
            if (map.containsKey(key)) return map.get(key);
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (String.valueOf(e.getKey()).equals(key)) return e.getValue();
            }
            return null;
        }
        int idx = Integer.parseInt(key);
        if (container instanceof List<?> list) {
            return (idx >= 0 && idx < list.size()) ? list.get(idx) : null;
        }
        if (container instanceof Collection<?> col) {
            int i = 0;
            for (Object item : col) {
                if (i == idx) return item;
                i++;
            }
            return null;
        }
        if (container.getClass().isArray()) {
            int len = Array.getLength(container);
            return (idx >= 0 && idx < len) ? Array.get(container, idx) : null;
        }
        throw new IllegalArgumentException("Cannot index into type " + container.getClass().getName());
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static final Map<String, String> COMMON_CLASS_ALIASES = Map.ofEntries(
            Map.entry("minecraft", "net.minecraft.class_310"),
            Map.entry("minecraftclient", "net.minecraft.class_310"),
            Map.entry("net.minecraft.client.minecraft", "net.minecraft.class_310"),
            Map.entry("net.minecraft.client.minecraftclient", "net.minecraft.class_310"),
            Map.entry("gui", "net.minecraft.class_329"),
            Map.entry("ingamehud", "net.minecraft.class_329"),
            Map.entry("net.minecraft.client.gui.gui", "net.minecraft.class_329"),
            Map.entry("net.minecraft.client.gui.hud.ingamehud", "net.minecraft.class_329"),
            Map.entry("gamerenderer", "net.minecraft.class_757"),
            Map.entry("net.minecraft.client.renderer.gamerenderer", "net.minecraft.class_757"),
            Map.entry("guirenderer", "net.minecraft.class_11228"),
            Map.entry("net.minecraft.client.gui.render.guirenderer", "net.minecraft.class_11228"),
            Map.entry("levelrenderer", "net.minecraft.class_761"),
            Map.entry("worldrenderer", "net.minecraft.class_761"),
            Map.entry("net.minecraft.client.renderer.levelrenderer", "net.minecraft.class_761"),
            Map.entry("clientlevel", "net.minecraft.class_638"),
            Map.entry("clientworld", "net.minecraft.class_638"),
            Map.entry("net.minecraft.client.multiplayer.clientlevel", "net.minecraft.class_638"),
            Map.entry("localplayer", "net.minecraft.class_746"),
            Map.entry("clientplayerentity", "net.minecraft.class_746"),
            Map.entry("net.minecraft.client.player.localplayer", "net.minecraft.class_746"),
            Map.entry("connection", "net.minecraft.class_2535"),
            Map.entry("clientconnection", "net.minecraft.class_2535"),
            Map.entry("net.minecraft.network.connection", "net.minecraft.class_2535"),
            Map.entry("clientpacketlistener", "net.minecraft.class_634"),
            Map.entry("net.minecraft.client.multiplayer.clientpacketlistener", "net.minecraft.class_634"),
            Map.entry("options", "net.minecraft.class_315"),
            Map.entry("net.minecraft.client.options", "net.minecraft.class_315"),
            Map.entry("screen", "net.minecraft.class_437"),
            Map.entry("net.minecraft.client.gui.screens.screen", "net.minecraft.class_437"),
            Map.entry("entity", "net.minecraft.class_1297"),
            Map.entry("net.minecraft.world.entity.entity", "net.minecraft.class_1297"),
            Map.entry("livingentity", "net.minecraft.class_1309"),
            Map.entry("net.minecraft.world.entity.livingentity", "net.minecraft.class_1309"),
            Map.entry("player", "net.minecraft.class_1657"),
            Map.entry("net.minecraft.world.entity.player.player", "net.minecraft.class_1657")
    );

    private static Class<?> loadClass(String name) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        try {
            return Class.forName(name, false, cl);
        } catch (ClassNotFoundException ignored) {}

        try {
            var resolver = FabricLoader.getInstance().getMappingResolver();
            String mapped = resolver.mapClassName("intermediary", name);
            if (mapped != null && !mapped.equals(name)) {
                try {
                    return Class.forName(mapped, false, cl);
                } catch (ClassNotFoundException ignored) {}
            }
        } catch (Throwable ignored) {}

        String alias = COMMON_CLASS_ALIASES.get(name.trim().toLowerCase(Locale.ROOT));
        if (alias != null) {
            try {
                return Class.forName(alias, false, cl);
            } catch (ClassNotFoundException ignored) {}
        }
        throw new IllegalArgumentException("Class not found: " + name + " (tip: use Intermediary name like net.minecraft.class_310 or a short alias like Minecraft, Gui, GameRenderer, LevelRenderer, ClientLevel, Connection)");
    }

    private JsonObject inspectClassStaticFields(Class<?> cls, int depth, int maxItems) {
        JsonObject out = new JsonObject();
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            try {
                f.setAccessible(true);
                out.add(f.getName(), serializeObject(f.get(null), Math.max(0, depth - 1), maxItems, false, visited));
            } catch (Throwable t) {
                out.addProperty(f.getName(), "<inaccessible: " + t.getClass().getSimpleName() + ">");
            }
        }
        return out;
    }

    private JsonArray listMethods(Class<?> cls) {
        JsonArray arr = new JsonArray();
        List<String> seen = new ArrayList<>();
        Class<?> cur = cls;
        int limit = 120;
        while (cur != null && cur != Object.class && arr.size() < limit) {
            for (Method m : cur.getDeclaredMethods()) {
                if (arr.size() >= limit) break;
                StringBuilder sig = new StringBuilder();
                sig.append(Modifier.toString(m.getModifiers())).append(' ')
                        .append(m.getReturnType().getSimpleName()).append(' ')
                        .append(m.getName()).append('(');
                Class<?>[] params = m.getParameterTypes();
                for (int i = 0; i < params.length; i++) {
                    if (i > 0) sig.append(", ");
                    sig.append(params[i].getSimpleName());
                }
                sig.append(')');
                String readableMethod = symbolResolver.toReadableMember(cur.getName(), m.getName());
                if (readableMethod != null && !readableMethod.equals(m.getName())) {
                    sig.append(" [-> ").append(readableMethod).append(']');
                }
                String s = sig.toString();
                if (!seen.contains(s)) {
                    seen.add(s);
                    arr.add(s);
                }
            }
            cur = cur.getSuperclass();
        }
        return arr;
    }

    private JsonElement serializeObject(Object obj, int depth, int maxItems, boolean includeStatic, IdentityHashMap<Object, Boolean> visited) {
        if (obj == null) return JsonNull.INSTANCE;
        if (obj instanceof Number n) return new JsonPrimitive(n);
        if (obj instanceof Boolean b) return new JsonPrimitive(b);
        if (obj instanceof Character c) return new JsonPrimitive(String.valueOf(c));
        if (obj instanceof CharSequence s) {
            String str = s.toString();
            return new JsonPrimitive(str.length() > 500 ? str.substring(0, 500) + "...[truncated]" : str);
        }
        if (obj instanceof Enum<?> e) return new JsonPrimitive(e.getClass().getSimpleName() + "." + e.name());
        if (obj instanceof Class<?> c) return new JsonPrimitive("Class<" + c.getName() + ">");

        if (visited.containsKey(obj)) {
            return new JsonPrimitive("<cyclic:" + obj.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(obj)) + ">");
        }

        if (depth <= 0) {
            return new JsonPrimitive(safeToString(obj));
        }

        visited.put(obj, Boolean.TRUE);
        try {
            if (obj instanceof Collection<?> col) {
                JsonObject wrap = new JsonObject();
                wrap.addProperty("_type", col.getClass().getName());
                wrap.addProperty("size", col.size());
                JsonArray arr = new JsonArray();
                int count = 0;
                for (Object item : col) {
                    if (count >= maxItems) break;
                    arr.add(serializeObject(item, depth - 1, maxItems, false, visited));
                    count++;
                }
                wrap.add("items", arr);
                return wrap;
            }
            if (obj instanceof Map<?, ?> map) {
                JsonObject wrap = new JsonObject();
                wrap.addProperty("_type", map.getClass().getName());
                wrap.addProperty("size", map.size());
                JsonObject entries = new JsonObject();
                int count = 0;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (count >= maxItems) break;
                    entries.add(String.valueOf(e.getKey()), serializeObject(e.getValue(), depth - 1, maxItems, false, visited));
                    count++;
                }
                wrap.add("entries", entries);
                return wrap;
            }
            if (obj.getClass().isArray()) {
                int len = Array.getLength(obj);
                JsonObject wrap = new JsonObject();
                wrap.addProperty("_type", obj.getClass().getComponentType().getName() + "[]");
                wrap.addProperty("length", len);
                JsonArray arr = new JsonArray();
                int limit = Math.min(len, maxItems);
                for (int i = 0; i < limit; i++) {
                    arr.add(serializeObject(Array.get(obj, i), depth - 1, maxItems, false, visited));
                }
                wrap.add("items", arr);
                return wrap;
            }

            JsonObject out = new JsonObject();
            out.addProperty("_type", obj.getClass().getName());
            out.addProperty("_toString", safeToString(obj));
            JsonObject fieldsObj = new JsonObject();
            Class<?> cur = obj.getClass();
            int fieldCount = 0;
            while (cur != null && cur != Object.class && fieldCount < 80) {
                for (Field f : cur.getDeclaredFields()) {
                    if (fieldCount >= 80) break;
                    boolean isStatic = Modifier.isStatic(f.getModifiers());
                    if (isStatic && !includeStatic) continue;
                    String key = fieldsObj.has(f.getName()) ? (cur.getSimpleName() + "." + f.getName()) : f.getName();
                    try {
                        f.setAccessible(true);
                        Object val = f.get(isStatic ? null : obj);
                        fieldsObj.add(key, serializeObject(val, depth - 1, maxItems, false, visited));
                    } catch (Throwable t) {
                        fieldsObj.addProperty(key, "<inaccessible: " + t.getClass().getSimpleName() + ">");
                    }
                    fieldCount++;
                }
                cur = cur.getSuperclass();
            }
            out.add("fields", fieldsObj);
            return out;
        } finally {
            visited.remove(obj);
        }
    }

        public JsonObject inspectMixins(String className, boolean includeMergedMembers) {
        if (!config.allowReflection) {
            throw new IllegalStateException("Reflection inspection is disabled in config/mcmcp.json (allowReflection=false)");
        }
        if (className == null || className.isBlank()) {
            throw new IllegalArgumentException("Parameter 'className' is required.");
        }
        String requestedName = className.trim().replace('/', '.');

        return dispatcher.call(() -> {
            Class<?> resolvedCls = null;
            String loadError = null;
            try {
                resolvedCls = loadClass(requestedName);
            } catch (Throwable t) {
                loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            String dotName = resolvedCls != null ? resolvedCls.getName() : requestedName;
            String internalName = dotName.replace('.', '/');

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("requestedClass", requestedName);
            res.addProperty("targetClass", dotName);
            String readableTarget = symbolResolver.toReadable(dotName);
            if (readableTarget != null && !readableTarget.equals(dotName)) {
                res.addProperty("readableClassName", readableTarget);
            }
            res.addProperty("internalName", internalName);

            JsonArray configuredMixins = new JsonArray();
            Map<String, String> modByJarName = buildModJarIndex();

            try {
                Class<?> mixinsCls = Class.forName("org.spongepowered.asm.mixin.Mixins", false, ReflectionInspector.class.getClassLoader());
                Method getConfigs = mixinsCls.getMethod("getConfigs");
                Object configsObj = getConfigs.invoke(null);
                if (configsObj instanceof Iterable<?> configs) {
                    for (Object cfgWrapper : configs) {
                        if (cfgWrapper == null) continue;
                        String cfgName = invokeNoArgString(cfgWrapper, "getName");
                        Object rawConfig = invokeNoArg(cfgWrapper, "getConfig");
                        if (rawConfig == null) continue;
                        Field mappingField = findDeclaredField(rawConfig.getClass(), "mixinMapping");
                        if (mappingField == null) continue;
                        mappingField.setAccessible(true);
                        Object mapObj = mappingField.get(rawConfig);
                        if (!(mapObj instanceof Map<?, ?> mapping)) continue;

                        Object listObj = mapping.get(internalName);
                        if (listObj == null) listObj = mapping.get(dotName);
                        if (listObj instanceof Iterable<?> mixinInfos) {
                            for (Object info : mixinInfos) {
                                if (info == null) continue;
                                JsonObject mo = new JsonObject();
                                String mixinClass = invokeNoArgString(info, "getClassName");
                                mo.addProperty("mixinClass", mixinClass);
                                mo.addProperty("config", cfgName);
                                Object prio = invokeNoArg(info, "getPriority");
                                if (prio instanceof Number n) {
                                    mo.addProperty("priority", n.intValue());
                                }
                                String ownerMod = resolveOwnerMod(mixinClass, cfgName, modByJarName);
                                if (ownerMod != null) {
                                    mo.addProperty("ownerMod", ownerMod);
                                }
                                configuredMixins.add(mo);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                res.addProperty("configScanNote", "Mixin config inspection partial: " + t.getClass().getSimpleName() + ": " + t.getMessage());
            }

            JsonArray mergedMembers = new JsonArray();
            Map<String, JsonObject> appliedByMixin = new LinkedHashMap<>();
            int totalMergedCount = 0;
            if (resolvedCls != null) {
                res.addProperty("classLoaded", true);
                for (Method m : resolvedCls.getDeclaredMethods()) {
                    JsonObject ann = extractMixinMergedAnnotation(m.getDeclaredAnnotations(), m.getName(), "method");
                    if (ann != null) {
                        String rm = symbolResolver.toReadableMember(dotName, m.getName());
                        if (rm != null && !rm.equals(m.getName())) ann.addProperty("readableMemberName", rm);
                        totalMergedCount++;
                        recordAppliedMixin(appliedByMixin, ann, modByJarName);
                        if (includeMergedMembers) mergedMembers.add(ann);
                    }
                }
                for (Field f : resolvedCls.getDeclaredFields()) {
                    JsonObject ann = extractMixinMergedAnnotation(f.getDeclaredAnnotations(), f.getName(), "field");
                    if (ann != null) {
                        String rf = symbolResolver.toReadableMember(dotName, f.getName());
                        if (rf != null && !rf.equals(f.getName())) ann.addProperty("readableMemberName", rf);
                        totalMergedCount++;
                        recordAppliedMixin(appliedByMixin, ann, modByJarName);
                        if (includeMergedMembers) mergedMembers.add(ann);
                    }
                }
            } else {
                res.addProperty("classLoaded", false);
                res.addProperty("loadError", loadError != null ? loadError : "Class not loaded");
            }

            JsonArray appliedMixins = new JsonArray();
            for (JsonObject entry : appliedByMixin.values()) {
                appliedMixins.add(entry);
            }
            res.addProperty("configuredMixinCount", configuredMixins.size());
            res.add("configuredMixins", configuredMixins);
            res.addProperty("appliedMixinCount", appliedMixins.size());
            res.add("appliedMixins", appliedMixins);
            res.addProperty("mergedMemberCount", totalMergedCount);
            if (includeMergedMembers) {
                res.add("mergedMembers", mergedMembers);
            }
            return res;
        });
    }

    private static void recordAppliedMixin(Map<String, JsonObject> appliedByMixin, JsonObject ann, Map<String, String> modByJarName) {
        String mixinCls = JsonUtil.getString(ann, "mixinClass", "");
        if (mixinCls.isBlank()) return;
        JsonObject existing = appliedByMixin.get(mixinCls);
        if (existing == null) {
            existing = new JsonObject();
            existing.addProperty("mixinClass", mixinCls);
            if (ann.has("priority")) {
                existing.addProperty("priority", ann.get("priority").getAsInt());
            }
            String ownerMod = resolveOwnerMod(mixinCls, null, modByJarName);
            if (ownerMod != null) {
                existing.addProperty("ownerMod", ownerMod);
            }
            existing.addProperty("mergedMembers", 1);
            appliedByMixin.put(mixinCls, existing);
        } else {
            existing.addProperty("mergedMembers", existing.get("mergedMembers").getAsInt() + 1);
        }
    }

    private static JsonObject extractMixinMergedAnnotation(Annotation[] annotations, String memberName, String memberKind) {
        for (Annotation ann : annotations) {
            if (!"org.spongepowered.asm.mixin.transformer.meta.MixinMerged".equals(ann.annotationType().getName())) {
                continue;
            }
            JsonObject o = new JsonObject();
            o.addProperty("memberKind", memberKind);
            o.addProperty("memberName", memberName);
            String mixin = invokeNoArgString(ann, "mixin");
            o.addProperty("mixinClass", mixin != null ? mixin : "");
            Object prio = invokeNoArg(ann, "priority");
            if (prio instanceof Number n) {
                o.addProperty("priority", n.intValue());
            }
            return o;
        }
        return null;
    }

    private static Map<String, String> buildModJarIndex() {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                String modId = mod.getMetadata().getId();
                try {
                    if (mod.getOrigin() != null && "PATH".equals(mod.getOrigin().getKind().name())) {
                        for (var p : mod.getOrigin().getPaths()) {
                            if (p != null && p.getFileName() != null) {
                                String fileName = p.getFileName().toString().toLowerCase(Locale.ROOT);
                                if (fileName.length() >= 4 && !"/".equals(fileName) && !"\\".equals(fileName)) {
                                    map.putIfAbsent(fileName, modId);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // Nested/JiJ or synthetic origins do not expose filesystem paths
                }
            }
        } catch (Throwable ignored) {
        }
        return map;
    }

    private static String resolveOwnerMod(String mixinClass, String cfgName, Map<String, String> modByJarName) {
        if (mixinClass != null && !mixinClass.isBlank()) {
            try {
                Class<?> cls = Class.forName(mixinClass.replace('/', '.'), false, ReflectionInspector.class.getClassLoader());
                CodeSource cs = cls.getProtectionDomain() != null ? cls.getProtectionDomain().getCodeSource() : null;
                if (cs != null && cs.getLocation() != null) {
                    String rawLoc = cs.getLocation().getPath();
                    String loc;
                    try {
                        loc = java.net.URLDecoder.decode(rawLoc, java.nio.charset.StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                    } catch (Throwable ignored) {
                        loc = rawLoc.toLowerCase(Locale.ROOT);
                    }
                    loc = loc.replace('\\', '/');
                    int lastSlash = loc.lastIndexOf('/');
                    String locFile = lastSlash >= 0 ? loc.substring(lastSlash + 1) : loc;
                    if (!locFile.isEmpty()) {
                        String direct = modByJarName.get(locFile);
                        if (direct != null) {
                            return direct;
                        }
                    }
                    for (Map.Entry<String, String> e : modByJarName.entrySet()) {
                        String key = e.getKey();
                        if (key.length() >= 4 && loc.endsWith("/" + key)) {
                            return e.getValue();
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (cfgName != null) {
            String base = cfgName.toLowerCase(Locale.ROOT)
                    .replace(".client.mixins.json", "")
                    .replace(".mixins.json", "")
                    .replace("-mixins.json", "")
                    .replace(".json", "");
            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                String id = mod.getMetadata().getId();
                String idLower = id.toLowerCase(Locale.ROOT);
                if (idLower.equals(base) || base.startsWith(idLower + ".") || base.startsWith(idLower + "-") || base.startsWith(idLower + "_")) {
                    return id;
                }
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String invokeNoArgString(Object target, String methodName) {
        Object val = invokeNoArg(target, methodName);
        return val != null ? String.valueOf(val) : null;
    }

    private static Field findDeclaredField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private static String safeToString(Object obj) {
        try {
            String s = String.valueOf(obj);
            return s.length() > 240 ? s.substring(0, 240) + "..." : s;
        } catch (Throwable t) {
            return obj.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(obj));
        }
    }
}