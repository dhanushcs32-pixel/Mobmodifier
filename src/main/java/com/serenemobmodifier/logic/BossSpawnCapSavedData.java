package com.serenemobmodifier.logic;

import com.serenemobmodifier.SereneMobModifier;
import com.serenemobmodifier.config.MobModifierConfig;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.saveddata.SavedData;

import java.util.*;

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

    private final Map<String, Set<UUID>> trackedByPattern = new HashMap<>();

    public BossSpawnCapSavedData() {}

    public static BossSpawnCapSavedData get(ServerLevel level) {
        return level.getDataStorage().computeIfAbsent(FACTORY, DATA_NAME);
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
    public CompoundTag save(CompoundTag tag, HolderLookup.Provider provider) {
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

    public static List<SpawnCapRule> getMatchingRules(String entityId) {
        if (entityId == null || entityId.isEmpty()) return Collections.emptyList();
        List<? extends String> raw = MobModifierConfig.SPAWN_CAPS.get();
        if (raw == null || raw.isEmpty()) return Collections.emptyList();

        List<SpawnCapRule> matched = new ArrayList<>();
        for (String entry : raw) {
            String[] t = entry.split("\\|");
            if (t.length < 3) continue;
            String pattern = t[0].trim().toLowerCase(Locale.ROOT);
            if (!matchesGlob(entityId.toLowerCase(Locale.ROOT), pattern)) continue;
            try {
                int maxCount = Math.max(0, Integer.parseInt(t[1].trim()));
                double radius = Math.max(0.0, Double.parseDouble(t[2].trim()));
                double minDist = t.length >= 4 ? Math.max(0.0, Double.parseDouble(t[3].trim())) : 0.0;
                matched.add(new SpawnCapRule(pattern, maxCount, radius, minDist));
            } catch (NumberFormatException ignored) {}
        }
        return matched;
    }

    public static boolean isBlocked(ServerLevel level, String entityId, double x, double z) {
        List<SpawnCapRule> rules = getMatchingRules(entityId);
        if (rules.isEmpty()) return false;

        BossSpawnCapSavedData data = get(level);
        double distSq = x * x + z * z;
        for (SpawnCapRule rule : rules) {
            if (rule.minDistance() > 0.0 && distSq < rule.minDistance() * rule.minDistance()) {
                return true;
            }
            if (distSq <= rule.radius() * rule.radius()) {
                Set<UUID> existing = data.trackedByPattern.get(rule.pattern());
                if (existing != null && existing.size() >= rule.maxCount()) {
                    return true;
                }
                if (rule.maxCount() == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean tryClaim(ServerLevel level, String entityId, UUID uuid, double x, double z) {
        List<SpawnCapRule> rules = getMatchingRules(entityId);
        if (rules.isEmpty()) return true;

        BossSpawnCapSavedData data = get(level);
        double distSq = x * x + z * z;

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

    public static void recordExisting(ServerLevel level, String entityId, UUID uuid, double x, double z) {
        List<SpawnCapRule> rules = getMatchingRules(entityId);
        if (rules.isEmpty()) return;

        BossSpawnCapSavedData data = get(level);
        double distSq = x * x + z * z;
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

    public static void release(ServerLevel level, String entityId, UUID uuid) {
        BossSpawnCapSavedData data = get(level);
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

