package com.serenemobmodifier.logic;

import com.serenemobmodifier.SereneMobModifier;
import com.serenemobmodifier.config.MobModifierConfig;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists regional spawn caps (e.g. max 2 Leviathans / Krakens within 100,000 blocks of 0,0)
 * per dimension so unloaded bosses still count toward the cap until killed.
 */
public class BossSpawnCapSavedData extends SavedData {

    public static final String DATA_NAME = "serenemobmodifier_boss_spawn_caps";

    public static final Factory<BossSpawnCapSavedData> FACTORY = new Factory<>(
            BossSpawnCapSavedData::new,
            BossSpawnCapSavedData::load,
            null
    );

    public record SpawnCapRule(String pattern, int maxCount, double radius, double minDistance) {}

    private static final Map<ServerLevel, BossSpawnCapSavedData> LEVEL_CACHE = new ConcurrentHashMap<>();
    private static volatile List<String> cachedRawSpawnCaps = null;
    private static volatile List<SpawnCapRule> cachedParsedSpawnCaps = Collections.emptyList();

    public static void invalidateRuleCache() {
        cachedRawSpawnCaps = null;
        cachedParsedSpawnCaps = Collections.emptyList();
    }

    private final Map<String, Set<UUID>> trackedByPattern = new HashMap<>();

    public BossSpawnCapSavedData() {}

    public static BossSpawnCapSavedData preload(ServerLevel level) {
        BossSpawnCapSavedData data = level.getDataStorage().computeIfAbsent(FACTORY, DATA_NAME);
        LEVEL_CACHE.put(level, data);
        return data;
    }

    public static void unload(ServerLevel level) {
        LEVEL_CACHE.remove(level);
    }

    public static void clearCache() {
        LEVEL_CACHE.clear();
    }

    public static BossSpawnCapSavedData get(ServerLevel level) {
        BossSpawnCapSavedData cached = LEVEL_CACHE.get(level);
        if (cached != null) return cached;
        if (level.getServer() != null && !level.getServer().isSameThread()) return null;
        return preload(level);
    }

    /**
     * True when a 3rd-party (non-minecraft) hostile mob tries to spawn inside the configured
     * Overworld safe zone around (0, 0). Respects the MobModifier rule's "Hostile to Players" toggle,
     * falling back to native Monster/Enemy classification when no rule matches.
     */
    public static boolean isBlockedByThirdPartyDistance(ServerLevel level, String entityId, EntityType<?> type,
                                                        Mob mobOrNull, double x, double z) {
        if (level == null || level.dimension() != Level.OVERWORLD) return false;
        if (entityId == null || entityId.startsWith("minecraft:")) return false;
        double minDist = MobModifierConfig.getThirdPartyHostileMinDistance();
        if (minDist <= 0.0) return false;
        if ((x * x + z * z) >= (minDist * minDist)) return false;

        if (!MobModifierConfig.SPEC.isLoaded() || MobModifierConfig.GLOBAL_ENABLE.get()) {
            Boolean ruleHostile = MobModifierApplier.getRuleHostileFlag(entityId);
            if (ruleHostile != null) return ruleHostile;
        }
        return (type != null && type.getCategory() == MobCategory.MONSTER) || (mobOrNull instanceof Enemy);
    }

    public static BossSpawnCapSavedData load(CompoundTag tag, HolderLookup.Provider provider) {
        BossSpawnCapSavedData data = new BossSpawnCapSavedData();
        CompoundTag tracked = tag.getCompound("Tracked");
        for (String key : tracked.getAllKeys()) {
            ListTag list = tracked.getList(key, Tag.TAG_STRING);
            Set<UUID> ids = new HashSet<>();
            for (int i = 0; i < list.size(); i++) {
                try {
                    ids.add(UUID.fromString(list.getString(i)));
                } catch (IllegalArgumentException ignored) {}
            }
            if (!ids.isEmpty()) {
                data.trackedByPattern.put(key, ids);
            }
        }
        return data;
    }

    @Override
    public synchronized CompoundTag save(CompoundTag tag, HolderLookup.Provider provider) {
        CompoundTag tracked = new CompoundTag();
        for (Map.Entry<String, Set<UUID>> entry : trackedByPattern.entrySet()) {
            ListTag list = new ListTag();
            for (UUID uuid : entry.getValue()) {
                list.add(StringTag.valueOf(uuid.toString()));
            }
            tracked.put(entry.getKey(), list);
        }
        tag.put("Tracked", tracked);
        return tag;
    }

    private static List<SpawnCapRule> getParsedRules() {
        if (!MobModifierConfig.SPEC.isLoaded()) return Collections.emptyList();
        List<? extends String> raw = MobModifierConfig.SPAWN_CAPS.get();
        if (raw == null || raw.isEmpty()) return Collections.emptyList();

        List<String> snapshot = cachedRawSpawnCaps;
        if (snapshot != null && snapshot.equals(raw)) {
            return cachedParsedSpawnCaps;
        }

        List<String> copy = new ArrayList<>(raw.size());
        List<SpawnCapRule> parsed = new ArrayList<>(raw.size());
        for (String entry : raw) {
            copy.add(entry);
            String[] t = entry.split("\\|");
            if (t.length < 3) continue;
            String pattern = t[0].trim().toLowerCase(Locale.ROOT);
            if (pattern.startsWith("mythsofthesea:")) {
                pattern = "myths_of_the_sea:" + pattern.substring("mythsofthesea:".length());
            }
            try {
                int maxCount = Math.max(0, Integer.parseInt(t[1].trim()));
                double radius = Math.max(0.0, Double.parseDouble(t[2].trim()));
                double minDist = t.length >= 4 ? Math.max(0.0, Double.parseDouble(t[3].trim())) : 0.0;
                parsed.add(new SpawnCapRule(pattern, maxCount, radius, minDist));
            } catch (NumberFormatException ignored) {}
        }
        List<SpawnCapRule> immutable = List.copyOf(parsed);
        cachedParsedSpawnCaps = immutable;
        cachedRawSpawnCaps = List.copyOf(copy);
        return immutable;
    }

    public static List<SpawnCapRule> getMatchingRules(String entityId) {
        if (entityId == null || entityId.isEmpty()) return Collections.emptyList();
        List<SpawnCapRule> all = getParsedRules();
        if (all.isEmpty()) return Collections.emptyList();

        String lowerId = entityId.toLowerCase(Locale.ROOT);
        List<SpawnCapRule> matched = null;
        for (SpawnCapRule rule : all) {
            if (matchesGlob(lowerId, rule.pattern())) {
                if (matched == null) matched = new ArrayList<>(2);
                matched.add(rule);
            }
        }
        return matched != null ? matched : Collections.emptyList();
    }

    public static boolean isBlocked(ServerLevel level, String entityId, double x, double z) {
        List<SpawnCapRule> rules = getMatchingRules(entityId);
        if (rules.isEmpty()) return false;

        double distSq = x * x + z * z;
        for (SpawnCapRule rule : rules) {
            if (rule.minDistance() > 0.0 && distSq < rule.minDistance() * rule.minDistance()) {
                return true;
            }
            if (distSq <= rule.radius() * rule.radius() && rule.maxCount() == 0) {
                return true;
            }
        }

        BossSpawnCapSavedData data = get(level);
        if (data == null) return false;
        synchronized (data) {
            for (SpawnCapRule rule : rules) {
                if (distSq <= rule.radius() * rule.radius()) {
                    Set<UUID> existing = data.trackedByPattern.get(rule.pattern());
                    if (existing != null && existing.size() >= rule.maxCount()) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public static boolean tryClaim(ServerLevel level, String entityId, UUID uuid, double x, double z) {
        List<SpawnCapRule> rules = getMatchingRules(entityId);
        if (rules.isEmpty()) return true;

        double distSq = x * x + z * z;
        for (SpawnCapRule rule : rules) {
            if (rule.minDistance() > 0.0 && distSq < rule.minDistance() * rule.minDistance()) {
                return false;
            }
            if (distSq <= rule.radius() * rule.radius() && rule.maxCount() == 0) {
                return false;
            }
        }

        BossSpawnCapSavedData data = get(level);
        if (data == null) return true;

        synchronized (data) {
            for (SpawnCapRule rule : rules) {
                if (rule.minDistance() > 0.0 && distSq < rule.minDistance() * rule.minDistance()) {
                    return false;
                }
                if (distSq <= rule.radius() * rule.radius()) {
                    Set<UUID> existing = data.trackedByPattern.get(rule.pattern());
                    int count = existing == null ? 0 : existing.size();
                    boolean alreadyTracked = existing != null && existing.contains(uuid);
                    if (!alreadyTracked && count >= rule.maxCount()) {
                        return false;
                    }
                }
            }

            boolean changed = false;
            for (SpawnCapRule rule : rules) {
                if (distSq <= rule.radius() * rule.radius()) {
                    Set<UUID> set = data.trackedByPattern.computeIfAbsent(rule.pattern(), k -> new HashSet<>());
                    if (set.add(uuid)) {
                        changed = true;
                    }
                }
            }
            if (changed) {
                data.setDirty();
                SereneMobModifier.LOGGER.info("[SereneMobModifier] Claimed regional boss spawn slot for {} at ({}, {}) [UUID: {}]",
                        entityId, (int) x, (int) z, uuid);
            }
            return true;
        }
    }

    public static void recordExisting(ServerLevel level, String entityId, UUID uuid, double x, double z) {
        List<SpawnCapRule> rules = getMatchingRules(entityId);
        if (rules.isEmpty()) return;

        BossSpawnCapSavedData data = get(level);
        if (data == null) return;
        double distSq = x * x + z * z;
        synchronized (data) {
            boolean changed = false;
            for (SpawnCapRule rule : rules) {
                if (distSq <= rule.radius() * rule.radius()) {
                    Set<UUID> set = data.trackedByPattern.computeIfAbsent(rule.pattern(), k -> new HashSet<>());
                    if (set.add(uuid)) {
                        changed = true;
                    }
                }
            }
            if (changed) {
                data.setDirty();
            }
        }
    }

    public static void release(ServerLevel level, String entityId, UUID uuid) {
        BossSpawnCapSavedData data = get(level);
        if (data == null) return;
        synchronized (data) {
            boolean changed = false;
            for (Set<UUID> set : data.trackedByPattern.values()) {
                if (set.remove(uuid)) {
                    changed = true;
                }
            }
            if (changed) {
                data.setDirty();
                SereneMobModifier.LOGGER.info("[SereneMobModifier] Released regional boss spawn slot for {} [UUID: {}]", entityId, uuid);
            }
        }
    }

    public static List<String> describeCaps(ServerLevel level) {
        List<SpawnCapRule> rules = getParsedRules();
        List<String> lines = new ArrayList<>();
        if (rules.isEmpty()) {
            lines.add("No spawnCap rules configured.");
            return lines;
        }
        BossSpawnCapSavedData data = get(level);
        for (SpawnCapRule rule : rules) {
            int tracked = 0;
            if (data != null) {
                synchronized (data) {
                    Set<UUID> set = data.trackedByPattern.get(rule.pattern());
                    tracked = set == null ? 0 : set.size();
                }
            }
            lines.add(String.format(Locale.ROOT, "%s -> %d/%d tracked (radius %.0f, minDist %.0f)",
                    rule.pattern(), tracked, rule.maxCount(), rule.radius(), rule.minDistance()));
        }
        return lines;
    }

    /** Simple '*' glob matcher (case-insensitive inputs expected). */
    public static boolean matchesGlob(String text, String pattern) {
        int t = 0, p = 0, starIdx = -1, matchIdx = 0;
        while (t < text.length()) {
            if (p < pattern.length() && pattern.charAt(p) == text.charAt(t)) {
                t++;
                p++;
            } else if (p < pattern.length() && pattern.charAt(p) == '*') {
                starIdx = p++;
                matchIdx = t;
            } else if (starIdx != -1) {
                p = starIdx + 1;
                t = ++matchIdx;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }
}
