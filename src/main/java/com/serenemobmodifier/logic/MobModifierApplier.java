package com.serenemobmodifier.logic;

import com.serenemobmodifier.SereneMobModifier;
import com.serenemobmodifier.config.MobModifierConfig;
import com.serenemobmodifier.logic.ai.AttackAndBoardShipGoal;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import com.serenemobmodifier.logic.cerbon.CerbonsApiBridge;
import com.serenemobmodifier.logic.spine.SereneBodyPartEntity;
import com.serenemobmodifier.logic.spine.SpineSegmentManager;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeModifier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.ai.goal.MeleeAttackGoal;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.ai.goal.target.NearestAttackableTargetGoal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.entity.PartEntity;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

public class MobModifierApplier {

    private static final Set<LivingEntity> TRACKED_SCALED_ENTITIES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static final Set<LivingEntity> HITBOX_MODIFIED_ENTITIES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private record HostileRuleCache(List<String> rules, ConcurrentHashMap<String, java.util.Optional<Boolean>> map) {}
    private static volatile HostileRuleCache hostileRuleCache = null;

    public static void invalidateRuleCache() {
        hostileRuleCache = null;
        REPORTED_BAD_RULES.clear();
    }

    public static void clearCaches() {
        TRACKED_SCALED_ENTITIES.clear();
        HITBOX_MODIFIED_ENTITIES.clear();
        PART_TRACKING.clear();
        invalidateRuleCache();
    }

    public static boolean hasTrackedScaledEntities() {
        return !TRACKED_SCALED_ENTITIES.isEmpty();
    }

    public static void untrackEntity(LivingEntity entity) {
        if (entity != null) {
            TRACKED_SCALED_ENTITIES.remove(entity);
            HITBOX_MODIFIED_ENTITIES.remove(entity);
        }
    }

    public static void trackScaledEntity(LivingEntity entity) {
        if (entity == null || entity instanceof Player || entity.getType() == EntityType.ARMOR_STAND || !entity.isAlive()) return;
        if (isScaledOrMultipart(entity)) {
            TRACKED_SCALED_ENTITIES.add(entity);
        } else {
            TRACKED_SCALED_ENTITIES.remove(entity);
        }
    }

    public static boolean isTrueMultipart(LivingEntity entity) {
        if (entity == null) return false;
        if (CerbonsApiBridge.isCerbonsMultipart(entity)
                || SpineSegmentManager.hasSpineSegments(entity)
                || entity.isMultipartEntity()) {
            return true;
        }
        List<Field> fields = getSubPartFields(entity.getClass());
        return !fields.isEmpty() && !getAllSubParts(entity).isEmpty();
    }

    public static boolean isScaledOrMultipart(LivingEntity entity) {
        if (entity == null) return false;
        return Math.abs(entity.getScale() - 1.0F) > 0.01F || isTrueMultipart(entity);
    }

    public static List<LivingEntity> getTrackedScaledEntities() {
        synchronized (TRACKED_SCALED_ENTITIES) {
            return new ArrayList<>(TRACKED_SCALED_ENTITIES);
        }
    }

    /**
     * Single shared source of truth for all active world-space hitbox segment AABBs.
     * Used by HitboxParticleOutliner, MobModifierCommand, Projectile Sweep, and Player Melee Attack.
     */
    public static List<AABB> getActiveHitboxSegments(LivingEntity entity) {
        if (entity == null) return Collections.emptyList();

        // 1. CerbonsAPI Multipart Entities (Leviathan, Kraken, Abaia, etc.)
        if (CerbonsApiBridge.isCerbonsMultipart(entity)) {
            List<AABB> cerbonBoxes = CerbonsApiBridge.getCerbonsPartBoxes(entity);
            if (!cerbonBoxes.isEmpty()) {
                return cerbonBoxes;
            }
        }

        // 2. Serene IK Spine Segments
        List<SereneBodyPartEntity> spineSegs = SpineSegmentManager.getSegments(entity);
        if (!spineSegs.isEmpty()) {
            List<AABB> boxes = new ArrayList<>(spineSegs.size());
            for (SereneBodyPartEntity seg : spineSegs) {
                if (seg != null) {
                    boxes.add(seg.getBoundingBox());
                }
            }
            return boxes;
        }

        // 3. Multi-Part Sub-Parts
        List<Entity> subParts = getAllSubParts(entity);
        if (!subParts.isEmpty()) {
            List<AABB> boxes = new ArrayList<>(subParts.size());
            for (Entity part : subParts) {
                if (part != null && part != entity) {
                    boxes.add(part.getBoundingBox());
                }
            }
            if (!boxes.isEmpty()) {
                return boxes;
            }
        }

        // 4. Fallback to main bounding box
        AABB bb = entity.getBoundingBox();
        return bb != null ? List.of(bb) : Collections.emptyList();
    }

    public static final ResourceLocation SCALE_MOD_ID = ResourceLocation.fromNamespaceAndPath(SereneMobModifier.MOD_ID, "scale");
    public static final ResourceLocation HEALTH_MOD_ID = ResourceLocation.fromNamespaceAndPath(SereneMobModifier.MOD_ID, "health");
    public static final ResourceLocation DAMAGE_MOD_ID = ResourceLocation.fromNamespaceAndPath(SereneMobModifier.MOD_ID, "attack_damage");
    public static final ResourceLocation SPEED_MOD_ID = ResourceLocation.fromNamespaceAndPath(SereneMobModifier.MOD_ID, "movement_speed");
    public static final ResourceLocation FOLLOW_MOD_ID = ResourceLocation.fromNamespaceAndPath(SereneMobModifier.MOD_ID, "follow_range");
    public static final ResourceLocation KNOCKBACK_MOD_ID = ResourceLocation.fromNamespaceAndPath(SereneMobModifier.MOD_ID, "knockback_resistance");

    public static final String NBT_HEALTH_INITIALIZED = "SereneMobHealthInitialized";

    /** Invalid rule strings already reported, so a bad rule is logged once instead of on every entity join. */
    private static final java.util.Set<String> REPORTED_BAD_RULES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static void reportBadRule(String rule, String reason) {
        if (REPORTED_BAD_RULES.add(rule)) {
            SereneMobModifier.LOGGER.error("[SereneMobModifier] Ignoring invalid rule '{}': {}", rule, reason);
        }
    }

    public static class SereneAttackPlayerGoal extends NearestAttackableTargetGoal<Player> {
        public SereneAttackPlayerGoal(Mob mob) {
            super(mob, Player.class, true);
        }
    }

    /**
     * Basic melee behaviour for mobs that were made hostile but have no attack AI of their own (cows, sheep,
     * fish, ...). Without it they would acquire a player as target and then just stand there.
     * Uses canPerformAttack to ensure attack reach accounts for the mob's scaled bounding box width.
     */
    public static class SereneMeleeGoal extends MeleeAttackGoal {
        public SereneMeleeGoal(PathfinderMob mob) {
            super(mob, 1.2D, true);
        }

        @Override
        protected boolean canPerformAttack(LivingEntity attackTarget) {
            if (!this.isTimeToAttack()) return false;
            if (this.mob.isWithinMeleeAttackRange(attackTarget)) return true;
            double reach = (this.mob.getBbWidth() * 0.5) + (attackTarget.getBbWidth() * 0.5) + 0.8;
            return this.mob.distanceToSqr(attackTarget) <= (reach * reach)
                    && this.mob.getSensing().hasLineOfSight(attackTarget);
        }
    }

    private static boolean hasOwnAttackGoal(Mob mob) {
        if (CerbonsApiBridge.isCerbonsMultipart(mob) || SpineSegmentManager.hasSpineSegments(mob)) {
            return true;
        }
        return mob.goalSelector.getAvailableGoals().stream()
                .map(WrappedGoal::getGoal)
                .anyMatch(g -> {
                    if (g instanceof SereneMeleeGoal || g instanceof AttackAndBoardShipGoal) return false;
                    if (g instanceof MeleeAttackGoal) return true;
                    String n = g.getClass().getSimpleName().toLowerCase(Locale.ROOT);
                    return n.contains("attack") || n.contains("bite") || n.contains("melee")
                            || n.contains("lunge") || n.contains("strike") || n.contains("combat");
                });
    }

    public static boolean applyMatchingRules(LivingEntity entity) {
        if (entity == null || entity instanceof Player || entity.getType() == EntityType.ARMOR_STAND
                || !MobModifierConfig.SPEC.isLoaded()) {
            return false;
        }
        ResourceLocation entityId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        String fullId = entityId.toString();
        String namespace = entityId.getNamespace();

        List<?> rules = MobModifierConfig.MODIFIER_RULES.get();
        if (rules == null || rules.isEmpty()) {
            return false;
        }

        // Two passes so that an exact entity-id rule always beats a namespace wildcard,
        // regardless of where each sits in the config list (the GUI appends new rules at the end).
        for (int pass = 0; pass < 2; pass++) {
            boolean wildcardPass = pass == 1;
            for (Object ruleObj : rules) {
                String ruleStr = String.valueOf(ruleObj);
                String[] tokens = ruleStr.split("\\|");
                if (tokens.length < 8) {
                    if (pass == 0) reportBadRule(ruleStr, "expected at least 8 '|'-separated fields");
                    continue;
                }

                String pattern = tokens[0].trim();
                boolean isWildcard = pattern.endsWith(":*");
                if (isWildcard != wildcardPass) continue;

                boolean match;
                if (isWildcard) {
                    String targetNamespace = pattern.substring(0, pattern.length() - 2);
                    match = namespace.equalsIgnoreCase(targetNamespace);
                } else {
                    match = fullId.equalsIgnoreCase(pattern);
                }
                if (!match) continue;

                try {
                    double scaleMult = Double.parseDouble(tokens[1].trim().replace(',', '.'));
                    double healthMult = Double.parseDouble(tokens[2].trim().replace(',', '.'));
                    double damageMult = Double.parseDouble(tokens[3].trim().replace(',', '.'));
                    double speedMult = Double.parseDouble(tokens[4].trim().replace(',', '.'));
                    double followRange = Double.parseDouble(tokens[5].trim().replace(',', '.'));
                    boolean hostileToPlayers = Boolean.parseBoolean(tokens[6].trim());
                    boolean targetBoats = Boolean.parseBoolean(tokens[7].trim());
                    if (!Double.isFinite(scaleMult) || !Double.isFinite(healthMult) || !Double.isFinite(damageMult)
                            || !Double.isFinite(speedMult) || !Double.isFinite(followRange)) {
                        reportBadRule(ruleStr, "non-finite numeric value");
                        continue;
                    }

                    double knockbackVal = 0.0;
                    if (tokens.length >= 9) {
                        double parsedKb = Double.parseDouble(tokens[8].trim().replace(',', '.'));
                        knockbackVal = Double.isFinite(parsedKb) ? Mth.clamp(parsedKb, 0.0, 1.0) : 0.0;
                    } else if (scaleMult > 1.0) {
                        knockbackVal = Math.min(1.0, (scaleMult - 1.0) * 0.35);
                    }

                    applyModifiers(entity, scaleMult, healthMult, damageMult, speedMult, followRange, knockbackVal, hostileToPlayers, targetBoats);
                    return true;
                } catch (Exception e) {
                    reportBadRule(ruleStr, e.toString());
                }
            }
        }
        return false;
    }

    /**
     * Returns the {@code hostile_to_players} flag of the highest-priority matching rule
     * (exact ID beats {@code namespace:*} wildcard), or {@code null} if no rule matches.
     */
    public static Boolean getRuleHostileFlag(String fullId) {
        if (fullId == null || !MobModifierConfig.SPEC.isLoaded()) return null;
        List<?> rules = MobModifierConfig.MODIFIER_RULES.get();
        if (rules == null || rules.isEmpty()) return null;

        HostileRuleCache cache = hostileRuleCache;
        if (cache == null || cache.rules().size() != rules.size() || !cache.rules().equals(rules)) {
            List<String> copy = new ArrayList<>(rules.size());
            for (Object o : rules) copy.add(String.valueOf(o));
            cache = new HostileRuleCache(List.copyOf(copy), new ConcurrentHashMap<>());
            hostileRuleCache = cache;
        }

        final List<String> snapshot = cache.rules();
        return cache.map().computeIfAbsent(fullId, id -> {
            int colonIdx = id.indexOf(':');
            String namespace = colonIdx > 0 ? id.substring(0, colonIdx) : "";
            for (int pass = 0; pass < 2; pass++) {
                boolean wildcardPass = pass == 1;
                for (String ruleStr : snapshot) {
                    String[] tokens = ruleStr.split("\\|");
                    if (tokens.length < 8) continue;
                    String pattern = tokens[0].trim();
                    boolean isWildcard = pattern.endsWith(":*");
                    if (isWildcard != wildcardPass) continue;

                    boolean match = isWildcard
                            ? namespace.equalsIgnoreCase(pattern.substring(0, pattern.length() - 2))
                            : id.equalsIgnoreCase(pattern);
                    if (match) {
                        return java.util.Optional.of(Boolean.parseBoolean(tokens[6].trim()));
                    }
                }
            }
            return java.util.Optional.empty();
        }).orElse(null);
    }

    /**
     * Brings an entity in line with the current config: applies the matching rule if modifications are
     * enabled and a rule matches, otherwise strips everything this mod previously added.
     *
     * <p>Attribute modifiers are permanent and saved with the entity, so without the cleanup path deleting
     * a rule (or disabling {@code globalEnable}) would leave already-modified mobs changed forever.</p>
     *
     * @return {@code true} if a rule was applied
     */
    public static boolean refreshEntity(LivingEntity entity) {
        if (entity == null || entity instanceof Player || entity.getType() == EntityType.ARMOR_STAND
                || !MobModifierConfig.SPEC.isLoaded()) {
            return false;
        }
        if (MobModifierConfig.GLOBAL_ENABLE.get() && applyMatchingRules(entity)) {
            return true;
        }
        clearModifiers(entity);
        return false;
    }

    /**
     * Removes every attribute modifier, persisted flag and AI goal this mod added to the entity.
     */
    public static void clearModifiers(LivingEntity entity) {
        boolean removedScale = removeModifier(entity, Attributes.SCALE, SCALE_MOD_ID);
        boolean removedHealth = removeModifier(entity, Attributes.MAX_HEALTH, HEALTH_MOD_ID);
        boolean removedAny = removedScale | removedHealth
                | removeModifier(entity, Attributes.ATTACK_DAMAGE, DAMAGE_MOD_ID)
                | removeModifier(entity, Attributes.MOVEMENT_SPEED, SPEED_MOD_ID)
                | removeModifier(entity, Attributes.FOLLOW_RANGE, FOLLOW_MOD_ID)
                | removeModifier(entity, Attributes.KNOCKBACK_RESISTANCE, KNOCKBACK_MOD_ID);

        boolean hadFlag = entity.getPersistentData().contains(NBT_HEALTH_INITIALIZED);
        if (hadFlag) {
            entity.getPersistentData().remove(NBT_HEALTH_INITIALIZED);
        }
        if (removedHealth && entity.getHealth() > entity.getMaxHealth()) {
            entity.setHealth(entity.getMaxHealth());
        }
        if (removedScale) {
            // Force immediate bounding box refresh and sync cleared scale to clients
            entity.refreshDimensions();
            enforceHitbox(entity);
            syncScaleToTrackingClients(entity);
        }
        if (entity instanceof Mob mob) {
            boolean hasCustomGoal = removedAny || hadFlag
                    || mob.targetSelector.getAvailableGoals().stream().anyMatch(g -> g.getGoal() instanceof SereneAttackPlayerGoal)
                    || mob.goalSelector.getAvailableGoals().stream().anyMatch(g -> g.getGoal() instanceof SereneMeleeGoal || g.getGoal() instanceof AttackAndBoardShipGoal);
            if (hasCustomGoal) {
                applyGoals(mob, false, false, 0.0);
            }
        }
    }

    private static boolean removeModifier(LivingEntity entity, Holder<Attribute> attribute, ResourceLocation id) {
        AttributeInstance instance = entity.getAttribute(attribute);
        if (instance != null && instance.hasModifier(id)) {
            instance.removeModifier(id);
            return true;
        }
        return false;
    }

    private static void applyModifiers(LivingEntity entity, double scaleMult, double healthMult,
                                       double damageMult, double speedMult, double followRange,
                                       double knockbackVal, boolean hostileToPlayers, boolean targetBoats) {

        // Capture stats before modification for verification logging
        double beforeHp = entity.getMaxHealth();
        double beforeDmg = getAttrValue(entity, Attributes.ATTACK_DAMAGE, 0.0);
        double beforeSpeed = getAttrValue(entity, Attributes.MOVEMENT_SPEED, 0.0);
        double beforeScale = getAttrValue(entity, Attributes.SCALE, 1.0);
        double beforeFollow = getAttrValue(entity, Attributes.FOLLOW_RANGE, 0.0);
        double beforeKb = getAttrValue(entity, Attributes.KNOCKBACK_RESISTANCE, 0.0);

        // 1. Native Minecraft Generic Scale Attribute Modifier (Clamped to vanilla RangedAttribute limits [0.0625, 16.0])
        AttributeInstance scaleAttr = entity.getAttribute(Attributes.SCALE);
        if (scaleAttr != null && scaleMult > 0.0) {
            double clampedScale = Mth.clamp(scaleMult, 0.0625, 16.0);
            if (Math.abs(clampedScale - 1.0) > 0.0001) {
                scaleAttr.addOrReplacePermanentModifier(new AttributeModifier(
                        SCALE_MOD_ID,
                        clampedScale - 1.0,
                        AttributeModifier.Operation.ADD_MULTIPLIED_BASE
                ));
            } else {
                scaleAttr.removeModifier(SCALE_MOD_ID);
            }
        }

        // 2. Max Health & Proportional Healing Attribute Modifier
        AttributeInstance healthAttr = entity.getAttribute(Attributes.MAX_HEALTH);
        if (healthAttr != null && healthMult > 0.0) {
            // Only the persisted flag decides this. Checking hasModifier() as well made every mob with a
            // 1.0x health multiplier (no modifier is ever added) count as "first init" and heal to full on
            // each chunk load, /mobmodifier reload and GUI apply.
            boolean isFirstInit = !entity.getPersistentData().getBoolean(NBT_HEALTH_INITIALIZED);
            if (Math.abs(healthMult - 1.0) > 0.0001) {
                healthAttr.addOrReplacePermanentModifier(new AttributeModifier(HEALTH_MOD_ID, healthMult - 1.0, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
            } else {
                healthAttr.removeModifier(HEALTH_MOD_ID);
            }

            // Properly heal newly spawned mobs to their new getMaxHealth() while preserving health of existing mobs across chunk reload
            if (isFirstInit) {
                entity.setHealth(entity.getMaxHealth());
                entity.getPersistentData().putBoolean(NBT_HEALTH_INITIALIZED, true);
            } else if (entity.getHealth() > entity.getMaxHealth()) {
                entity.setHealth(entity.getMaxHealth());
            }
        }

        // 3. Attack Damage Attribute Modifier
        AttributeInstance damageAttr = entity.getAttribute(Attributes.ATTACK_DAMAGE);
        if (damageAttr != null && damageMult > 0.0) {
            if (Math.abs(damageMult - 1.0) > 0.0001) {
                damageAttr.addOrReplacePermanentModifier(new AttributeModifier(DAMAGE_MOD_ID, damageMult - 1.0, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
            } else {
                damageAttr.removeModifier(DAMAGE_MOD_ID);
            }
        }

        // 4. Movement Speed Attribute Modifier
        AttributeInstance speedAttr = entity.getAttribute(Attributes.MOVEMENT_SPEED);
        if (speedAttr != null && speedMult > 0.0) {
            if (Math.abs(speedMult - 1.0) > 0.0001) {
                speedAttr.addOrReplacePermanentModifier(new AttributeModifier(SPEED_MOD_ID, speedMult - 1.0, AttributeModifier.Operation.ADD_MULTIPLIED_TOTAL));
            } else {
                speedAttr.removeModifier(SPEED_MOD_ID);
            }
        }

        // 5. Follow Range Attribute Modifier
        AttributeInstance followAttr = entity.getAttribute(Attributes.FOLLOW_RANGE);
        if (followAttr != null && followRange > 0.0) {
            // Allow lowering as well as raising the follow range (a negative ADD_VALUE modifier).
            double diff = followRange - followAttr.getBaseValue();
            if (Math.abs(diff) > 0.0001) {
                followAttr.addOrReplacePermanentModifier(new AttributeModifier(FOLLOW_MOD_ID, diff, AttributeModifier.Operation.ADD_VALUE));
            } else {
                followAttr.removeModifier(FOLLOW_MOD_ID);
            }
        }

        // 6. Knockback Resistance Attribute Modifier
        AttributeInstance knockbackAttr = entity.getAttribute(Attributes.KNOCKBACK_RESISTANCE);
        if (knockbackAttr != null) {
            if (knockbackVal > 0.0001) {
                knockbackAttr.addOrReplacePermanentModifier(new AttributeModifier(KNOCKBACK_MOD_ID, knockbackVal, AttributeModifier.Operation.ADD_VALUE));
            } else {
                knockbackAttr.removeModifier(KNOCKBACK_MOD_ID);
            }
        }

        // 7. Dynamic AI Targeting Goals (Re-injected idempotently on every EntityJoinLevelEvent)
        if (entity instanceof Mob mob) {
            applyGoals(mob, hostileToPlayers, targetBoats, followRange);
        }

        // Force immediate bounding box recalculation and enforce physical hitbox dimensions
        entity.refreshDimensions();
        enforceHitbox(entity);

        // Sync updated scale attribute immediately to all tracking clients
        syncScaleToTrackingClients(entity);

        // Capture stats after modification for verification logging
        double afterHp = entity.getMaxHealth();
        double afterDmg = getAttrValue(entity, Attributes.ATTACK_DAMAGE, 0.0);
        double afterSpeed = getAttrValue(entity, Attributes.MOVEMENT_SPEED, 0.0);
        double afterScale = getAttrValue(entity, Attributes.SCALE, 1.0);
        double afterFollow = getAttrValue(entity, Attributes.FOLLOW_RANGE, 0.0);
        double afterKb = getAttrValue(entity, Attributes.KNOCKBACK_RESISTANCE, 0.0);

        if (MobModifierConfig.LOG_MODIFICATIONS.get()) {
            SereneMobModifier.LOGGER.info("[SereneMobModifier] Modified {}: HP: {} -> {} (Current: {}), Dmg: {} -> {}, Spd: {} -> {}, Scale: {} -> {}, Follow: {} -> {}, KB: {} -> {} [UUID: {}]",
                    entity.getType().getDescriptionId(),
                    formatVal(beforeHp), formatVal(afterHp), formatVal(entity.getHealth()),
                    formatVal(beforeDmg), formatVal(afterDmg),
                    formatVal(beforeSpeed), formatVal(afterSpeed),
                    formatVal(beforeScale), formatVal(afterScale),
                    formatVal(beforeFollow), formatVal(afterFollow),
                    formatVal(beforeKb), formatVal(afterKb),
                    entity.getUUID());
        }
    }

    private static class PartTrackingData {
        final EntityDimensions baseDimensions;
        double lastUnscaledDx;
        double lastUnscaledDy;
        double lastUnscaledDz;
        double lastScaledX;
        double lastScaledY;
        double lastScaledZ;
        boolean hasScaledPos = false;

        PartTrackingData(EntityDimensions baseDimensions) {
            this.baseDimensions = baseDimensions;
        }
    }

    private static final Map<Entity, PartTrackingData> PART_TRACKING = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Class<?>, List<Field>> SUB_PART_FIELDS_CACHE = new ConcurrentHashMap<>();

    /**
     * Resolves all child sub-hitbox entities for a given living entity.
     * Checks both NeoForge's isMultipartEntity/getParts as well as scanning the class hierarchy
     * for Entity fields, arrays (Entity[]), or collections (List<Entity>) used by multi-loader mods
     * such as Myths of the Sea (CerbonsAPI / GeckoLib).
     */
    public static List<Entity> getAllSubParts(LivingEntity parent) {
        List<Entity> subParts = new ArrayList<>();
        if (parent == null) return subParts;

        // 1. NeoForge isMultipartEntity / getParts
        if (parent.isMultipartEntity()) {
            PartEntity<?>[] parts = parent.getParts();
            if (parts != null) {
                for (PartEntity<?> part : parts) {
                    if (part != null && part != (Object) parent && !subParts.contains(part)) {
                        subParts.add(part);
                    }
                }
            }
        }

        // 2. Dynamic spine segments for serpent/leviathan mobs
        SereneBodyPartEntity[] spineParts = SpineSegmentManager.getSpineSegments(parent);
        if (spineParts != null) {
            for (SereneBodyPartEntity p : spineParts) {
                if (p != null && !subParts.contains(p)) {
                    subParts.add(p);
                }
            }
        }

        // 3. Reflected fields for multi-loader body segments
        List<Field> fields = getSubPartFields(parent.getClass());

        for (Field field : fields) {
            try {
                Object val = field.get(parent);
                if (val == null) continue;
                if (val instanceof Entity singleEntity) {
                    if (isValidSubPartEntity(parent, singleEntity) && !subParts.contains(singleEntity)) {
                        subParts.add(singleEntity);
                    }
                } else if (val instanceof Entity[] array) {
                    for (Entity e : array) {
                        if (isValidSubPartEntity(parent, e) && !subParts.contains(e)) {
                            subParts.add(e);
                        }
                    }
                } else if (val instanceof Iterable<?> iterable) {
                    for (Object item : iterable) {
                        if (item instanceof Entity e && isValidSubPartEntity(parent, e) && !subParts.contains(e)) {
                            subParts.add(e);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        return subParts;
    }

    private static List<Field> getSubPartFields(Class<?> rootClass) {
        return SUB_PART_FIELDS_CACHE.computeIfAbsent(rootClass, clazz -> {
            List<Field> discovered = new ArrayList<>();
            Class<?> curr = clazz;
            while (curr != null && curr != LivingEntity.class && curr != Mob.class && curr != PathfinderMob.class && curr != Object.class) {
                for (Field field : curr.getDeclaredFields()) {
                    Class<?> type = field.getType();
                    boolean candidate = Entity.class.isAssignableFrom(type) || Entity[].class.isAssignableFrom(type)
                            || ((Collection.class.isAssignableFrom(type) || Iterable.class.isAssignableFrom(type))
                                && holdsEntityElementType(field.getGenericType()));
                    if (candidate) {
                        try {
                            field.setAccessible(true);
                            discovered.add(field);
                        } catch (Throwable ignored) {}
                    }
                }
                curr = curr.getSuperclass();
            }
            return discovered;
        });
    }

    private static boolean holdsEntityElementType(Type genericType) {
        if (!(genericType instanceof ParameterizedType pt)) return false;
        Type[] args = pt.getActualTypeArguments();
        if (args.length != 1) return false;
        Type arg = args[0];
        if (arg instanceof Class<?> elem) return Entity.class.isAssignableFrom(elem);
        if (arg instanceof WildcardType wt) {
            for (Type upper : wt.getUpperBounds()) {
                if (upper instanceof Class<?> c && Entity.class.isAssignableFrom(c)) return true;
            }
        }
        return false;
    }

    private static boolean isValidSubPartEntity(LivingEntity parent, Entity candidate) {
        if (candidate == null || candidate == parent) return false;
        if (candidate instanceof PartEntity<?> part) {
            return part.getParent() == parent;
        }
        if (candidate instanceof Player
                || candidate instanceof Mob
                || candidate instanceof net.minecraft.world.entity.vehicle.Boat
                || candidate instanceof net.minecraft.world.entity.projectile.Projectile
                || candidate instanceof net.minecraft.world.entity.item.ItemEntity) {
            return false;
        }
        return true;
    }

    /**
     * Diagnostic helper for /mobmodifier inspect to display discovered reflection fields.
     */
    public static List<String> getDiscoveredSubPartFieldInfo(LivingEntity parent) {
        List<String> info = new ArrayList<>();
        if (parent == null) return info;

        getAllSubParts(parent); // Ensure cached
        List<Field> fields = SUB_PART_FIELDS_CACHE.get(parent.getClass());
        if (fields != null) {
            for (Field field : fields) {
                try {
                    Object val = field.get(parent);
                    String valDesc = "null";
                    if (val instanceof Entity e) {
                        valDesc = e.getClass().getSimpleName() + " [ID: " + e.getId() + "]";
                    } else if (val instanceof Entity[] arr) {
                        valDesc = "Entity[" + arr.length + "]";
                    } else if (val instanceof Collection<?> c) {
                        valDesc = c.getClass().getSimpleName() + " (size: " + c.size() + ")";
                    }
                    info.add(field.getName() + " (" + field.getType().getSimpleName() + ") = " + valDesc);
                } catch (Exception e) {
                    info.add(field.getName() + " (Inaccessible)");
                }
            }
        }
        return info;
    }

    /**
     * Enforces that the entity's physical bounding box (AABB) matches its synced Attributes.SCALE value 1:1,
     * including multi-part entity (PartEntity<?>) sub-hitboxes and their relative dynamic offsets.
     * Works on both server and client, resolving race conditions where client-side dimensions do not refresh,
     * where EntityDimensions.fixed(...) ignores scale(), or where GeckoLib/Cerbons API sea monster sub-parts
     * are reset to 1.0x offsets by mob tick routines.
     */
    public static void enforceHitbox(LivingEntity living) {
        if (living instanceof Player || living.getType() == EntityType.ARMOR_STAND) {
            return;
        }

        // If entity is managed by CerbonsAPI (e.g. Leviathan, Kraken), DO NOT touch or overwrite its bounding box!
        AABB curBox = living.getBoundingBox();
        if (CerbonsApiBridge.isCerbonsMultipart(living)
                || (curBox != null && curBox.getClass() != AABB.class && curBox.getClass().getSimpleName().contains("CompoundOrientedBox"))) {
            float scale = living.getScale();
            CerbonsApiBridge.scaleEntityBounds(living, scale);
            trackScaledEntity(living);
            return;
        }

        float scale = living.getScale();

        if (Math.abs(scale - 1.0F) <= 0.001F) {
            // Fast path for unscaled single-box vanilla mobs: skip reflection when no parts are tracked.
            if (!PART_TRACKING.isEmpty() && (living.isMultipartEntity() || !getSubPartFields(living.getClass()).isEmpty())) {
                List<Entity> subParts1 = getAllSubParts(living);
                for (Entity part : subParts1) {
                    if (part != null) {
                        PartTrackingData tr = PART_TRACKING.remove(part);
                        if (tr != null && tr.hasScaledPos) {
                            double unscaledX = living.getX() + tr.lastUnscaledDx;
                            double unscaledY = living.getY() + tr.lastUnscaledDy;
                            double unscaledZ = living.getZ() + tr.lastUnscaledDz;
                            part.setPos(unscaledX, unscaledY, unscaledZ);
                            part.setBoundingBox(tr.baseDimensions.makeBoundingBox(unscaledX, unscaledY, unscaledZ));
                        }
                    }
                }
            }
            // Only refresh dimensions if we previously overrode this entity's hitbox (never fight peeking Shulkers or custom AABBs).
            if (HITBOX_MODIFIED_ENTITIES.remove(living)) {
                living.refreshDimensions();
            }
            trackScaledEntity(living);
            return;
        }

        List<Entity> subParts = getAllSubParts(living);

        // Step A: Parent Bounding Box.
        // In MC 1.21.1, LivingEntity.getDimensions(pose) already applies .scale(getScale()) for non-fixed dimensions,
        // whereas fixed dimensions ignore .scale() and must be multiplied by scale here.
        EntityDimensions currentDims = living.getDimensions(living.getPose());

        float unpaddedW = currentDims.fixed() ? (currentDims.width() * scale) : currentDims.width();
        float expectedW = unpaddedW;
        float expectedH = currentDims.fixed() ? (currentDims.height() * scale) : currentDims.height();
        float expectedEye = currentDims.fixed() ? (currentDims.eyeHeight() * scale) : currentDims.eyeHeight();

        // Modest padding for humanoid mobs with outstretched arms (e.g. Drowned, Zombies)
        if (scale > 1.0f) {
            String descId = living.getType().getDescriptionId().toLowerCase(Locale.ROOT);
            if (descId.contains("zombie") || descId.contains("drowned") || descId.contains("husk")
                    || descId.contains("skeleton") || descId.contains("piglin")) {
                expectedW *= 1.15f;
            }
        }

        double currentAabbW = living.getBoundingBox().getXsize();
        double currentAabbH = living.getBoundingBox().getYsize();
        float currentBbW = living.getBbWidth();

        boolean needsDimRefresh = Math.abs(currentBbW - unpaddedW) > 0.02f
                || Math.abs(living.getBbHeight() - expectedH) > 0.02f;
        if (needsDimRefresh) {
            living.refreshDimensions();
        }
        if (needsDimRefresh || Math.abs(currentAabbW - expectedW) > 0.02f || Math.abs(currentAabbH - expectedH) > 0.02f) {
            EntityDimensions scaledDims = EntityDimensions.scalable(expectedW, expectedH).withEyeHeight(expectedEye);
            living.setBoundingBox(scaledDims.makeBoundingBox(living.position()));
            HITBOX_MODIFIED_ENTITIES.add(living);
        }

        // Step B: Multi-Part Sub-Hitbox & Relative Dynamic Offset Scaling
        if (!subParts.isEmpty()) {
            for (Entity part : subParts) {
                // Spine segments are already positioned and scaled in world space by SpineSegmentManager.tick().
                if (part == null || part == living || part instanceof SereneBodyPartEntity) continue;

                PartTrackingData tracking = PART_TRACKING.get(part);
                if (tracking == null) {
                    // PartEntity extends Entity (not LivingEntity), so its getDimensions(pose) is NOT pre-scaled by parent scale.
                    EntityDimensions pDims = part.getDimensions(part.getPose());
                    EntityDimensions pDef = part.getType().getDimensions();
                    float pBaseW = pDims.width();
                    float pBaseH = pDims.height();
                    float pBaseEye = pDims.eyeHeight();

                    if (pBaseW <= 0.01f) pBaseW = pDef.width();
                    if (pBaseH <= 0.01f) pBaseH = pDef.height();
                    if (pBaseEye <= 0.01f) pBaseEye = pDef.eyeHeight();

                    tracking = new PartTrackingData(EntityDimensions.scalable(pBaseW, pBaseH).withEyeHeight(pBaseEye));
                    PART_TRACKING.put(part, tracking);
                }

                double curX = part.getX();
                double curY = part.getY();
                double curZ = part.getZ();

                boolean mobUpdatedPos = !tracking.hasScaledPos
                        || Math.abs(curX - tracking.lastScaledX) > 1e-4
                        || Math.abs(curY - tracking.lastScaledY) > 1e-4
                        || Math.abs(curZ - tracking.lastScaledZ) > 1e-4;

                double unscaledDx;
                double unscaledDy;
                double unscaledDz;

                if (mobUpdatedPos) {
                    unscaledDx = curX - living.getX();
                    unscaledDy = curY - living.getY();
                    unscaledDz = curZ - living.getZ();
                    tracking.lastUnscaledDx = unscaledDx;
                    tracking.lastUnscaledDy = unscaledDy;
                    tracking.lastUnscaledDz = unscaledDz;
                } else {
                    unscaledDx = tracking.lastUnscaledDx;
                    unscaledDy = tracking.lastUnscaledDy;
                    unscaledDz = tracking.lastUnscaledDz;
                }

                double scaledX = living.getX() + unscaledDx * scale;
                double scaledY = living.getY() + unscaledDy * scale;
                double scaledZ = living.getZ() + unscaledDz * scale;

                part.setPos(scaledX, scaledY, scaledZ);

                EntityDimensions basePartDims = tracking.baseDimensions;
                EntityDimensions partScaledDims = EntityDimensions.scalable(basePartDims.width() * scale, basePartDims.height() * scale)
                        .withEyeHeight(basePartDims.eyeHeight() * scale);
                part.setBoundingBox(partScaledDims.makeBoundingBox(scaledX, scaledY, scaledZ));

                tracking.lastScaledX = scaledX;
                tracking.lastScaledY = scaledY;
                tracking.lastScaledZ = scaledZ;
                tracking.hasScaledPos = true;
            }
        }

        // Step C: Scale CerbonsAPI MultipartAwareEntity segments (e.g. Myths of the Sea Leviathan)
        if (CerbonsApiBridge.isCerbonsMultipart(living)) {
            CerbonsApiBridge.scaleEntityBounds(living, scale);
        }

        if (!subParts.isEmpty() || SpineSegmentManager.hasSpineSegments(living) || Math.abs(scale - 1.0F) > 0.01F) {
            trackScaledEntity(living);
        }
    }

    public static void syncScaleToTrackingClients(LivingEntity entity) {
        if (entity.level() instanceof ServerLevel serverLevel) {
            AttributeInstance scaleAttr = entity.getAttribute(Attributes.SCALE);
            if (scaleAttr != null) {
                serverLevel.getChunkSource().broadcastAndSend(entity,
                        new ClientboundUpdateAttributesPacket(entity.getId(), Collections.singleton(scaleAttr))
                );
            }
        }
    }

    public static void applyGoals(Mob mob, boolean hostileToPlayers, boolean targetBoats, double followRange) {
        // Player hostility goal
        boolean hasPlayerGoal = mob.targetSelector.getAvailableGoals().stream()
                .anyMatch(g -> g.getGoal() instanceof SereneAttackPlayerGoal);
        if (hostileToPlayers) {
            if (!hasPlayerGoal) {
                mob.targetSelector.addGoal(2, new SereneAttackPlayerGoal(mob));
            }
        } else if (hasPlayerGoal) {
            mob.targetSelector.getAvailableGoals().stream()
                    .filter(g -> g.getGoal() instanceof SereneAttackPlayerGoal)
                    .map(WrappedGoal::getGoal)
                    .toList()
                    .forEach(mob.targetSelector::removeGoal);
            if (!(mob instanceof Enemy) && mob.getTarget() instanceof Player) {
                mob.setTarget(null);
            }
        }

        // Melee fallback for hostile-flagged mobs that cannot attack on their own. Vanilla hostile mobs
        // (Enemy) and anything that already has an attack goal are left alone.
        boolean hasMeleeGoal = mob.goalSelector.getAvailableGoals().stream()
                .anyMatch(g -> g.getGoal() instanceof SereneMeleeGoal);
        boolean needsMelee = hostileToPlayers && mob instanceof PathfinderMob && !(mob instanceof Enemy)
                && !hasOwnAttackGoal(mob);
        if (needsMelee) {
            if (!hasMeleeGoal) {
                mob.goalSelector.addGoal(2, new SereneMeleeGoal((PathfinderMob) mob));
            }
        } else if (hasMeleeGoal) {
            mob.goalSelector.getAvailableGoals().stream()
                    .filter(g -> g.getGoal() instanceof SereneMeleeGoal)
                    .map(WrappedGoal::getGoal)
                    .toList()
                    .forEach(mob.goalSelector::removeGoal);
        }

        // Boat & ship targeting goal. The goal captures its search radius and player-hostility at construction,
        // so an existing instance built from an older rule must be replaced rather than kept.
        double desiredRadius = Math.max(followRange, 32.0);
        boolean boatGoalUpToDate = false;
        List<Goal> existingBoatGoals = mob.goalSelector.getAvailableGoals().stream()
                .map(WrappedGoal::getGoal)
                .filter(g -> g instanceof AttackAndBoardShipGoal)
                .toList();
        for (Goal existing : existingBoatGoals) {
            if (targetBoats && !boatGoalUpToDate
                    && ((AttackAndBoardShipGoal) existing).hasSettings(desiredRadius, hostileToPlayers)) {
                boatGoalUpToDate = true;
            } else {
                mob.goalSelector.removeGoal(existing);
            }
        }
        if (targetBoats && !boatGoalUpToDate) {
            mob.goalSelector.addGoal(1, new AttackAndBoardShipGoal(mob, desiredRadius, hostileToPlayers));
        }
    }

    private static double getAttrValue(LivingEntity entity, net.minecraft.core.Holder<net.minecraft.world.entity.ai.attributes.Attribute> attribute, double defaultValue) {
        AttributeInstance inst = entity.getAttribute(attribute);
        return inst != null ? inst.getValue() : defaultValue;
    }

    private static String formatVal(double v) {
        if (v == (long) v) return String.valueOf((long) v);
        return String.format(Locale.ROOT, "%.2f", v);
    }
}
