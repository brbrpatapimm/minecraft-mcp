package dev.mcmcp.scan;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.mcmcp.action.LocalPathfinder;
import dev.mcmcp.core.JsonUtil;
import dev.mcmcp.core.MainThreadDispatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

public final class WorldScanner {
    private static final int SNAPSHOT_HISTORY_SIZE = 16;
    private final MainThreadDispatcher dispatcher;
    private final AtomicLong snapshotSeq = new AtomicLong(0);
    private final Map<Long, JsonObject> snapshotHistory = new LinkedHashMap<>();

    public WorldScanner(MainThreadDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    /**
     * Assigns a monotonic seq to a full snapshot, caches it, and optionally returns a compact
     * delta payload containing only top-level keys that changed since sinceSeq.
     */
    public JsonObject applySnapshotDelta(JsonObject fullSnapshot, long sinceSeq) {
        long seq = snapshotSeq.incrementAndGet();
        JsonObject baseline = null;
        synchronized (snapshotHistory) {
            if (sinceSeq > 0) {
                baseline = snapshotHistory.get(sinceSeq);
            }
            snapshotHistory.put(seq, fullSnapshot.deepCopy());
            while (snapshotHistory.size() > SNAPSHOT_HISTORY_SIZE) {
                Long oldest = snapshotHistory.keySet().iterator().next();
                snapshotHistory.remove(oldest);
            }
        }
        if (baseline == null) {
            fullSnapshot.addProperty("seq", seq);
            fullSnapshot.addProperty("delta", false);
            return fullSnapshot;
        }
        JsonObject deltaOut = new JsonObject();
        deltaOut.addProperty("ok", true);
        deltaOut.addProperty("seq", seq);
        deltaOut.addProperty("sinceSeq", sinceSeq);
        deltaOut.addProperty("delta", true);
        JsonObject changed = new JsonObject();
        JsonArray unchanged = new JsonArray();
        for (var entry : fullSnapshot.entrySet()) {
            String key = entry.getKey();
            if ("ok".equals(key) || "seq".equals(key) || "delta".equals(key)) continue;
            var curVal = entry.getValue();
            var prevVal = baseline.get(key);
            if (prevVal != null && prevVal.equals(curVal)) {
                unchanged.add(key);
            } else {
                changed.add(key, curVal);
            }
        }
        deltaOut.add("changed", changed);
        deltaOut.add("unchangedKeys", unchanged);
        return deltaOut;
    }

    public JsonObject getLocalMap(JsonObject args) {
        int radius = Math.max(3, Math.min(JsonUtil.getInt(args, "radius", 7), 16));
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            LocalPlayer player = mc.player;
            if (level == null || player == null) {
                return JsonUtil.error("Not in a world (level or player is null).");
            }
            BlockPos p = player.blockPosition();
            LocalPathfinder.GridAccess grid = createLevelGrid(level);
            return LocalPathfinder.buildLocalMap(grid, p.getX(), p.getY(), p.getZ(), radius);
        });
    }

    public static LocalPathfinder.GridAccess createLevelGrid(ClientLevel level) {
        return new LocalPathfinder.GridAccess() {
            @Override
            public boolean isSolid(int x, int y, int z) {
                BlockPos bp = new BlockPos(x, y, z);
                BlockState bs = level.getBlockState(bp);
                if (bs.isAir()) return false;
                var shape = bs.getCollisionShape(level, bp);
                if (shape.isEmpty()) return false;
                // Treat carpets, thin snow layers, pressure plates (<= 0.15 height) as passable rather than solid walls
                return shape.max(net.minecraft.core.Direction.Axis.Y) > 0.15;
            }

            @Override
            public boolean isTallBarrier(int x, int y, int z) {
                BlockPos bp = new BlockPos(x, y, z);
                BlockState bs = level.getBlockState(bp);
                if (bs.isAir()) return false;
                var shape = bs.getCollisionShape(level, bp);
                if (shape.isEmpty()) return false;
                // Fences, stone walls, closed fence gates have collision height 1.5 (> 1.05) and cannot be jumped over
                return shape.max(net.minecraft.core.Direction.Axis.Y) > 1.05;
            }

            @Override
            public boolean isLiquid(int x, int y, int z) {
                BlockPos bp = new BlockPos(x, y, z);
                BlockState bs = level.getBlockState(bp);
                return !bs.getFluidState().isEmpty()
                        && !bs.getFluidState().is(Fluids.LAVA)
                        && !bs.getFluidState().is(Fluids.FLOWING_LAVA);
            }

            @Override
            public boolean isHazard(int x, int y, int z) {
                BlockPos bp = new BlockPos(x, y, z);
                BlockState bs = level.getBlockState(bp);
                if (bs.getFluidState().is(Fluids.LAVA) || bs.getFluidState().is(Fluids.FLOWING_LAVA)) return true;
                Block b = bs.getBlock();
                return b == Blocks.FIRE || b == Blocks.SOUL_FIRE || b == Blocks.CACTUS
                        || b == Blocks.MAGMA_BLOCK || b == Blocks.CAMPFIRE || b == Blocks.SOUL_CAMPFIRE
                        || b == Blocks.SWEET_BERRY_BUSH || b == Blocks.WITHER_ROSE || b == Blocks.POWDER_SNOW;
            }
        };
    }

    public JsonObject scanEntities(JsonObject args) {
        double radius = Math.min(256.0, Math.max(1.0, JsonUtil.getDouble(args, "radius", 32.0)));
        String typeFilter = JsonUtil.getString(args, "type", "").toLowerCase(Locale.ROOT);
        String nameFilter = JsonUtil.getString(args, "name", "").toLowerCase(Locale.ROOT);
        int rawMaxEntities = args != null && args.has("maxResults") ? JsonUtil.getInt(args, "maxResults", 100) : JsonUtil.getInt(args, "limit", 100);
        int maxResults = Math.min(500, Math.max(1, rawMaxEntities));
        boolean includePlayer = JsonUtil.getBool(args, "includeSelf", false);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            LocalPlayer player = mc.player;
            if (level == null || player == null) {
                return JsonUtil.error("Not in a world (level or player is null).");
            }

            Vec3 origin = player.position();
            double radiusSq = radius * radius;

            List<EntityDist> matches = new ArrayList<>();
            for (Entity entity : level.entitiesForRendering()) {
                if (!includePlayer && entity == player) continue;
                double distSq = entity.position().distanceToSqr(origin);
                if (distSq > radiusSq) continue;

                String typeId = String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()));
                if (!typeFilter.isEmpty() && !typeId.toLowerCase(Locale.ROOT).contains(typeFilter)) continue;

                String displayName = entity.getDisplayName() != null ? entity.getDisplayName().getString() : entity.getName().getString();
                if (!nameFilter.isEmpty() && !displayName.toLowerCase(Locale.ROOT).contains(nameFilter)) continue;

                matches.add(new EntityDist(entity, Math.sqrt(distSq), typeId, displayName));
            }

            matches.sort(Comparator.comparingDouble(EntityDist::distance));
            int totalMatched = matches.size();
            int limit = Math.min(totalMatched, maxResults);

            JsonArray arr = new JsonArray();
            for (int i = 0; i < limit; i++) {
                EntityDist ed = matches.get(i);
                arr.add(serializeEntity(ed.entity(), ed.distance(), ed.typeId(), ed.displayName()));
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("radius", radius);
            res.addProperty("totalMatched", totalMatched);
            res.addProperty("returned", limit);
            res.add("entities", arr);
            return res;
        });
    }

    public JsonObject scanBlocks(JsonObject args) {
        int radius = Math.min(48, Math.max(1, JsonUtil.getInt(args, "radius", 12)));
        String blockFilter = JsonUtil.getString(args, "block", "").toLowerCase(Locale.ROOT);
        boolean onlyBlockEntities = JsonUtil.getBool(args, "onlyBlockEntities", false);
        boolean includeAir = JsonUtil.getBool(args, "includeAir", false);
        int rawMaxBlocks = args != null && args.has("maxResults") ? JsonUtil.getInt(args, "maxResults", 150) : JsonUtil.getInt(args, "limit", 150);
        int maxResults = Math.min(1000, Math.max(1, rawMaxBlocks));
        boolean hasCenter = args.has("x") && args.has("y") && args.has("z");

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            LocalPlayer player = mc.player;
            if (level == null || player == null) {
                return JsonUtil.error("Not in a world.");
            }

            BlockPos center = hasCenter
                    ? new BlockPos(JsonUtil.getInt(args, "x", 0), JsonUtil.getInt(args, "y", 0), JsonUtil.getInt(args, "z", 0))
                    : player.blockPosition();

            JsonArray blocks = new JsonArray();
            Map<String, Integer> counts = new HashMap<>();
            int scanned = 0;
            int matched = 0;

            if (onlyBlockEntities) {
                int minChunkX = (center.getX() - radius) >> 4;
                int maxChunkX = (center.getX() + radius) >> 4;
                int minChunkZ = (center.getZ() - radius) >> 4;
                int maxChunkZ = (center.getZ() + radius) >> 4;
                double radiusSq = (double) radius * radius;

                for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                    for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                        if (chunk == null) continue;
                        for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
                            BlockPos pos = entry.getKey();
                            if (pos.distSqr(center) > radiusSq) continue;
                            scanned++;
                            BlockState state = level.getBlockState(pos);
                            String blockId = String.valueOf(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
                            if (!blockFilter.isEmpty() && !blockId.toLowerCase(Locale.ROOT).contains(blockFilter)) continue;

                            matched++;
                            counts.merge(blockId, 1, Integer::sum);
                            if (blocks.size() < maxResults) {
                                blocks.add(serializeBlock(level, pos, state, entry.getValue(), true));
                            }
                        }
                    }
                }
            } else {
                int minX = center.getX() - radius;
                int maxX = center.getX() + radius;
                int minZ = center.getZ() - radius;
                int maxZ = center.getZ() + radius;
                int minY = Math.max(level.getMinY(), center.getY() - radius);
                int maxY = Math.min(level.getMaxY() - 1, center.getY() + radius);
                int minChunkX = minX >> 4;
                int maxChunkX = maxX >> 4;
                int minChunkZ = minZ >> 4;
                int maxChunkZ = maxZ >> 4;
                int levelMinY = level.getMinY();
                Map<Block, String> blockIdCache = new HashMap<>(64);
                Map<Block, Boolean> blockMatchCache = new HashMap<>(64);

                for (int cx = minChunkX; cx <= maxChunkX; cx++) {
                    int chunkBaseX = cx << 4;
                    int lxStart = Math.max(0, minX - chunkBaseX);
                    int lxEnd = Math.min(15, maxX - chunkBaseX);
                    for (int cz = minChunkZ; cz <= maxChunkZ; cz++) {
                        LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                        if (chunk == null) continue;
                        int chunkBaseZ = cz << 4;
                        int lzStart = Math.max(0, minZ - chunkBaseZ);
                        int lzEnd = Math.min(15, maxZ - chunkBaseZ);
                        LevelChunkSection[] sections = chunk.getSections();
                        int minSecIdx = Math.max(0, (minY - levelMinY) >> 4);
                        int maxSecIdx = Math.min(sections.length - 1, (maxY - levelMinY) >> 4);

                        for (int secIdx = minSecIdx; secIdx <= maxSecIdx; secIdx++) {
                            LevelChunkSection section = sections[secIdx];
                            int secBaseY = levelMinY + (secIdx << 4);
                            int lyStart = Math.max(0, minY - secBaseY);
                            int lyEnd = Math.min(15, maxY - secBaseY);
                            int sectionVolume = (lxEnd - lxStart + 1) * (lzEnd - lzStart + 1) * (lyEnd - lyStart + 1);

                            if (!includeAir && (section == null || section.hasOnlyAir())) {
                                scanned += sectionVolume;
                                continue;
                            }
                            for (int ly = lyStart; ly <= lyEnd; ly++) {
                                int y = secBaseY + ly;
                                for (int lx = lxStart; lx <= lxEnd; lx++) {
                                    int x = chunkBaseX + lx;
                                    for (int lz = lzStart; lz <= lzEnd; lz++) {
                                        BlockState state = section.getBlockState(lx, ly, lz);
                                        scanned++;
                                        if (!includeAir && state.isAir()) continue;
                                        Block block = state.getBlock();
                                        if (!blockFilter.isEmpty()) {
                                            Boolean ok = blockMatchCache.get(block);
                                            if (ok == null) {
                                                String id = blockIdCache.computeIfAbsent(block, b -> String.valueOf(BuiltInRegistries.BLOCK.getKey(b)));
                                                ok = id.toLowerCase(Locale.ROOT).contains(blockFilter);
                                                blockMatchCache.put(block, ok);
                                            }
                                            if (!ok) continue;
                                        }
                                        String blockId = blockIdCache.computeIfAbsent(block, b -> String.valueOf(BuiltInRegistries.BLOCK.getKey(b)));
                                        matched++;
                                        counts.merge(blockId, 1, Integer::sum);
                                        if (blocks.size() < maxResults) {
                                            BlockPos imm = new BlockPos(x, y, chunkBaseZ + lz);
                                            BlockEntity be = state.hasBlockEntity() ? chunk.getBlockEntity(imm) : null;
                                            blocks.add(serializeBlock(level, imm, state, be, be != null));
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            JsonObject summary = new JsonObject();
            counts.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                    .limit(30)
                    .forEach(e -> summary.addProperty(e.getKey(), e.getValue()));

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.add("center", JsonUtil.blockPos(center));
            res.addProperty("radius", radius);
            res.addProperty("scanned", scanned);
            res.addProperty("totalMatched", matched);
            res.addProperty("returned", blocks.size());
            res.add("blockCounts", summary);
            res.add("blocks", blocks);
            return res;
        });
    }

    public JsonObject getBlockAt(JsonObject args) {
        int x = JsonUtil.getInt(args, "x", 0);
        int y = JsonUtil.getInt(args, "y", 64);
        int z = JsonUtil.getInt(args, "z", 0);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            if (level == null) return JsonUtil.error("Not in a world.");

            BlockPos pos = new BlockPos(x, y, z);
            BlockState state = level.getBlockState(pos);
            BlockEntity be = level.getBlockEntity(pos);
            JsonObject out = serializeBlock(level, pos, state, be, true);
            out.addProperty("ok", true);
            out.addProperty("skyLight", level.getBrightness(LightLayer.SKY, pos));
            out.addProperty("blockLight", level.getBrightness(LightLayer.BLOCK, pos));
            out.addProperty("isSolid", state.isSolidRender());
            out.addProperty("fluid", String.valueOf(BuiltInRegistries.FLUID.getKey(state.getFluidState().getType())));
            Holder<Biome> biome = level.getBiome(pos);
            out.addProperty("biome", biome.unwrapKey().map(k -> k.identifier().toString()).orElse("unknown"));
            return out;
        });
    }

    public JsonObject raycast(JsonObject args) {
        double maxDist = Math.min(128.0, Math.max(1.0, JsonUtil.getDouble(args, "maxDistance", 20.0)));
        boolean includeFluids = JsonUtil.getBool(args, "includeFluids", false);
        boolean includeEntities = JsonUtil.getBool(args, "includeEntities", true);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            LocalPlayer player = mc.player;
            if (level == null || player == null) return JsonUtil.error("Not in a world.");

            Vec3 eye = player.getEyePosition(1.0f);
            Vec3 look = player.getViewVector(1.0f);
            Vec3 end = eye.add(look.scale(maxDist));

            BlockHitResult blockHit = level.clip(new ClipContext(
                    eye, end,
                    ClipContext.Block.OUTLINE,
                    includeFluids ? ClipContext.Fluid.ANY : ClipContext.Fluid.NONE,
                    player
            ));

            double bestDistSq = blockHit.getType() != HitResult.Type.MISS
                    ? blockHit.getLocation().distanceToSqr(eye)
                    : maxDist * maxDist;

            EntityHitResult entityHit = null;
            if (includeEntities) {
                AABB searchBox = player.getBoundingBox().expandTowards(look.scale(maxDist)).inflate(1.0);
                entityHit = ProjectileUtil.getEntityHitResult(
                        player, eye, end, searchBox,
                        e -> !e.isSpectator() && e.isPickable(),
                        bestDistSq
                );
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.add("origin", JsonUtil.vec3(eye));
            res.add("direction", JsonUtil.vec3(look));

            if (entityHit != null) {
                Entity e = entityHit.getEntity();
                res.addProperty("hitType", "ENTITY");
                res.add("hitLocation", JsonUtil.vec3(entityHit.getLocation()));
                res.addProperty("distance", JsonUtil.round3(entityHit.getLocation().distanceTo(eye)));
                String typeId = String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()));
                res.add("entity", serializeEntity(e, entityHit.getLocation().distanceTo(eye), typeId, e.getDisplayName().getString()));
            } else if (blockHit.getType() == HitResult.Type.BLOCK) {
                BlockPos pos = blockHit.getBlockPos();
                BlockState state = level.getBlockState(pos);
                res.addProperty("hitType", "BLOCK");
                res.add("hitLocation", JsonUtil.vec3(blockHit.getLocation()));
                res.addProperty("distance", JsonUtil.round3(blockHit.getLocation().distanceTo(eye)));
                res.addProperty("face", blockHit.getDirection().getName());
                res.add("block", serializeBlock(level, pos, state, level.getBlockEntity(pos), true));
            } else {
                res.addProperty("hitType", "MISS");
            }

            if (mc.hitResult != null) {
                JsonObject vanillaHit = new JsonObject();
                vanillaHit.addProperty("type", mc.hitResult.getType().name());
                vanillaHit.add("location", JsonUtil.vec3(mc.hitResult.getLocation()));
                res.add("vanillaCrosshairHit", vanillaHit);
            }
            return res;
        });
    }

    public JsonObject getPlayerState(JsonObject args) {
        boolean includeInventory = JsonUtil.getBool(args, "includeInventory", true);
        boolean includeRawComponents = JsonUtil.getBool(args, "includeRawComponents", false);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc.player;
            ClientLevel level = mc.level;
            if (player == null || level == null) return JsonUtil.error("Not in a world.");

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("name", player.getName().getString());
            res.addProperty("uuid", player.getStringUUID());
            res.addProperty("entityId", player.getId());
            res.addProperty("dimension", level.dimension().identifier().toString());
            res.add("pos", JsonUtil.vec3(player.position()));
            res.add("eyePos", JsonUtil.vec3(player.getEyePosition(1.0f)));
            res.add("blockPos", JsonUtil.blockPos(player.blockPosition()));
            res.add("velocity", JsonUtil.vec3(player.getDeltaMovement()));
            res.addProperty("yaw", JsonUtil.round3(player.getYRot()));
            res.addProperty("pitch", JsonUtil.round3(player.getXRot()));
            res.addProperty("health", player.getHealth());
            res.addProperty("maxHealth", player.getMaxHealth());
            res.addProperty("absorption", player.getAbsorptionAmount());
            res.addProperty("armor", player.getArmorValue());
            res.addProperty("food", player.getFoodData().getFoodLevel());
            res.addProperty("saturation", JsonUtil.round3(player.getFoodData().getSaturationLevel()));
            res.addProperty("xpLevel", player.experienceLevel);
            res.addProperty("xpProgress", JsonUtil.round3(player.experienceProgress));
            res.addProperty("airSupply", player.getAirSupply());
            res.addProperty("onGround", player.onGround());
            res.addProperty("sprinting", player.isSprinting());
            res.addProperty("sneaking", player.isShiftKeyDown());
            res.addProperty("swimming", player.isSwimming());
            res.addProperty("flying", player.getAbilities().flying);
            res.addProperty("creative", player.isCreative());
            res.addProperty("spectator", player.isSpectator());
            res.addProperty("pose", player.getPose().name());
            if (mc.gameMode != null) {
                res.addProperty("gameMode", mc.gameMode.getPlayerMode().getName());
            }

            JsonArray effects = new JsonArray();
            for (MobEffectInstance eff : player.getActiveEffects()) {
                JsonObject eo = new JsonObject();
                eo.addProperty("effect", eff.getDescriptionId());
                eo.addProperty("amplifier", eff.getAmplifier());
                eo.addProperty("durationTicks", eff.getDuration());
                effects.add(eo);
            }
            res.add("effects", effects);

            Inventory inv = player.getInventory();
            res.addProperty("selectedSlot", inv.getSelectedSlot());
            res.add("mainHand", serializeItemStack(player.getMainHandItem(), includeRawComponents));
            res.add("offHand", serializeItemStack(player.getOffhandItem(), includeRawComponents));

            if (includeInventory) {
                JsonArray slots = new JsonArray();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    ItemStack stack = inv.getItem(i);
                    if (!stack.isEmpty()) {
                        JsonObject sObj = serializeItemStack(stack, includeRawComponents);
                        sObj.addProperty("slot", i);
                        slots.add(sObj);
                    }
                }
                res.add("inventory", slots);
            }

            res.addProperty("activeScreen", mc.screen != null ? mc.screen.getClass().getName() : null);
            return res;
        });
    }

        public JsonObject getCompactSnapshot(JsonObject args) {
        double nearbyRadius = Math.min(64.0, Math.max(1.0, JsonUtil.getDouble(args, "nearbyRadius", 16.0)));
        int maxEntities = Math.min(30, Math.max(0, JsonUtil.getInt(args, "maxEntities", 8)));
        boolean includeInventory = JsonUtil.getBool(args, "includeInventory", false);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            LocalPlayer player = mc.player;
            ClientLevel level = mc.level;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("inWorld", level != null && player != null);
            res.addProperty("fps", mc.getFps());
            if (mc.screen != null) {
                JsonObject gui = new JsonObject();
                gui.addProperty("screenClass", mc.screen.getClass().getName());
                if (mc.screen.getTitle() != null) {
                    gui.addProperty("title", mc.screen.getTitle().getString());
                }
                res.add("gui", gui);
            }

            JsonObject world = new JsonObject();
            world.addProperty("singleplayer", mc.isSingleplayer());
            ServerData sd = mc.getCurrentServer();
            if (sd != null) {
                world.addProperty("serverIp", sd.ip);
                world.addProperty("ping", sd.ping);
            }
            if (level != null) {
                world.addProperty("dimension", level.dimension().identifier().toString());
                world.addProperty("dayTime", level.getDayTime());
                world.addProperty("raining", level.isRaining());
                world.addProperty("thundering", level.isThundering());
                world.addProperty("entityCount", level.getEntityCount());
                world.addProperty("loadedChunks", level.getChunkSource().getLoadedChunksCount());
            }
            ClientPacketListener conn = mc.getConnection();
            if (conn != null) {
                world.addProperty("onlinePlayerCount", conn.getOnlinePlayers().size());
            }
            res.add("world", world);

            if (player != null && level != null) {
                JsonObject p = new JsonObject();
                p.addProperty("name", player.getName().getString());
                p.add("pos", JsonUtil.vec3(player.position()));
                p.addProperty("yaw", JsonUtil.round3(player.getYRot()));
                p.addProperty("pitch", JsonUtil.round3(player.getXRot()));
                p.addProperty("health", JsonUtil.round3(player.getHealth()));
                p.addProperty("maxHealth", JsonUtil.round3(player.getMaxHealth()));
                p.addProperty("food", player.getFoodData().getFoodLevel());
                p.addProperty("onGround", player.onGround());
                p.addProperty("activeEffects", player.getActiveEffects().size());
                Inventory inv = player.getInventory();
                p.addProperty("selectedSlot", inv.getSelectedSlot());
                p.add("mainHand", serializeItemStack(player.getMainHandItem(), false));
                if (!player.getOffhandItem().isEmpty()) {
                    p.add("offHand", serializeItemStack(player.getOffhandItem(), false));
                }
                if (includeInventory) {
                    JsonArray slots = new JsonArray();
                    for (int i = 0; i < inv.getContainerSize(); i++) {
                        ItemStack stack = inv.getItem(i);
                        if (!stack.isEmpty()) {
                            JsonObject sObj = serializeItemStack(stack, false);
                            sObj.addProperty("slot", i);
                            slots.add(sObj);
                        }
                    }
                    p.add("inventory", slots);
                }
                res.add("player", p);

                if (mc.hitResult != null && mc.hitResult.getType() != HitResult.Type.MISS) {
                    JsonObject target = new JsonObject();
                    target.addProperty("type", mc.hitResult.getType().name().toLowerCase(Locale.ROOT));
                    target.add("location", JsonUtil.vec3(mc.hitResult.getLocation()));
                    if (mc.hitResult instanceof BlockHitResult bhr) {
                        BlockPos bp = bhr.getBlockPos();
                        target.add("blockPos", JsonUtil.blockPos(bp));
                        target.addProperty("block", BuiltInRegistries.BLOCK.getKey(level.getBlockState(bp).getBlock()).toString());
                        target.addProperty("face", bhr.getDirection().getName());
                    } else if (mc.hitResult instanceof EntityHitResult ehr) {
                        Entity te = ehr.getEntity();
                        target.addProperty("entityId", te.getId());
                        target.addProperty("entityType", BuiltInRegistries.ENTITY_TYPE.getKey(te.getType()).toString());
                        target.addProperty("entityName", te.getName().getString());
                    }
                    res.add("crosshair", target);
                }

                if (maxEntities > 0) {
                    double r2 = nearbyRadius * nearbyRadius;
                    Vec3 pPos = player.position();
                    List<Entity> matches = new ArrayList<>();
                    for (Entity e : level.entitiesForRendering()) {
                        if (e == player) continue;
                        if (e.distanceToSqr(pPos) <= r2) {
                            matches.add(e);
                        }
                    }
                    matches.sort(Comparator.comparingDouble(e -> e.distanceToSqr(pPos)));
                    JsonArray nearby = new JsonArray();
                    int limit = Math.min(maxEntities, matches.size());
                    for (int i = 0; i < limit; i++) {
                        Entity e = matches.get(i);
                        JsonObject eo = new JsonObject();
                        eo.addProperty("id", e.getId());
                        eo.addProperty("type", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString());
                        String eName = e.getName().getString();
                        if (!eName.isEmpty()) eo.addProperty("name", eName);
                        eo.addProperty("dist", JsonUtil.round3(Math.sqrt(e.distanceToSqr(pPos))));
                        eo.add("pos", JsonUtil.vec3(e.position()));
                        if (e instanceof LivingEntity le) {
                            eo.addProperty("hp", JsonUtil.round3(le.getHealth()));
                        }
                        nearby.add(eo);
                    }
                    res.addProperty("nearbyEntityTotal", matches.size());
                    res.add("nearbyEntities", nearby);
                }
            }
            return res;
        });
    }

    public JsonObject getWorldInfo(JsonObject args) {
        boolean includePlayers = JsonUtil.getBool(args, "includePlayers", false);
        int maxPlayers = Math.min(250, Math.max(0, JsonUtil.getInt(args, "maxPlayers", 20)));
        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("inWorld", level != null);
            res.addProperty("activeScreen", mc.screen != null ? mc.screen.getClass().getName() : null);
            res.addProperty("fps", mc.getFps());
            res.addProperty("singleplayer", mc.isSingleplayer());

            ServerData sd = mc.getCurrentServer();
            if (sd != null) {
                JsonObject srv = new JsonObject();
                srv.addProperty("name", sd.name);
                srv.addProperty("ip", sd.ip);
                srv.addProperty("ping", sd.ping);
                res.add("server", srv);
            }

            if (level != null) {
                res.addProperty("dimension", level.dimension().identifier().toString());
                res.addProperty("gameTime", level.getGameTime());
                res.addProperty("dayTime", level.getDayTime());
                res.addProperty("raining", level.isRaining());
                res.addProperty("thundering", level.isThundering());
                res.addProperty("difficulty", level.getDifficulty().getKey());
                res.addProperty("minY", level.getMinY());
                res.addProperty("maxY", level.getMaxY());
                res.addProperty("entityCount", level.getEntityCount());
                res.addProperty("loadedChunks", level.getChunkSource().getLoadedChunksCount());
            }

            ClientPacketListener conn = mc.getConnection();
            if (conn != null) {
                var allPlayers = conn.getOnlinePlayers();
                res.addProperty("onlinePlayerCount", allPlayers.size());
                if (includePlayers && maxPlayers > 0) {
                    JsonArray online = new JsonArray();
                    int added = 0;
                    for (PlayerInfo pi : allPlayers) {
                        if (added >= maxPlayers) break;
                        JsonObject po = new JsonObject();
                        po.addProperty("name", pi.getProfile().name());
                        po.addProperty("uuid", pi.getProfile().id().toString());
                        po.addProperty("latency", pi.getLatency());
                        po.addProperty("gameMode", pi.getGameMode() != null ? pi.getGameMode().getName() : "unknown");
                        online.add(po);
                        added++;
                    }
                    res.add("onlinePlayers", online);
                    if (allPlayers.size() > added) {
                        res.addProperty("onlinePlayersTruncated", true);
                    }
                }
            }
            return res;
        });
    }

    public JsonObject getChunkSummary(JsonObject args) {
        int chunkRadius = Math.min(16, Math.max(1, JsonUtil.getInt(args, "chunkRadius", 6)));
        int topN = Math.min(50, Math.max(1, JsonUtil.getInt(args, "topN", 15)));

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            LocalPlayer player = mc.player;
            if (level == null || player == null) return JsonUtil.error("Not in a world.");

            int pcx = player.blockPosition().getX() >> 4;
            int pcz = player.blockPosition().getZ() >> 4;

            Map<Long, Integer> entityPerChunk = new HashMap<>();
            for (Entity e : level.entitiesForRendering()) {
                int cx = e.blockPosition().getX() >> 4;
                int cz = e.blockPosition().getZ() >> 4;
                long key = (((long) cx) << 32) | (cz & 0xffffffffL);
                entityPerChunk.merge(key, 1, Integer::sum);
            }

            List<JsonObject> chunkInfos = new ArrayList<>();
            int loadedInArea = 0;
            int totalBlockEntities = 0;

            for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
                for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
                    int cx = pcx + dx;
                    int cz = pcz + dz;
                    LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
                    if (chunk == null) continue;
                    loadedInArea++;
                    int beCount = chunk.getBlockEntities().size();
                    totalBlockEntities += beCount;
                    long key = (((long) cx) << 32) | (cz & 0xffffffffL);
                    int entCount = entityPerChunk.getOrDefault(key, 0);
                    if (beCount > 0 || entCount > 0) {
                        JsonObject co = new JsonObject();
                        co.addProperty("chunkX", cx);
                        co.addProperty("chunkZ", cz);
                        co.addProperty("entities", entCount);
                        co.addProperty("blockEntities", beCount);
                        co.addProperty("score", entCount + beCount * 2);
                        chunkInfos.add(co);
                    }
                }
            }

            chunkInfos.sort((a, b) -> Integer.compare(b.get("score").getAsInt(), a.get("score").getAsInt()));
            JsonArray hotspots = new JsonArray();
            for (int i = 0; i < Math.min(topN, chunkInfos.size()); i++) {
                hotspots.add(chunkInfos.get(i));
            }

            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("playerChunkX", pcx);
            res.addProperty("playerChunkZ", pcz);
            res.addProperty("chunkRadius", chunkRadius);
            res.addProperty("loadedChunksInArea", loadedInArea);
            res.addProperty("totalLoadedChunks", level.getChunkSource().getLoadedChunksCount());
            res.addProperty("totalBlockEntitiesInArea", totalBlockEntities);
            res.addProperty("totalEntities", level.getEntityCount());
            res.add("hotspots", hotspots);
            return res;
        });
    }

    public static JsonObject serializeItemStack(ItemStack stack) {
        return serializeItemStack(stack, false);
    }

    public static JsonObject serializeItemStack(ItemStack stack, boolean includeRawComponents) {
        JsonObject o = new JsonObject();
        if (stack == null || stack.isEmpty()) {
            o.addProperty("empty", true);
            return o;
        }
        o.addProperty("empty", false);
        o.addProperty("id", String.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem())));
        o.addProperty("count", stack.getCount());
        o.addProperty("maxStackSize", stack.getMaxStackSize());
        o.addProperty("name", stack.getHoverName().getString());
        if (stack.isDamageableItem()) {
            o.addProperty("damage", stack.getDamageValue());
            o.addProperty("maxDamage", stack.getMaxDamage());
        }
        if (!stack.getComponentsPatch().isEmpty()) {
            o.addProperty("hasCustomComponents", true);
            if (includeRawComponents) {
                o.addProperty("componentsPatch", JsonUtil.truncate(stack.getComponentsPatch().toString(), 400));
            }
        }
        return o;
    }

    public JsonObject getAgentContext(JsonObject args) {
        double entityRadius = Math.min(128.0, Math.max(4.0, JsonUtil.getDouble(args, "entityRadius", 32.0)));
        int maxEntities = Math.min(50, Math.max(0, JsonUtil.getInt(args, "maxEntities", 12)));
        double rayDistance = Math.min(64.0, Math.max(1.0, JsonUtil.getDouble(args, "raycastDistance", 16.0)));
        boolean includeHotbar = JsonUtil.getBool(args, "includeHotbar", true);

        return dispatcher.call(() -> {
            Minecraft mc = Minecraft.getInstance();
            ClientLevel level = mc.level;
            LocalPlayer player = mc.player;
            JsonObject res = new JsonObject();
            res.addProperty("ok", true);
            res.addProperty("inWorld", level != null && player != null);
            res.addProperty("fps", mc.getFps());
            res.addProperty("windowFocused", mc.isWindowActive());

            JsonObject gui = new JsonObject();
            gui.addProperty("hasScreen", mc.screen != null);
            if (mc.screen != null) {
                gui.addProperty("screenClass", mc.screen.getClass().getSimpleName());
                gui.addProperty("title", mc.screen.getTitle().getString());
            }
            res.add("gui", gui);

            if (level == null || player == null) {
                return res;
            }

            JsonObject world = new JsonObject();
            world.addProperty("dimension", level.dimension().identifier().toString());
            world.addProperty("dayTime", level.getDayTime());
            world.addProperty("raining", level.isRaining());
            world.addProperty("thundering", level.isThundering());
            world.addProperty("difficulty", level.getDifficulty().getKey());
            world.addProperty("loadedChunks", level.getChunkSource().getLoadedChunksCount());
            world.addProperty("entityCount", level.getEntityCount());
            ClientPacketListener conn = mc.getConnection();
            if (conn != null) {
                world.addProperty("onlinePlayerCount", conn.getOnlinePlayers().size());
            }
            res.add("world", world);

            JsonObject pObj = new JsonObject();
            pObj.addProperty("name", player.getName().getString());
            pObj.add("pos", JsonUtil.vec3(player.position()));
            pObj.addProperty("yaw", JsonUtil.round3(player.getYRot()));
            pObj.addProperty("pitch", JsonUtil.round3(player.getXRot()));
            pObj.addProperty("health", player.getHealth());
            pObj.addProperty("maxHealth", player.getMaxHealth());
            pObj.addProperty("food", player.getFoodData().getFoodLevel());
            pObj.addProperty("onGround", player.onGround());
            if (mc.gameMode != null) {
                pObj.addProperty("gameMode", mc.gameMode.getPlayerMode().getName());
            }
            Inventory inv = player.getInventory();
            pObj.addProperty("selectedSlot", inv.getSelectedSlot());
            pObj.add("mainHand", serializeItemStack(player.getMainHandItem(), false));
            pObj.add("offHand", serializeItemStack(player.getOffhandItem(), false));
            if (includeHotbar) {
                JsonArray hotbar = new JsonArray();
                for (int i = 0; i < 9; i++) {
                    ItemStack st = inv.getItem(i);
                    if (!st.isEmpty()) {
                        JsonObject so = serializeItemStack(st, false);
                        so.addProperty("slot", i);
                        hotbar.add(so);
                    }
                }
                pObj.add("hotbar", hotbar);
            }
            res.add("player", pObj);

            // Compact crosshair raycast in the same frame
            Vec3 eye = player.getEyePosition(1.0f);
            Vec3 look = player.getViewVector(1.0f);
            Vec3 end = eye.add(look.scale(rayDistance));
            BlockHitResult blockHit = level.clip(new ClipContext(eye, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));
            JsonObject ray = new JsonObject();
            ray.addProperty("hitType", blockHit.getType().name());
            if (blockHit.getType() == HitResult.Type.BLOCK) {
                BlockPos bp = blockHit.getBlockPos();
                BlockState bs = level.getBlockState(bp);
                ray.add("blockPos", JsonUtil.blockPos(bp));
                ray.addProperty("blockId", String.valueOf(BuiltInRegistries.BLOCK.getKey(bs.getBlock())));
                ray.addProperty("distance", JsonUtil.round3(eye.distanceTo(blockHit.getLocation())));
                ray.addProperty("face", blockHit.getDirection().getName());
            }
            res.add("lookingAt", ray);

            // Closest entities within entityRadius
            if (maxEntities > 0) {
                Vec3 origin = player.position();
                double rSq = entityRadius * entityRadius;
                List<EntityDist> matches = new ArrayList<>();
                for (Entity e : level.entitiesForRendering()) {
                    if (e == player) continue;
                    double dSq = e.position().distanceToSqr(origin);
                    if (dSq > rSq) continue;
                    String typeId = String.valueOf(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()));
                    String dName = e.getDisplayName() != null ? e.getDisplayName().getString() : e.getName().getString();
                    matches.add(new EntityDist(e, Math.sqrt(dSq), typeId, dName));
                }
                matches.sort(Comparator.comparingDouble(EntityDist::distance));
                JsonArray nearby = new JsonArray();
                int lim = Math.min(matches.size(), maxEntities);
                for (int i = 0; i < lim; i++) {
                    EntityDist ed = matches.get(i);
                    JsonObject eo = new JsonObject();
                    eo.addProperty("id", ed.entity().getId());
                    eo.addProperty("type", ed.typeId());
                    eo.addProperty("name", ed.displayName());
                    eo.addProperty("distance", JsonUtil.round3(ed.distance()));
                    eo.add("pos", JsonUtil.vec3(ed.entity().position()));
                    nearby.add(eo);
                }
                JsonObject entSummary = new JsonObject();
                entSummary.addProperty("radius", entityRadius);
                entSummary.addProperty("totalInRadius", matches.size());
                entSummary.add("closest", nearby);
                res.add("nearbyEntities", entSummary);
            }
            return res;
        });
    }

    private static JsonObject serializeEntity(Entity e, double dist, String typeId, String displayName) {
        JsonObject o = new JsonObject();
        o.addProperty("id", e.getId());
        o.addProperty("uuid", e.getStringUUID());
        o.addProperty("type", typeId);
        o.addProperty("class", e.getClass().getName());
        o.addProperty("name", displayName);
        o.addProperty("distance", JsonUtil.round3(dist));
        o.add("pos", JsonUtil.vec3(e.position()));
        o.add("velocity", JsonUtil.vec3(e.getDeltaMovement()));
        o.add("boundingBox", JsonUtil.aabb(e.getBoundingBox()));
        o.addProperty("yaw", JsonUtil.round3(e.getYRot()));
        o.addProperty("pitch", JsonUtil.round3(e.getXRot()));
        o.addProperty("onGround", e.onGround());
        o.addProperty("pose", e.getPose().name());

        if (e instanceof LivingEntity le) {
            o.addProperty("health", le.getHealth());
            o.addProperty("maxHealth", le.getMaxHealth());
            o.addProperty("armor", le.getArmorValue());
            o.add("mainHand", serializeItemStack(le.getMainHandItem()));
        }
        if (e instanceof ItemEntity ie) {
            o.add("item", serializeItemStack(ie.getItem()));
        }
        if (e instanceof Player p) {
            o.addProperty("playerName", p.getName().getString());
        }
        return o;
    }

    private static JsonObject serializeBlock(ClientLevel level, BlockPos pos, BlockState state, BlockEntity be, boolean includeBeNbt) {
        JsonObject o = new JsonObject();
        o.add("pos", JsonUtil.blockPos(pos));
        o.addProperty("id", String.valueOf(BuiltInRegistries.BLOCK.getKey(state.getBlock())));
        if (!state.getProperties().isEmpty()) {
            JsonObject props = new JsonObject();
            for (Property<?> p : state.getProperties()) {
                props.addProperty(p.getName(), String.valueOf(state.getValue(p)));
            }
            o.add("properties", props);
        }
        if (be != null) {
            o.addProperty("hasBlockEntity", true);
            o.addProperty("blockEntityType", String.valueOf(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType())));
            o.addProperty("blockEntityClass", be.getClass().getName());
            if (includeBeNbt) {
                try {
                    CompoundTag tag = be.getUpdateTag(level.registryAccess());
                    if (tag != null && !tag.isEmpty()) {
                        o.addProperty("nbt", JsonUtil.truncate(tag.toString(), 600));
                    }
                } catch (Throwable ignored) {}
            }
        }
        return o;
    }

    private record EntityDist(Entity entity, double distance, String typeId, String displayName) {}
}