package dev.mcmcp.debug;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.core.JsonUtil;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.ModContainer;
import net.fabricmc.loader.api.metadata.ModMetadata;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Structured crash report and stacktrace analyzer for Fabric/Minecraft 1.21.11.
 * Parses root-cause exception chains, deobfuscates Intermediary symbols via SymbolResolver,
 * detects Mixin injection/conflict signatures, and ranks suspected mods with evidence.
 */
public final class CrashAnalyzer {

    public record ModDescriptor(String id, String name, String version, List<String> jarTokens, List<String> packagePrefixes) {}

    public record StackFrameInfo(
            String raw,
            String className,
            String readableClassName,
            String methodName,
            String readableMethodName,
            String sourceFile,
            int lineNumber,
            boolean mixinFrame,
            String mixinModHint,
            String matchedModId,
            boolean internalRuntime
    ) {
        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("className", className);
            if (readableClassName != null && !readableClassName.equals(className)) {
                o.addProperty("readableClassName", readableClassName);
            }
            o.addProperty("methodName", methodName);
            if (readableMethodName != null && !readableMethodName.equals(methodName)) {
                o.addProperty("readableMethodName", readableMethodName);
            }
            if (sourceFile != null && !sourceFile.isEmpty()) {
                o.addProperty("sourceFile", sourceFile);
            }
            if (lineNumber >= 0) {
                o.addProperty("lineNumber", lineNumber);
            }
            if (mixinFrame) {
                o.addProperty("mixinFrame", true);
            }
            if (mixinModHint != null && !mixinModHint.isEmpty()) {
                o.addProperty("mixinModHint", mixinModHint);
            }
            if (matchedModId != null && !matchedModId.isEmpty()) {
                o.addProperty("modId", matchedModId);
            }
            return o;
        }
    }

    public record CauseBlock(
            String exceptionClass,
            String message,
            List<StackFrameInfo> frames
    ) {}

    private static final Pattern STACK_FRAME_PATTERN = Pattern.compile(
            "^\\s*at\\s+(?:[A-Za-z0-9_.$@/\\-]+/)?([A-Za-z0-9_.$]+)\\.([A-Za-z0-9_$<>]+)\\(([^)]*)\\).*$"
    );
    private static final Pattern EXCEPTION_LINE_PATTERN = Pattern.compile(
            "^\\s*(?:Caused by:\\s*|Suppressed:\\s*)?([a-zA-Z0-9_.$]+(?:Exception|Error|Throwable|AssertionError))(?::\\s*(.*))?$"
    );
    private static final Pattern MIXIN_METHOD_HINT_PATTERN = Pattern.compile(
            "^(?:handler|redirect|modifyArg|modifyArgs|modifyVariable|modifyConstant|modifyExpressionValue|wrapOperation|wrapWithCondition|wrapMethod|inject|localvar|accessor|invoker|mixinextras\\$bridge|md[0-9a-f]{6,})\\$[a-z0-9]+\\$([a-z0-9_\\-]+)\\$(.+)$"
    );
    private static final Pattern MIXIN_APPLY_FAILED_PATTERN = Pattern.compile(
            "Mixin\\s+apply\\s+for\\s+mod\\s+([a-z0-9_\\-]+)\\s+failed\\s+([^:\\s]+):([^\\s\\->]+)(?:\\s*->\\s*([^:\\s]+))?",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern MIXIN_BRACKET_MOD_PATTERN = Pattern.compile(
            "(?:Mixin\\s*\\[|->\\s*)([^:\\s\\]]+\\.json):([^\\s\\]]+)\\s+from\\s+mod\\s+([a-z0-9_\\-]+)",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern MIXIN_TRANSFORM_TARGET_PATTERN = Pattern.compile(
            "Mixin\\s+transformation\\s+of\\s+([A-Za-z0-9_.$\\/]+)\\s+failed",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern FROM_MOD_PATTERN = Pattern.compile(
            "(?:from\\s+mod|for\\s+mod|by\\s+mod)\\s+['\"]?([a-z0-9_\\-]+)['\"]?",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SECTION_HEADER_PATTERN = Pattern.compile("^--\\s+(.+?)\\s+--$");
    private static final Pattern FILE_LINE_PATTERN = Pattern.compile("^([^:]+):(\\d+)$");

    private static final Set<String> IGNORED_MOD_IDS = Set.of(
            "minecraft", "java", "fabricloader", "mixinextras", "fabric-api", "fabric-api-base",
            "fabric-lifecycle-events-v1", "fabric-networking-api-v1", "fabric-rendering-v1",
            "fabric-events-interaction-v0", "fabric-command-api-v2", "fabric-key-binding-api-v1"
    );

    private static final List<String> RUNTIME_PREFIXES = List.of(
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "org.lwjgl.", "io.netty.", "org.apache.", "com.google.", "org.slf4j.",
            "com.mojang.", "net.minecraft.", "org.spongepowered.asm.",
            "net.fabricmc.loader.", "net.fabricmc.fabric.", "com.llamalad7.mixinextras.",
            "it.unimi.dsi."
    );

    private final SymbolResolver symbolResolver;
    private final List<ModDescriptor> overrideMods;
    private final Function<String, JsonObject> mixinInspector;

    public CrashAnalyzer(SymbolResolver symbolResolver, ReflectionInspector reflectionInspector) {
        this(symbolResolver, null, reflectionInspector != null ? (cls -> safeInspectMixins(reflectionInspector, cls)) : null);
    }

    public CrashAnalyzer(SymbolResolver symbolResolver, List<ModDescriptor> overrideMods, Function<String, JsonObject> mixinInspector) {
        this.symbolResolver = symbolResolver != null ? symbolResolver : new SymbolResolver();
        this.overrideMods = overrideMods;
        this.mixinInspector = mixinInspector;
    }

    private static JsonObject safeInspectMixins(ReflectionInspector reflection, String className) {
        try {
            return reflection.inspectMixins(className, false);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Finds and analyzes the latest crash report (or a named report) in crash-reports/.
     */
    public JsonObject analyzeLatestCrashReport(Path gameDir, String fileName, boolean includeRawExcerpt, boolean inspectAppliedMixins) {
        Path baseDir = gameDir;
        if (baseDir == null) {
            try {
                baseDir = FabricLoader.getInstance().getGameDir();
            } catch (Throwable ignored) {
                baseDir = Path.of(".");
            }
        }
        Path crashDir = baseDir.resolve("crash-reports");
        JsonObject res = new JsonObject();
        res.addProperty("crashReportsDir", crashDir.toString());

        if (!Files.isDirectory(crashDir)) {
            res.addProperty("ok", true);
            res.addProperty("found", false);
            res.addProperty("message", "No crash-reports directory found.");
            return res;
        }

        try (Stream<Path> stream = Files.list(crashDir)) {
            List<Path> files = stream
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".txt"))
                    .sorted(Comparator.comparingLong((Path p) -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }).reversed())
                    .toList();

            if (files.isEmpty()) {
                res.addProperty("ok", true);
                res.addProperty("found", false);
                res.addProperty("message", "No crash report files found.");
                return res;
            }

            Path target = files.get(0);
            if (fileName != null && !fileName.isBlank()) {
                Path matched = null;
                String needle = fileName.trim().toLowerCase(Locale.ROOT);
                for (Path f : files) {
                    if (f.getFileName().toString().toLowerCase(Locale.ROOT).equals(needle)
                            || f.getFileName().toString().toLowerCase(Locale.ROOT).contains(needle)) {
                        matched = f;
                        break;
                    }
                }
                if (matched == null) {
                    res.addProperty("ok", false);
                    res.addProperty("found", false);
                    res.addProperty("error", "Crash report matching '" + fileName + "' not found.");
                    res.addProperty("availableCount", files.size());
                    return res;
                }
                target = matched;
            }

            String content = Files.readString(target, StandardCharsets.UTF_8);
            JsonObject analysis = analyzeCrashReportText(content, target.getFileName().toString(), includeRawExcerpt, inspectAppliedMixins);
            analysis.addProperty("found", true);
            analysis.addProperty("filePath", target.toString());
            analysis.addProperty("availableCrashReports", files.size());
            try {
                analysis.addProperty("lastModifiedMs", Files.getLastModifiedTime(target).toMillis());
            } catch (IOException ignored) {
            }
            return analysis;
        } catch (IOException e) {
            res.addProperty("ok", false);
            res.addProperty("found", false);
            res.addProperty("error", "Failed to read crash reports: " + e.getMessage());
            return res;
        }
    }

    /**
     * Parses a full Minecraft crash report text into a structured diagnostic object.
     */
    public JsonObject analyzeCrashReportText(String content, String sourceName, boolean includeRawExcerpt, boolean inspectAppliedMixins) {
        String text = content != null ? content : "";
        String[] lines = text.split("\\R");

        String time = null;
        String description = null;
        String minecraftVersion = null;
        String fabricLoaderVersion = null;
        String currentSection = "header";
        List<String> sectionNames = new ArrayList<>();
        Map<String, String> systemDetails = new LinkedHashMap<>();

        for (String line : lines) {
            String trimmed = line.trim();
            Matcher sec = SECTION_HEADER_PATTERN.matcher(trimmed);
            if (sec.matches()) {
                currentSection = sec.group(1).trim();
                sectionNames.add(currentSection);
                continue;
            }
            if (time == null && trimmed.startsWith("Time:")) {
                time = trimmed.substring("Time:".length()).trim();
            } else if (description == null && trimmed.startsWith("Description:")) {
                description = trimmed.substring("Description:".length()).trim();
            } else if ("System Details".equalsIgnoreCase(currentSection)) {
                int colon = trimmed.indexOf(':');
                if (colon > 0 && colon < 40) {
                    String k = trimmed.substring(0, colon).trim();
                    String v = trimmed.substring(colon + 1).trim();
                    if ("Minecraft Version".equalsIgnoreCase(k)) {
                        minecraftVersion = v;
                        systemDetails.put("minecraftVersion", v);
                    } else if ("Operating System".equalsIgnoreCase(k)) {
                        systemDetails.put("os", v);
                    } else if ("Java Version".equalsIgnoreCase(k)) {
                        systemDetails.put("javaVersion", v);
                    } else if ("Memory".equalsIgnoreCase(k)) {
                        systemDetails.put("memory", v);
                    } else if (("Fabric Mods".equalsIgnoreCase(k) || "Mod Launcher".equalsIgnoreCase(k)) && !v.isEmpty()) {
                        systemDetails.put(k, v);
                    }
                }
                if (fabricLoaderVersion == null && trimmed.startsWith("fabricloader:")) {
                    fabricLoaderVersion = trimmed.substring("fabricloader:".length()).trim();
                }
            }
        }

        JsonObject analysis = analyzeStacktrace(text, description, inspectAppliedMixins);
        analysis.addProperty("sourceType", "crash_report");
        if (sourceName != null && !sourceName.isBlank()) {
            analysis.addProperty("fileName", sourceName);
        }
        if (time != null) analysis.addProperty("time", time);
        if (description != null) analysis.addProperty("description", description);
        if (minecraftVersion != null) analysis.addProperty("minecraftVersion", minecraftVersion);
        if (fabricLoaderVersion != null) analysis.addProperty("fabricLoaderVersion", fabricLoaderVersion);

        if (!sectionNames.isEmpty()) {
            JsonArray secs = new JsonArray();
            for (String s : sectionNames) secs.add(s);
            analysis.add("sections", secs);
        }
        if (!systemDetails.isEmpty()) {
            JsonObject sd = new JsonObject();
            systemDetails.forEach(sd::addProperty);
            analysis.add("systemDetails", sd);
        }
        if (includeRawExcerpt) {
            int cap = Math.min(text.length(), 2500);
            analysis.addProperty("rawExcerpt", text.substring(0, cap) + (text.length() > cap ? "\n...[truncated]" : ""));
        }
        return analysis;
    }

    /**
     * Parses any stacktrace or crash text into structured causes, deobfuscated frames,
     * mixin clues, ranked suspected mods, failure category, and recommendations.
     */
    public JsonObject analyzeStacktrace(String stacktraceText, String titleHint, boolean inspectAppliedMixins) {
        String text = stacktraceText != null ? stacktraceText : "";
        String[] lines = text.split("\\R");
        List<ModDescriptor> mods = loadModDescriptors();

        List<CauseBlock> causes = new ArrayList<>();
        CauseBlock currentCause = null;
        List<JsonObject> mixinClues = new ArrayList<>();
        Map<String, SuspectAccumulator> suspects = new LinkedHashMap<>();
        Set<String> targetMinecraftClasses = new LinkedHashSet<>();

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;

            // Detect explicit Mixin transformation target class (e.g. "Mixin transformation of net.minecraft.class_9976 failed")
            Matcher transformTarget = MIXIN_TRANSFORM_TARGET_PATTERN.matcher(trimmed);
            if (transformTarget.find()) {
                String targetCls = transformTarget.group(1).replace('/', '.');
                if (!targetCls.isBlank()) {
                    targetMinecraftClasses.add(targetCls);
                }
            }

            // Detect explicit Mixin apply failure messages
            Matcher mixinApply = MIXIN_APPLY_FAILED_PATTERN.matcher(trimmed);
            if (mixinApply.find()) {
                String modId = mixinApply.group(1);
                String cfg = mixinApply.group(2);
                String mixinClass = mixinApply.group(3);
                String targetCls = mixinApply.group(4);
                JsonObject clue = new JsonObject();
                clue.addProperty("type", "mixin_apply_failed");
                clue.addProperty("modId", modId);
                clue.addProperty("config", cfg);
                clue.addProperty("mixinClass", mixinClass);
                if (targetCls != null) {
                    clue.addProperty("targetClass", targetCls);
                    String readable = symbolResolver.toReadable(targetCls);
                    if (readable != null) clue.addProperty("readableTargetClass", readable);
                    targetMinecraftClasses.add(targetCls.replace('/', '.'));
                }
                addUniqueMixinClue(mixinClues, clue);
                addSuspect(suspects, modId, 100, "mixin_apply_error", cfg + ":" + mixinClass);
            } else {
                Matcher bracketMixin = MIXIN_BRACKET_MOD_PATTERN.matcher(trimmed);
                boolean foundBracket = false;
                while (bracketMixin.find()) {
                    foundBracket = true;
                    String cfg = bracketMixin.group(1);
                    String mixinClass = bracketMixin.group(2);
                    String modId = bracketMixin.group(3);
                    JsonObject clue = new JsonObject();
                    clue.addProperty("type", "mixin_apply_failed");
                    clue.addProperty("modId", modId);
                    clue.addProperty("config", cfg);
                    clue.addProperty("mixinClass", mixinClass);
                    addUniqueMixinClue(mixinClues, clue);
                    if (isBlameableModId(modId, mods)) {
                        addSuspect(suspects, modId, 100, "mixin_apply_error", cfg + ":" + mixinClass);
                    }
                }
                if (!foundBracket && trimmed.toLowerCase(Locale.ROOT).contains("mixin")) {
                    Matcher fromMod = FROM_MOD_PATTERN.matcher(trimmed);
                    while (fromMod.find()) {
                        String modId = fromMod.group(1);
                        if (isBlameableModId(modId, mods)) {
                            addSuspect(suspects, modId, 70, "mixin_error_message", truncate(trimmed, 140));
                        }
                    }
                }
            }

            // Detect stack frames
            Matcher frameMatcher = STACK_FRAME_PATTERN.matcher(line);
            if (frameMatcher.matches()) {
                StackFrameInfo frame = parseFrame(line, frameMatcher, mods);
                if (currentCause == null) {
                    currentCause = new CauseBlock("UnknownException", titleHint != null ? titleHint : "", new ArrayList<>());
                    causes.add(currentCause);
                }
                currentCause.frames().add(frame);

                if (frame.mixinModHint() != null && !frame.mixinModHint().isBlank()) {
                    JsonObject clue = new JsonObject();
                    clue.addProperty("type", "mixin_handler_frame");
                    clue.addProperty("modId", frame.mixinModHint());
                    clue.addProperty("targetClass", frame.className());
                    if (frame.readableClassName() != null) {
                        clue.addProperty("readableTargetClass", frame.readableClassName());
                    }
                    clue.addProperty("handlerMethod", frame.methodName());
                    addUniqueMixinClue(mixinClues, clue);
                    addSuspect(suspects, frame.mixinModHint(), 95, "mixin_handler_method",
                            (frame.readableClassName() != null ? frame.readableClassName() : frame.className()) + "." + frame.methodName());
                    targetMinecraftClasses.add(frame.className());
                } else if (frame.matchedModId() != null) {
                    int weight = frame.mixinFrame() ? 80 : 60;
                    // Higher weight for frames closer to top of cause
                    int depthPenalty = Math.min(25, currentCause.frames().size() * 2);
                    addSuspect(suspects, frame.matchedModId(), Math.max(20, weight - depthPenalty),
                            frame.mixinFrame() ? "mixin_class_frame" : "stack_frame",
                            frame.className() + "." + frame.methodName());
                }

                if (frame.className().startsWith("net.minecraft.") && targetMinecraftClasses.size() < 4) {
                    targetMinecraftClasses.add(frame.className());
                }
                continue;
            }

            // Detect exception header / Caused by
            Matcher excMatcher = EXCEPTION_LINE_PATTERN.matcher(trimmed);
            if (excMatcher.matches()) {
                String excCls = excMatcher.group(1);
                String excMsg = excMatcher.group(2) != null ? excMatcher.group(2).trim() : "";
                currentCause = new CauseBlock(excCls, excMsg, new ArrayList<>());
                causes.add(currentCause);
                // Also inspect message for "from mod X"
                Matcher fromMod = FROM_MOD_PATTERN.matcher(excMsg);
                while (fromMod.find()) {
                    String modId = fromMod.group(1);
                    if (isBlameableModId(modId, mods)) {
                        addSuspect(suspects, modId, 75, "exception_message_mod_ref", truncate(excMsg, 120));
                    }
                }
            }
        }

        // Optionally cross-check applied mixins on top Minecraft target classes in stack
        JsonArray involvedAppliedMixins = new JsonArray();
        if (inspectAppliedMixins && mixinInspector != null && !targetMinecraftClasses.isEmpty()) {
            int checked = 0;
            for (String targetCls : targetMinecraftClasses) {
                if (checked++ >= 3) break;
                JsonObject mixRes = mixinInspector.apply(targetCls);
                if (mixRes == null || !mixRes.has("appliedMixins")) continue;
                JsonArray applied = mixRes.getAsJsonArray("appliedMixins");
                if (applied == null || applied.isEmpty()) continue;

                JsonObject targetEntry = new JsonObject();
                targetEntry.addProperty("targetClass", targetCls);
                String readable = symbolResolver.toReadable(targetCls);
                if (readable != null) targetEntry.addProperty("readableTargetClass", readable);
                targetEntry.add("appliedMixins", applied);
                involvedAppliedMixins.add(targetEntry);

                for (int i = 0; i < applied.size(); i++) {
                    JsonObject m = applied.get(i).getAsJsonObject();
                    if (m.has("ownerMod")) {
                        String owner = m.get("ownerMod").getAsString();
                        if (isBlameableModId(owner, mods)) {
                            addSuspect(suspects, owner, 35, "applied_mixin_on_stack_target",
                                    m.has("mixinClass") ? m.get("mixinClass").getAsString() : targetCls);
                        }
                    }
                }
            }
        }

        CauseBlock primary = causes.isEmpty() ? null : causes.get(0);
        CauseBlock rootCause = causes.isEmpty() ? null : causes.get(causes.size() - 1);
        String category = classifyFailure(primary, rootCause, mixinClues, text);

        // Sort suspects by score descending
        List<SuspectAccumulator> rankedSuspects = new ArrayList<>(suspects.values());
        rankedSuspects.sort(Comparator.comparingInt(SuspectAccumulator::score).reversed()
                .thenComparing(SuspectAccumulator::modId));

        JsonArray suspectsArr = new JsonArray();
        Map<String, ModDescriptor> modById = new LinkedHashMap<>();
        for (ModDescriptor m : mods) {
            modById.put(m.id().toLowerCase(Locale.ROOT), m);
        }
        for (SuspectAccumulator s : rankedSuspects) {
            JsonObject so = new JsonObject();
            so.addProperty("modId", s.modId);
            ModDescriptor md = modById.get(s.modId.toLowerCase(Locale.ROOT));
            if (md != null) {
                so.addProperty("modName", md.name());
                so.addProperty("version", md.version());
            }
            so.addProperty("score", s.score);
            so.addProperty("confidence", s.score >= 85 ? "high" : (s.score >= 50 ? "medium" : "low"));
            JsonArray evArr = new JsonArray();
            for (String ev : s.evidence) evArr.add(ev);
            so.add("evidence", evArr);
            suspectsArr.add(so);
        }

        JsonArray causeChainArr = new JsonArray();
        for (CauseBlock cb : causes) {
            JsonObject co = new JsonObject();
            co.addProperty("exceptionClass", cb.exceptionClass());
            co.addProperty("message", cb.message());
            co.addProperty("frameCount", cb.frames().size());
            JsonArray topFrames = new JsonArray();
            int limit = Math.min(cb.frames().size(), 12);
            for (int i = 0; i < limit; i++) {
                topFrames.add(cb.frames().get(i).toJson());
            }
            co.add("topFrames", topFrames);
            causeChainArr.add(co);
        }

        JsonArray mixinCluesArr = new JsonArray();
        for (JsonObject mc : mixinClues) mixinCluesArr.add(mc);

        JsonObject res = new JsonObject();
        res.addProperty("ok", true);
        res.addProperty("sourceType", "stacktrace");
        res.addProperty("category", category);
        if (primary != null) {
            res.addProperty("exceptionClass", primary.exceptionClass());
            res.addProperty("exceptionMessage", primary.message());
        }
        if (rootCause != null) {
            res.addProperty("rootCauseClass", rootCause.exceptionClass());
            res.addProperty("rootCauseMessage", rootCause.message());
            if (!rootCause.frames().isEmpty()) {
                res.add("rootCauseTopFrame", rootCause.frames().get(0).toJson());
            }
        }
        res.addProperty("suspectedModCount", suspectsArr.size());
        res.add("suspectedMods", suspectsArr);
        res.addProperty("mixinClueCount", mixinCluesArr.size());
        res.add("mixinClues", mixinCluesArr);
        if (!involvedAppliedMixins.isEmpty()) {
            res.add("involvedAppliedMixins", involvedAppliedMixins);
        }
        res.add("causeChain", causeChainArr);
        res.addProperty("summary", buildSummary(category, rootCause, rankedSuspects, titleHint));
        res.add("recommendations", buildRecommendations(category, rootCause, rankedSuspects, mixinClues));
        return res;
    }

    /**
     * Quick non-blocking suspect extraction for ErrorFingerprinter without inspecting live mixins.
     */
    public List<String> extractQuickSuspects(String throwableText) {
        if (throwableText == null || throwableText.isBlank()) return List.of();
        JsonObject analysis = analyzeStacktrace(throwableText, null, false);
        List<String> out = new ArrayList<>();
        if (analysis.has("suspectedMods")) {
            JsonArray arr = analysis.getAsJsonArray("suspectedMods");
            for (int i = 0; i < Math.min(arr.size(), 3); i++) {
                JsonObject obj = arr.get(i).getAsJsonObject();
                if (obj.has("modId")) out.add(obj.get("modId").getAsString());
            }
        }
        return out;
    }

    public String classifyThrowableQuick(String throwableText, String message) {
        JsonObject analysis = analyzeStacktrace(
                (throwableText != null ? throwableText : "") + "\n" + (message != null ? message : ""),
                message,
                false
        );
        return analysis.has("category") ? analysis.get("category").getAsString() : "GENERIC_EXCEPTION";
    }

    private StackFrameInfo parseFrame(String rawLine, Matcher m, List<ModDescriptor> mods) {
        String className = m.group(1);
        String methodName = m.group(2);
        String loc = m.group(3);

        String sourceFile = loc;
        int lineNumber = -1;
        Matcher fl = FILE_LINE_PATTERN.matcher(loc);
        if (fl.matches()) {
            sourceFile = fl.group(1);
            try {
                lineNumber = Integer.parseInt(fl.group(2));
            } catch (NumberFormatException ignored) {
            }
        }

        String readableClass = symbolResolver.toReadable(className);
        String readableMethod = symbolResolver.toReadableMember(className, methodName);

        boolean mixinFrame = false;
        String mixinModHint = null;
        Matcher mh = MIXIN_METHOD_HINT_PATTERN.matcher(methodName);
        if (mh.matches()) {
            mixinFrame = true;
            mixinModHint = mh.group(1);
            String injectedTarget = mh.group(2);
            if (readableMethod == null) {
                readableMethod = "[mixin:" + mixinModHint + "] " + injectedTarget;
            }
        } else if (className.contains(".mixin.") || className.endsWith("Mixin")
                || className.startsWith("org.spongepowered.asm.mixin.")
                || className.startsWith("com.llamalad7.mixinextras.")) {
            mixinFrame = true;
        }

        boolean internalRuntime = isRuntimeClass(className);
        String matchedMod = null;
        if (mixinModHint != null && isBlameableModId(mixinModHint, mods)) {
            matchedMod = mixinModHint;
        } else if (!internalRuntime) {
            matchedMod = resolveModForClass(className, mods);
        }

        return new StackFrameInfo(
                rawLine.trim(),
                className,
                readableClass,
                methodName,
                readableMethod,
                sourceFile,
                lineNumber,
                mixinFrame,
                mixinModHint,
                matchedMod,
                internalRuntime
        );
    }

    private static boolean isRuntimeClass(String className) {
        for (String prefix : RUNTIME_PREFIXES) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }

    private String resolveModForClass(String className, List<ModDescriptor> mods) {
        String lowerCls = className.toLowerCase(Locale.ROOT);
        // 1. Check declared package prefixes first
        String bestMod = null;
        int bestLen = 0;
        for (ModDescriptor mod : mods) {
            if (IGNORED_MOD_IDS.contains(mod.id().toLowerCase(Locale.ROOT))) continue;
            for (String prefix : mod.packagePrefixes()) {
                if (lowerCls.startsWith(prefix) && prefix.length() > bestLen) {
                    bestLen = prefix.length();
                    bestMod = mod.id();
                }
            }
        }
        if (bestMod != null) return bestMod;

        // 2. Check mod ID token inside package segments (e.g. com.author.sodium.foo -> sodium)
        String[] parts = lowerCls.split("\\.");
        int maxSeg = Math.min(parts.length - 1, 4);
        for (int i = 0; i < maxSeg; i++) {
            String seg = parts[i].replace("_", "").replace("-", "");
            if (seg.length() < 3 || "com".equals(seg) || "net".equals(seg) || "org".equals(seg) || "dev".equals(seg) || "mod".equals(seg) || "client".equals(seg)) {
                continue;
            }
            for (ModDescriptor mod : mods) {
                String idLower = mod.id().toLowerCase(Locale.ROOT);
                if (IGNORED_MOD_IDS.contains(idLower)) continue;
                String idNorm = idLower.replace("_", "").replace("-", "");
                if (idNorm.equals(seg) || (seg.length() >= 4 && idNorm.equals(seg))) {
                    return mod.id();
                }
            }
        }

        // 3. Runtime CodeSource jar fallback (if class is already loaded in JVM)
        if (overrideMods == null) {
            try {
                Class<?> cls = Class.forName(className, false, CrashAnalyzer.class.getClassLoader());
                CodeSource cs = cls.getProtectionDomain() != null ? cls.getProtectionDomain().getCodeSource() : null;
                if (cs != null && cs.getLocation() != null) {
                    String loc = cs.getLocation().toString().toLowerCase(Locale.ROOT);
                    for (ModDescriptor mod : mods) {
                        if (IGNORED_MOD_IDS.contains(mod.id().toLowerCase(Locale.ROOT))) continue;
                        for (String token : mod.jarTokens()) {
                            if (!token.isEmpty() && loc.contains(token)) {
                                return mod.id();
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private boolean isBlameableModId(String modId, List<ModDescriptor> mods) {
        if (modId == null || modId.isBlank()) return false;
        String lower = modId.toLowerCase(Locale.ROOT);
        if (IGNORED_MOD_IDS.contains(lower)) return false;
        if (mods.isEmpty()) return true;
        // Accept known mods or plausible mixin mod IDs (even if mod list is partial)
        for (ModDescriptor m : mods) {
            if (m.id().equalsIgnoreCase(lower)) return true;
        }
        return lower.length() >= 3 && !lower.startsWith("fabric-");
    }

    private List<ModDescriptor> loadModDescriptors() {
        if (overrideMods != null) return overrideMods;
        List<ModDescriptor> list = new ArrayList<>();
        try {
            for (ModContainer mod : FabricLoader.getInstance().getAllMods()) {
                ModMetadata meta = mod.getMetadata();
                String id = meta.getId();
                List<String> jarTokens = new ArrayList<>();
                mod.getOrigin().getPaths().forEach(p -> {
                    if (p != null && p.getFileName() != null) {
                        jarTokens.add(p.getFileName().toString().toLowerCase(Locale.ROOT));
                    }
                });
                List<String> prefixes = new ArrayList<>();
                if ("mcmcp".equals(id)) {
                    prefixes.add("dev.mcmcp.");
                }
                list.add(new ModDescriptor(id, meta.getName(), meta.getVersion().getFriendlyString(), jarTokens, prefixes));
            }
        } catch (Throwable ignored) {
            // Standalone unit test environment without FabricLoader
        }
        return list;
    }

    private static String classifyFailure(CauseBlock primary, CauseBlock root, List<JsonObject> mixinClues, String rawText) {
        String lower = rawText.toLowerCase(Locale.ROOT);
        String rootCls = root != null ? root.exceptionClass() : "";
        String primCls = primary != null ? primary.exceptionClass() : "";
        String combinedCls = (primCls + " " + rootCls).toLowerCase(Locale.ROOT);

        if (combinedCls.contains("outofmemoryerror")) return "OUT_OF_MEMORY";
        if (combinedCls.contains("mixin") || !mixinClues.isEmpty()
                || lower.contains("invalidinjectionexception") || lower.contains("mixinapplyerror")
                || lower.contains("mixintransformererror")) {
            return "MIXIN_CONFLICT_OR_INJECTION";
        }
        if (combinedCls.contains("nosuchmethoderror") || combinedCls.contains("nosuchfielderror")
                || combinedCls.contains("noclassdeffounderror") || combinedCls.contains("incompatibleclasschangeerror")
                || combinedCls.contains("abstractmethoderror") || combinedCls.contains("linkageerror")) {
            return "BINARY_INCOMPATIBILITY";
        }
        if (combinedCls.contains("concurrentmodificationexception")
                || lower.contains("assertonrenderthread") || lower.contains("called from wrong thread")) {
            return "CONCURRENCY_OR_THREADING";
        }
        if (combinedCls.contains("glexception") || lower.contains("opengl")
                || lower.contains("bufferbuilder") || lower.contains("tessellator") || lower.contains("renderpipeline")) {
            return "OPENGL_OR_RENDERING";
        }
        if (combinedCls.contains("decoderexception") || combinedCls.contains("encoderexception")
                || lower.contains("clientbound") || lower.contains("serverbound")) {
            return "NETWORK_OR_PACKET";
        }
        if (combinedCls.contains("jsonparseexception") || combinedCls.contains("jsonsyntaxexception")
                || combinedCls.contains("identifierexception") || combinedCls.contains("resourcelocationexception")) {
            return "RESOURCE_OR_DATA";
        }
        if (combinedCls.contains("nullpointerexception")) return "NULL_POINTER";
        return "GENERIC_EXCEPTION";
    }

    private static String buildSummary(String category, CauseBlock root, List<SuspectAccumulator> suspects, String titleHint) {
        StringBuilder sb = new StringBuilder();
        sb.append("[").append(category).append("] ");
        if (root != null) {
            sb.append(root.exceptionClass());
            if (!root.message().isBlank()) {
                sb.append(": ").append(truncate(root.message(), 140));
            }
        } else if (titleHint != null && !titleHint.isBlank()) {
            sb.append(truncate(titleHint, 140));
        } else {
            sb.append("Unclassified crash/error");
        }
        if (!suspects.isEmpty()) {
            sb.append(" | top suspect: ").append(suspects.get(0).modId);
        }
        return sb.toString();
    }

    private static JsonArray buildRecommendations(String category, CauseBlock root, List<SuspectAccumulator> suspects, List<JsonObject> mixinClues) {
        JsonArray recs = new JsonArray();
        switch (category) {
            case "MIXIN_CONFLICT_OR_INJECTION" -> {
                recs.add("Inspect target class mixins with inspect_mixins to check conflicting @Inject/@Redirect/@Overwrite handlers.");
                if (!suspects.isEmpty()) {
                    recs.add("Verify mod '" + suspects.get(0).modId + "' matches Minecraft 1.21.11 and Fabric Loader version.");
                }
            }
            case "BINARY_INCOMPATIBILITY" -> {
                recs.add("A mod is calling a method/field/class signature that changed in Minecraft 1.21.11 or a dependency.");
                if (!suspects.isEmpty()) {
                    recs.add("Update or disable '" + suspects.get(0).modId + "' and check its Fabric API / dependency versions.");
                }
            }
            case "CONCURRENCY_OR_THREADING" -> {
                recs.add("Ensure Minecraft client/render state is mutated only on the Render thread (e.g. Minecraft.execute).");
            }
            case "OPENGL_OR_RENDERING" -> {
                recs.add("Check shader/rendering mods (Sodium/Iris/ImmediatelyFast) and GPU driver state; verify RenderPipeline/GuiGraphics lifecycle.");
            }
            case "OUT_OF_MEMORY" -> {
                recs.add("Increase JVM -Xmx allocation or check for memory leaks in resource/chunk/entity caches.");
            }
            case "NETWORK_OR_PACKET" -> {
                recs.add("Inspect recent S2C/C2S packets via query_packets for protocol version mismatch or malformed custom payload.");
            }
            case "NULL_POINTER" -> {
                if (root != null && !root.frames().isEmpty()) {
                    StackFrameInfo top = root.frames().get(0);
                    String cls = top.readableClassName() != null ? top.readableClassName() : top.className();
                    recs.add("Null dereference at " + cls + "." + (top.readableMethodName() != null ? top.readableMethodName() : top.methodName())
                            + (top.lineNumber() >= 0 ? (":" + top.lineNumber()) : "") + "; verify null-guards and initialization order.");
                }
            }
            default -> recs.add("Inspect rootCauseTopFrame, recent events (query_events), and error groups (query_error_groups) for preceding triggers.");
        }
        if (mixinClues.size() > 1) {
            recs.add("Multiple mixin clues detected (" + mixinClues.size() + "); check mixin priority and compatibility between involved mods.");
        }
        return recs;
    }
    private static void addUniqueMixinClue(List<JsonObject> list, JsonObject clue) {
        String type = JsonUtil.getString(clue, "type", "");
        String modId = JsonUtil.getString(clue, "modId", "").toLowerCase(Locale.ROOT);
        String config = JsonUtil.getString(clue, "config", "").toLowerCase(Locale.ROOT);
        String mixinClass = JsonUtil.getString(clue, "mixinClass", "").toLowerCase(Locale.ROOT);
        String targetClass = JsonUtil.getString(clue, "targetClass", "").toLowerCase(Locale.ROOT);
        String handlerMethod = JsonUtil.getString(clue, "handlerMethod", "").toLowerCase(Locale.ROOT);

        for (JsonObject existing : list) {
            if (!type.equals(JsonUtil.getString(existing, "type", ""))) continue;
            if (!modId.equals(JsonUtil.getString(existing, "modId", "").toLowerCase(Locale.ROOT))) continue;
            if (!config.equals(JsonUtil.getString(existing, "config", "").toLowerCase(Locale.ROOT))) continue;
            if (!mixinClass.equals(JsonUtil.getString(existing, "mixinClass", "").toLowerCase(Locale.ROOT))) continue;
            if (!handlerMethod.equals(JsonUtil.getString(existing, "handlerMethod", "").toLowerCase(Locale.ROOT))) continue;

            String existingTarget = JsonUtil.getString(existing, "targetClass", "").toLowerCase(Locale.ROOT);
            if (existingTarget.equals(targetClass) || targetClass.isEmpty()) {
                return;
            }
            if (existingTarget.isEmpty()) {
                existing.add("targetClass", clue.get("targetClass"));
                if (!existing.has("readableTargetClass") && clue.has("readableTargetClass")) {
                    existing.add("readableTargetClass", clue.get("readableTargetClass"));
                }
                return;
            }
        }
        list.add(clue);
    }

    private static void addSuspect(Map<String, SuspectAccumulator> map, String modId, int points, String reasonType, String detail) {
        if (modId == null || modId.isBlank()) return;
        String key = modId.toLowerCase(Locale.ROOT);
        SuspectAccumulator acc = map.computeIfAbsent(key, k -> new SuspectAccumulator(modId));
        if ("applied_mixin_on_stack_target".equals(reasonType)) {
            if (!acc.hasActiveEvidence) {
                acc.score = acc.score == 0 ? Math.min(45, points) : Math.min(45, acc.score + 3);
            } else if (!acc.passiveCorroborated) {
                acc.score = Math.min(100, acc.score + 5);
                acc.passiveCorroborated = true;
            }
        } else {
            acc.hasActiveEvidence = true;
            acc.score = Math.min(100, Math.max(acc.score, points) + (acc.evidence.isEmpty() ? 0 : Math.min(15, points / 4)));
        }
        if (acc.evidence.size() < 5) {
            acc.evidence.add(reasonType + ": " + detail);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static final class SuspectAccumulator {
        final String modId;
        int score = 0;
        boolean hasActiveEvidence = false;
        boolean passiveCorroborated = false;
        final Set<String> evidence = new LinkedHashSet<>();

        SuspectAccumulator(String modId) {
            this.modId = modId;
        }

        int score() {
            return score;
        }

        String modId() {
            return modId;
        }
    }
}