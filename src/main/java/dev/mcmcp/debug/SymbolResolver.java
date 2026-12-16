package dev.mcmcp.debug;

import com.google.gson.JsonObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;

/**
 * Lightweight, lazy-loading Intermediary <-> Mojang/Readable symbolizer for Minecraft 1.21.11.
 * Zero startup overhead: ships with a compact core table of hot client classes and optionally
 * lazy-loads a Tiny v2 mapping file (config/mcmcp_mappings.tiny or .tiny.gz) on first lookup.
 */
public final class SymbolResolver {
    private static final Map<String, String> CORE_INTERMEDIARY_TO_MOJANG;
    private static final Map<String, String> CORE_MOJANG_TO_INTERMEDIARY;

    static {
        Map<String, String> map = new LinkedHashMap<>();
        // Core client runtime & rendering
        map.put("net.minecraft.class_310", "net.minecraft.client.Minecraft");
        map.put("net.minecraft.class_329", "net.minecraft.client.gui.Gui");
        map.put("net.minecraft.class_332", "net.minecraft.client.gui.GuiGraphics");
        map.put("net.minecraft.class_337", "net.minecraft.client.gui.components.BossHealthOverlay");
        map.put("net.minecraft.class_338", "net.minecraft.client.gui.components.ChatComponent");
        map.put("net.minecraft.class_345", "net.minecraft.client.gui.components.BossHealthOverlay$LerpingBossEvent");
        map.put("net.minecraft.class_437", "net.minecraft.client.gui.screens.Screen");
        map.put("net.minecraft.class_465", "net.minecraft.client.gui.screens.inventory.AbstractContainerScreen");
        map.put("net.minecraft.class_490", "net.minecraft.client.gui.screens.inventory.InventoryScreen");
        map.put("net.minecraft.class_757", "net.minecraft.client.renderer.GameRenderer");
        map.put("net.minecraft.class_761", "net.minecraft.client.renderer.LevelRenderer");
        map.put("net.minecraft.class_11228", "net.minecraft.client.gui.render.GuiRenderer");
        // World, player & entities
        map.put("net.minecraft.class_638", "net.minecraft.client.multiplayer.ClientLevel");
        map.put("net.minecraft.class_746", "net.minecraft.client.player.LocalPlayer");
        map.put("net.minecraft.class_742", "net.minecraft.client.player.AbstractClientPlayer");
        map.put("net.minecraft.class_1657", "net.minecraft.world.entity.player.Player");
        map.put("net.minecraft.class_1297", "net.minecraft.world.entity.Entity");
        map.put("net.minecraft.class_1309", "net.minecraft.world.entity.LivingEntity");
        map.put("net.minecraft.class_1661", "net.minecraft.world.entity.player.Inventory");
        map.put("net.minecraft.class_1703", "net.minecraft.world.inventory.AbstractContainerMenu");
        map.put("net.minecraft.class_1799", "net.minecraft.world.item.ItemStack");
        map.put("net.minecraft.class_2680", "net.minecraft.world.level.block.state.BlockState");
        map.put("net.minecraft.class_269", "net.minecraft.world.scores.Scoreboard");
        map.put("net.minecraft.class_266", "net.minecraft.world.scores.Objective");
        // Networking & input
        map.put("net.minecraft.class_2535", "net.minecraft.network.Connection");
        map.put("net.minecraft.class_634", "net.minecraft.client.multiplayer.ClientPacketListener");
        map.put("net.minecraft.class_636", "net.minecraft.client.multiplayer.MultiPlayerGameMode");
        map.put("net.minecraft.class_304", "net.minecraft.client.KeyMapping");
        map.put("net.minecraft.class_315", "net.minecraft.client.Options");
        map.put("net.minecraft.class_312", "net.minecraft.client.MouseHandler");
        map.put("net.minecraft.class_309", "net.minecraft.client.KeyboardHandler");
        // Audio, resources & pack loading (common in logs)
        map.put("net.minecraft.class_1140", "net.minecraft.client.sounds.SoundEngine");
        map.put("net.minecraft.class_1144", "net.minecraft.client.sounds.SoundManager");
        map.put("net.minecraft.class_3255", "net.minecraft.server.packs.PackResources");
        map.put("net.minecraft.class_3283", "net.minecraft.server.packs.repository.PackRepository");
        map.put("net.minecraft.class_3521", "net.minecraft.server.packs.DownloadQueue");
        map.put("net.minecraft.class_1060", "net.minecraft.client.renderer.texture.TextureManager");

        CORE_INTERMEDIARY_TO_MOJANG = Collections.unmodifiableMap(map);
        Map<String, String> rev = new LinkedHashMap<>();
        map.forEach((k, v) -> rev.put(v, k));
        CORE_MOJANG_TO_INTERMEDIARY = Collections.unmodifiableMap(rev);
    }

    private final Map<String, String> extraIntermediaryToNamed = new ConcurrentHashMap<>();
    private final Map<String, String> extraNamedToIntermediary = new ConcurrentHashMap<>();
    private final Map<String, String> extraMembersToNamed = new ConcurrentHashMap<>();
    private final Map<String, String> extraQualifiedMembersToNamed = new ConcurrentHashMap<>();
    private final Map<String, String> extraQualifiedNamedFieldsToIntermediary = new ConcurrentHashMap<>();
    private final Map<String, String> extraQualifiedNamedMethodsToIntermediary = new ConcurrentHashMap<>();
    private volatile boolean externalLoaded = false;
    private volatile String externalSource = "built-in-core";
    private final Path customMappingPath;

    public SymbolResolver() {
        this(null);
    }

    public SymbolResolver(Path customMappingPath) {
        this.customMappingPath = customMappingPath;
    }

    /**
     * Resolves an Intermediary class/member name to a human-readable Mojang/Yarn name if known,
     * otherwise returns null.
     */
    public String toReadable(String name) {
        if (name == null || name.isBlank()) return null;
        String normalized = name.trim().replace('/', '.');
        String core = CORE_INTERMEDIARY_TO_MOJANG.get(normalized);
        if (core != null) return core;

        ensureExternalLoaded();
        String extra = extraIntermediaryToNamed.get(normalized);
        if (extra != null) return extra;
        return extraMembersToNamed.get(normalized);
    }

    /**
     * Resolves an Intermediary field or method name using owner class scope first, then global member fallback.
     */
    public String toReadableMember(String ownerClass, String memberName) {
        if (memberName == null || memberName.isBlank()) return null;
        if (!memberName.startsWith("field_") && !memberName.startsWith("method_") && !memberName.startsWith("comp_")) {
            return null;
        }
        ensureExternalLoaded();
        if (ownerClass != null && !ownerClass.isBlank()) {
            String ownerNorm = ownerClass.trim().replace('/', '.');
            String q = extraQualifiedMembersToNamed.get(ownerNorm + "#" + memberName);
            if (q != null) return q;
        }
        return extraMembersToNamed.get(memberName);
    }

    /**
     * Resolves a readable Mojang/Yarn class name to its Intermediary class name if known.
     */
    public String toIntermediary(String name) {
        if (name == null || name.isBlank()) return null;
        String normalized = name.trim().replace('/', '.');
        String core = CORE_MOJANG_TO_INTERMEDIARY.get(normalized);
        if (core != null) return core;

        ensureExternalLoaded();
        return extraNamedToIntermediary.get(normalized);
    }

    /**
     * Resolves a readable Mojang/Yarn field name on a given owner class (Intermediary or readable) to its Intermediary field name.
     */
    public String toIntermediaryField(String ownerClass, String readableFieldName) {
        if (ownerClass == null || ownerClass.isBlank() || readableFieldName == null || readableFieldName.isBlank()) {
            return null;
        }
        ensureExternalLoaded();
        String ownerNorm = ownerClass.trim().replace('/', '.');
        String direct = extraQualifiedNamedFieldsToIntermediary.get(ownerNorm + "#" + readableFieldName);
        if (direct != null) return direct;
        String interOwner = toIntermediary(ownerNorm);
        if (interOwner != null && !interOwner.equals(ownerNorm)) {
            return extraQualifiedNamedFieldsToIntermediary.get(interOwner + "#" + readableFieldName);
        }
        return null;
    }

    /**
     * Resolves a readable Mojang/Yarn method name on a given owner class (Intermediary or readable) to candidate Intermediary method names.
     */
    public java.util.List<String> toIntermediaryMethods(String ownerClass, String readableMethodName) {
        if (ownerClass == null || ownerClass.isBlank() || readableMethodName == null || readableMethodName.isBlank()) {
            return java.util.List.of();
        }
        ensureExternalLoaded();
        String ownerNorm = ownerClass.trim().replace('/', '.');
        String raw = extraQualifiedNamedMethodsToIntermediary.get(ownerNorm + "#" + readableMethodName);
        if (raw == null) {
            String interOwner = toIntermediary(ownerNorm);
            if (interOwner != null && !interOwner.equals(ownerNorm)) {
                raw = extraQualifiedNamedMethodsToIntermediary.get(interOwner + "#" + readableMethodName);
            }
        }
        if (raw == null || raw.isEmpty()) return java.util.List.of();
        return java.util.List.of(raw.split(","));
    }

    /**
     * Formats a class/logger name as "net.minecraft.class_3255 (PackResources)" when resolvable,
     * or returns the original name untouched.
     */
    public String annotateLogger(String loggerName) {
        String readable = toReadable(loggerName);
        if (readable == null || readable.equals(loggerName)) return loggerName;
        int lastDot = readable.lastIndexOf('.');
        String simple = lastDot >= 0 ? readable.substring(lastDot + 1) : readable;
        return loggerName + " (" + simple + ")";
    }

    public JsonObject getStats() {
        ensureExternalLoaded();
        JsonObject o = new JsonObject();
        o.addProperty("source", externalSource);
        o.addProperty("coreClassCount", CORE_INTERMEDIARY_TO_MOJANG.size());
        o.addProperty("extraClassCount", extraIntermediaryToNamed.size());
        o.addProperty("extraMemberCount", extraMembersToNamed.size());
        return o;
    }

    /**
     * Alias for annotateLogger - formats a class/logger name with human-readable annotation.
     * Returns the original name unchanged if no mapping is found.
     */
    public String formatClassName(String className) {
        return annotateLogger(className);
    }

    private void ensureExternalLoaded() {
        if (externalLoaded) return;
        synchronized (this) {
            if (externalLoaded) return;
            externalLoaded = true;
            Path candidate = findMappingFile();
            if (candidate != null) {
                loadTinyV2(candidate);
            }
        }
    }

    private Path findMappingFile() {
        if (customMappingPath != null && Files.isRegularFile(customMappingPath)) {
            return customMappingPath;
        }
        // Check FabricLoader config directory first (works regardless of launcher working dir)
        try {
            Path fabricConfig = net.fabricmc.loader.api.FabricLoader.getInstance().getConfigDir();
            if (fabricConfig != null) {
                Path gz = fabricConfig.resolve("mcmcp_mappings.tiny.gz");
                if (Files.isRegularFile(gz)) return gz;
                Path plain = fabricConfig.resolve("mcmcp_mappings.tiny");
                if (Files.isRegularFile(plain)) return plain;
            }
        } catch (Throwable ignored) {
        }
        try {
            Path configDir = Path.of("config");
            Path gz = configDir.resolve("mcmcp_mappings.tiny.gz");
            if (Files.isRegularFile(gz)) return gz;
            Path plain = configDir.resolve("mcmcp_mappings.tiny");
            if (Files.isRegularFile(plain)) return plain;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * Parses a Tiny v2 file with header "tiny\t2\t0\t<ns0>\t<ns1>..." mapping intermediary -> named.
     */
    void loadTinyV2(Path file) {
        try (InputStream raw = Files.newInputStream(file);
             InputStream in = file.getFileName().toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw;
             BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {

            String header = br.readLine();
            if (header == null || !header.startsWith("tiny\t2\t")) return;
            String[] cols = header.split("\t");
            int interIdx = -1;
            int namedIdx = -1;
            for (int i = 3; i < cols.length; i++) {
                String ns = cols[i].trim();
                if ("intermediary".equals(ns)) interIdx = i - 3;
                else if ("named".equals(ns) || "mojang".equals(ns) || "yarn".equals(ns)) namedIdx = i - 3;
            }
            if (interIdx < 0 || namedIdx < 0) return;

            String currentOwnerInter = null;
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("c\t")) {
                    String[] p = line.split("\t");
                    if (p.length > 1 + Math.max(interIdx, namedIdx)) {
                        String inter = p[1 + interIdx].replace('/', '.');
                        String named = p[1 + namedIdx].replace('/', '.');
                        currentOwnerInter = inter;
                        if (!inter.isEmpty() && !named.isEmpty()) {
                            extraIntermediaryToNamed.putIfAbsent(inter, named);
                            extraNamedToIntermediary.putIfAbsent(named, inter);
                        }
                    } else {
                        currentOwnerInter = null;
                    }
                } else if (line.startsWith("\tf\t") || line.startsWith("\tm\t")) {
                    boolean isField = line.startsWith("\tf\t");
                    String[] p = line.split("\t");
                    // \t f \t desc \t ns0 \t ns1 ...
                    if (p.length > 3 + Math.max(interIdx, namedIdx)) {
                        String inter = p[3 + interIdx];
                        String named = p[3 + namedIdx];
                        if (!inter.isEmpty() && !named.isEmpty() && !inter.equals(named)) {
                            extraMembersToNamed.putIfAbsent(inter, named);
                            if (currentOwnerInter != null && !currentOwnerInter.isEmpty()) {
                                extraQualifiedMembersToNamed.putIfAbsent(currentOwnerInter + "#" + inter, named);
                                if (isField) {
                                    extraQualifiedNamedFieldsToIntermediary.putIfAbsent(currentOwnerInter + "#" + named, inter);
                                } else {
                                    extraQualifiedNamedMethodsToIntermediary.merge(
                                            currentOwnerInter + "#" + named,
                                            inter,
                                            (existing, incoming) -> {
                                                for (String part : existing.split(",")) {
                                                    if (part.equals(incoming)) return existing;
                                                }
                                                return existing + "," + incoming;
                                            }
                                    );
                                }
                            }
                        }
                    }
                }
            }
            externalSource = file.getFileName().toString();
        } catch (Throwable ignored) {
        }
    }
}