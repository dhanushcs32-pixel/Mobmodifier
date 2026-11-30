package com.serenemobmodifier.event;

import com.serenemobmodifier.SereneMobModifier;
import com.serenemobmodifier.logic.BossSpawnCapSavedData;
import com.serenemobmodifier.logic.MobModifierApplier;
import com.serenemobmodifier.logic.ai.AttackAndBoardShipGoal;
import com.serenemobmodifier.logic.cerbon.CerbonsApiBridge;
import com.serenemobmodifier.logic.spine.SereneBodyPartEntity;
import com.serenemobmodifier.logic.spine.SpineSegmentManager;
import com.serenemobmodifier.network.NetworkRegistration;
import com.serenemobmodifier.util.HitboxParticleOutliner;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.WrappedGoal;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.entity.projectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ThrownTrident;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.entity.PartEntity;
import net.neoforged.neoforge.event.entity.EntityAttributeModificationEvent;
import net.neoforged.neoforge.event.entity.EntityEvent;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.living.FinalizeSpawnEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.living.MobSpawnEvent;
import net.neoforged.neoforge.event.entity.player.AttackEntityEvent;
import net.neoforged.neoforge.event.entity.player.CanPlayerSleepEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.tick.EntityTickEvent;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;

public class EntitySpawnHandler {

    private static final Set<Entity> EXEMPT_PLAYER_SPAWNS =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static boolean isExemptSpawnType(MobSpawnType type) {
        return type == MobSpawnType.SPAWN_EGG
                || type == MobSpawnType.COMMAND
                || type == MobSpawnType.DISPENSER
                || type == MobSpawnType.BUCKET
                || type == MobSpawnType.BREEDING
                || type == MobSpawnType.CONVERSION
                || type == MobSpawnType.MOB_SUMMONED;
    }

    private static Method PROJECTILE_ON_HIT_METHOD;
    static {
        try {
            PROJECTILE_ON_HIT_METHOD = Projectile.class.getDeclaredMethod("onHit", HitResult.class);
            PROJECTILE_ON_HIT_METHOD.setAccessible(true);
        } catch (Throwable t) {
            for (Method m : Projectile.class.getDeclaredMethods()) {
                if (m.getParameterCount() == 1
                        && HitResult.class.isAssignableFrom(m.getParameterTypes()[0])
                        && m.getReturnType() == void.class) {
                    m.setAccessible(true);
                    PROJECTILE_ON_HIT_METHOD = m;
                    break;
                }
            }
        }
    }

    private static void invokeProjectileOnHit(Projectile projectile, EntityHitResult hitResult) throws Exception {
        if (PROJECTILE_ON_HIT_METHOD != null) {
            PROJECTILE_ON_HIT_METHOD.invoke(projectile, hitResult);
        }
    }

    public static void onEntityAttributeModification(EntityAttributeModificationEvent event) {
        for (EntityType<? extends LivingEntity> type : event.getTypes()) {
            // Players and armor stands are never configurable; don't touch their attribute sets.
            if (type == EntityType.PLAYER || type == EntityType.ARMOR_STAND) continue;
            if (!event.has(type, Attributes.SCALE)) {
                event.add(type, Attributes.SCALE, 1.0);
            }
            if (!event.has(type, Attributes.ATTACK_DAMAGE)) {
                event.add(type, Attributes.ATTACK_DAMAGE, 2.0);
            }
            if (!event.has(type, Attributes.MOVEMENT_SPEED)) {
                event.add(type, Attributes.MOVEMENT_SPEED, 0.25);
            }
            if (!event.has(type, Attributes.FOLLOW_RANGE)) {
                event.add(type, Attributes.FOLLOW_RANGE, 32.0);
            }
            if (!event.has(type, Attributes.KNOCKBACK_RESISTANCE)) {
                event.add(type, Attributes.KNOCKBACK_RESISTANCE, 0.0);
            }
        }
    }

    @SubscribeEvent
    public static void onEntitySize(EntityEvent.Size event) {
        if (event.getEntity() instanceof LivingEntity living) {
            if (CerbonsApiBridge.isCerbonsMultipart(living)
                    || (living.getBoundingBox() != null && living.getBoundingBox().getClass().getSimpleName().contains("CompoundOrientedBox"))) {
                return;
            }
            float scale = living.getScale();
            if (Math.abs(scale - 1.0F) > 0.0001F) {
                // Vanilla already scales non-fixed dimensions by getScale(); only fixed dimensions skip scaling.
                EntityDimensions currentNew = event.getNewSize();
                if (currentNew.fixed()) {
                    event.setNewSize(EntityDimensions.scalable(currentNew.width() * scale, currentNew.height() * scale)
                            .withEyeHeight(currentNew.eyeHeight() * scale));
                }
            }
        } else if (event.getEntity() instanceof PartEntity<?> part) {
            if (part.getParent() instanceof LivingEntity livingParent) {
                float parentScale = livingParent.getScale();
                if (Math.abs(parentScale - 1.0F) > 0.0001F) {
                    EntityDimensions currentNew = event.getNewSize();
                    if (currentNew.fixed()) {
                        event.setNewSize(EntityDimensions.scalable(currentNew.width() * parentScale, currentNew.height() * parentScale)
                                .withEyeHeight(currentNew.eyeHeight() * parentScale));
                    }
                }
            }
        }
    }

    @SubscribeEvent
    public static void onEntityTickPre(EntityTickEvent.Pre event) {
        if (event.getEntity() instanceof Projectile projectile && !projectile.level().isClientSide()) {
            handleProjectileSweep(projectile, true);
        }
    }

    @SubscribeEvent
    public static void onEntityTickPost(EntityTickEvent.Post event) {
        if (event.getEntity() instanceof LivingEntity living) {
            SpineSegmentManager.tick(living);
            MobModifierApplier.enforceHitbox(living);
            HitboxParticleOutliner.tickEntity(living);

            // Prevent giant aquatic bosses (Leviathan/Kraken/serpents) from flying indefinitely in open air
            if (!living.level().isClientSide() && !living.isInWater()
                    && (CerbonsApiBridge.isCerbonsMultipart(living) || SpineSegmentManager.hasSpineSegments(living))) {
                double maxBreachY = living.level().getSeaLevel() + 3.5;
                if (living.getY() > maxBreachY) {
                    Vec3 dm = living.getDeltaMovement();
                    double newVy = Math.max(-0.9, Math.min(dm.y, 0.0) - 0.08);
                    living.setDeltaMovement(dm.x * 0.92, newVy, dm.z * 0.92);
                }
            }
        } else if (event.getEntity() instanceof Projectile projectile && !projectile.level().isClientSide()) {
            handleProjectileSweep(projectile, false);
        }
    }

    private static void handleProjectileSweep(Projectile projectile, boolean isPre) {
        if (!projectile.isAlive()) return;
        if (projectile instanceof AbstractArrow arrow && arrow.isNoPhysics()) return; // Returning Loyalty tridents
        Vec3 mov = projectile.getDeltaMovement();
        if (mov.lengthSqr() < 0.001) return;

        Vec3 startVec;
        Vec3 endVec;
        if (isPre) {
            startVec = projectile.position();
            endVec = startVec.add(mov);
        } else {
            startVec = new Vec3(projectile.xo, projectile.yo, projectile.zo);
            endVec = projectile.position();
        }

        // Clip against solid blocks first so projectiles cannot hit scaled/multipart mobs through walls.
        BlockHitResult blockHit = projectile.level().clip(new ClipContext(
                startVec, endVec, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, projectile));
        if (blockHit.getType() != HitResult.Type.MISS) {
            endVec = blockHit.getLocation();
        }

        // Gather candidate targets
        List<LivingEntity> candidates = new ArrayList<>();

        // All tracked scaled/multipart mobs alive in the current level within 128 blocks.
        // Skip scanning chunk sections every projectile tick when no scaled/multipart mobs are near.
        for (LivingEntity tracked : MobModifierApplier.getTrackedScaledEntities()) {
            if (tracked != null && tracked.isAlive() && !tracked.isRemoved()
                    && tracked.level() == projectile.level()
                    && tracked != projectile.getOwner()) {
                if (tracked.position().distanceToSqr(startVec) <= 128.0 * 128.0) {
                    candidates.add(tracked);
                }
            }
        }

        if (candidates.isEmpty()) return;

        LivingEntity closestTarget = null;
        AABB hitSegmentBox = null;
        Vec3 closestHitVec = null;
        double closestDistSq = Double.MAX_VALUE;

        for (LivingEntity target : candidates) {
            List<AABB> segments = MobModifierApplier.getActiveHitboxSegments(target);
            for (AABB seg : segments) {
                AABB inflated = seg.inflate(0.35);
                Optional<Vec3> clip = inflated.clip(startVec, endVec);
                if (clip.isPresent()) {
                    double d = startVec.distanceToSqr(clip.get());
                    if (d < closestDistSq) {
                        closestDistSq = d;
                        closestTarget = target;
                        hitSegmentBox = inflated;
                        closestHitVec = clip.get();
                    }
                }
            }

            // Also check CerbonsApiBridge raycast if applicable
            if (CerbonsApiBridge.isCerbonsMultipart(target) && CerbonsApiBridge.checkRaycastHit(target, startVec, endVec)) {
                double d = startVec.distanceToSqr(target.position());
                if (d < closestDistSq) {
                    closestDistSq = d;
                    closestTarget = target;
                    hitSegmentBox = target.getBoundingBox();
                    closestHitVec = startVec.add(mov.scale(0.5));
                }
            }
        }

        if (closestTarget == null || closestHitVec == null) return;

        // Apply hit
        AABB originalBb = closestTarget.getBoundingBox();
        Vec3 prePos = closestTarget.position();
        float preHealth = closestTarget.getHealth();

        try {
            // Temporarily set target's bounding box to the hit segment so vanilla onHitEntity validation passes
            if (hitSegmentBox != null) {
                closestTarget.setBoundingBox(hitSegmentBox);
            }
            invokeProjectileOnHit(projectile, new EntityHitResult(closestTarget, closestHitVec));
        } catch (Throwable t) {
            SereneMobModifier.LOGGER.debug("[SereneMobModifier] Error invoking projectile onHit: {}", t.getMessage());
        } finally {
            if (closestTarget.position().distanceToSqr(prePos) < 1e-4) {
                closestTarget.setBoundingBox(originalBb);
            } else {
                closestTarget.refreshDimensions();
            }
        }

        // Fallback only for damaging arrows/fireballs that were not already consumed or blocked by invulnerability.
        boolean damageDealt = closestTarget.getHealth() < preHealth;
        boolean isDamagingProjectile = projectile instanceof AbstractArrow || projectile instanceof AbstractHurtingProjectile;
        if (!damageDealt && isDamagingProjectile && projectile.isAlive() && closestTarget.invulnerableTime <= 10) {
            DamageSource source = projectile.damageSources().arrow(
                    (projectile instanceof AbstractArrow arrow) ? arrow : null,
                    projectile.getOwner()
            );
            float damage = (projectile instanceof AbstractArrow arrow)
                    ? (float) Math.max(6.0, arrow.getBaseDamage() * mov.length() * 1.5)
                    : 6.0f;
            if (!closestTarget.isInvulnerableTo(source) && closestTarget.hurt(source, damage)) {
                projectile.level().playSound(null, closestHitVec.x, closestHitVec.y, closestHitVec.z,
                        SoundEvents.ARROW_HIT, SoundSource.PLAYERS, 1.0f,
                        1.2f / (projectile.level().random.nextFloat() * 0.2f + 0.9f));

                if (projectile instanceof AbstractArrow arrow) {
                    if (!(arrow instanceof ThrownTrident) && arrow.getPierceLevel() <= 0) {
                        arrow.discard();
                    }
                } else {
                    projectile.discard();
                }
            }
        }
    }

    @SubscribeEvent
    public static void onAttackEntity(AttackEntityEvent event) {
        if (event.getTarget() instanceof LivingEntity target && !target.level().isClientSide()) {
            if (CerbonsApiBridge.isCerbonsMultipart(target) || SpineSegmentManager.hasSpineSegments(target)) {
                MobModifierApplier.trackScaledEntity(target);
            }
        }
    }

    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer serverPlayer) {
            NetworkRegistration.syncRulesTo(serverPlayer);
        }
    }

    /**
     * Blocks sleeping when hostile sea monsters (Leviathan, Kraken, modded aquatic bosses) or
     * MobModifier-hostile mobs are attacking the player or their ship—even when they don't extend
     * vanilla Monster or the bed sits in a Sable ship's sublevel plot.
     */
    @SubscribeEvent
    public static void onCanPlayerSleep(CanPlayerSleepEvent event) {
        if (event.getProblem() != null) return;
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (player.isCreative() || player.isSpectator()) return;

        ServerLevel level = player.serverLevel();
        Vec3 playerPos = player.position();

        AABB localBox = new AABB(
                playerPos.x - 16.0, playerPos.y - 10.0, playerPos.z - 16.0,
                playerPos.x + 16.0, playerPos.y + 10.0, playerPos.z + 16.0);
        List<LivingEntity> candidates = new ArrayList<>(
                level.getEntitiesOfClass(LivingEntity.class, localBox,
                        e -> e != player && e.isAlive() && !e.isRemoved()));

        for (LivingEntity tracked : MobModifierApplier.getTrackedScaledEntities()) {
            if (tracked != null && tracked != player && tracked.isAlive() && !tracked.isRemoved()
                    && tracked.level() == level
                    && tracked.position().distanceToSqr(playerPos) <= 96.0 * 96.0
                    && !candidates.contains(tracked)) {
                candidates.add(tracked);
            }
        }

        for (LivingEntity entity : candidates) {
            if (isThreatPreventingSleep(entity, player, playerPos)) {
                event.setProblem(Player.BedSleepingProblem.NOT_SAFE);
                return;
            }
        }
    }

    private static boolean isThreatPreventingSleep(LivingEntity entity, ServerPlayer player, Vec3 playerPos) {
        boolean isBossOrMultipart = CerbonsApiBridge.isCerbonsMultipart(entity) || SpineSegmentManager.hasSpineSegments(entity);
        boolean isHostileMob = entity instanceof Enemy || isBossOrMultipart;

        if (entity instanceof Mob mob) {
            if (mob.getTarget() == player) {
                double maxRange = isBossOrMultipart ? 96.0 : 48.0;
                if (mob.position().distanceToSqr(playerPos) <= maxRange * maxRange) {
                    return true;
                }
            }
            for (WrappedGoal wg : mob.goalSelector.getAvailableGoals()) {
                if (wg.getGoal() instanceof AttackAndBoardShipGoal goal && goal.isActivelyAttackingNear(playerPos, 36.0)) {
                    return true;
                }
            }
            if (!isHostileMob) {
                for (WrappedGoal wg : mob.targetSelector.getAvailableGoals()) {
                    if (wg.getGoal() instanceof MobModifierApplier.SereneAttackPlayerGoal) {
                        isHostileMob = true;
                        break;
                    }
                }
            }
        }

        if (!isHostileMob) return false;

        double proxSq = isBossOrMultipart ? (24.0 * 24.0) : (10.0 * 10.0);
        for (AABB seg : MobModifierApplier.getActiveHitboxSegments(entity)) {
            if (seg.distanceToSqr(playerPos) <= proxSq) {
                return true;
            }
        }
        return false;
    }

    @SubscribeEvent
    public static void onSpawnPlacementCheck(MobSpawnEvent.SpawnPlacementCheck event) {
        if (isExemptSpawnType(event.getSpawnType())) return;
        ServerLevel serverLevel = event.getLevel().getLevel();
        String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(event.getEntityType()).toString();
        int x = event.getPos().getX();
        int z = event.getPos().getZ();
        if (BossSpawnCapSavedData.isBlockedByThirdPartyDistance(serverLevel, entityId, event.getEntityType(), null, x, z)
                || BossSpawnCapSavedData.isBlocked(serverLevel, entityId, x, z)) {
            event.setResult(MobSpawnEvent.SpawnPlacementCheck.Result.FAIL);
        }
    }

    @SubscribeEvent
    public static void onPositionCheck(MobSpawnEvent.PositionCheck event) {
        if (isExemptSpawnType(event.getSpawnType())) return;
        ServerLevel serverLevel = event.getLevel().getLevel();
        Mob mob = event.getEntity();
        String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
        if (BossSpawnCapSavedData.isBlockedByThirdPartyDistance(serverLevel, entityId, mob.getType(), mob, event.getX(), event.getZ())
                || BossSpawnCapSavedData.isBlocked(serverLevel, entityId, event.getX(), event.getZ())) {
            event.setResult(MobSpawnEvent.PositionCheck.Result.FAIL);
        }
    }

    @SubscribeEvent
    public static void onFinalizeSpawn(FinalizeSpawnEvent event) {
        Mob mob = event.getEntity();
        if (isExemptSpawnType(event.getSpawnType())) {
            EXEMPT_PLAYER_SPAWNS.add(mob);
            return;
        }
        ServerLevel serverLevel = event.getLevel().getLevel();
        String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
        if (BossSpawnCapSavedData.isBlockedByThirdPartyDistance(serverLevel, entityId, mob.getType(), mob, event.getX(), event.getZ())
                || !BossSpawnCapSavedData.tryClaim(serverLevel, entityId, mob.getUUID(), event.getX(), event.getZ())) {
            try {
                event.setSpawnCancelled(true);
            } catch (UnsupportedOperationException e) {
                mob.discard();
            }
            return;
        }

        if (!BossSpawnCapSavedData.getMatchingRules(entityId).isEmpty()) {
            mob.setPersistenceRequired();
        }
    }

    @SubscribeEvent
    public static void onLivingDeath(LivingDeathEvent event) {
        if (event.getEntity().level() instanceof ServerLevel serverLevel) {
            String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(event.getEntity().getType()).toString();
            BossSpawnCapSavedData.release(serverLevel, entityId, event.getEntity().getUUID());
        }
    }

    @SubscribeEvent
    public static void onLevelLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            BossSpawnCapSavedData.preload(serverLevel);
        }
    }

    @SubscribeEvent
    public static void onLevelUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel serverLevel) {
            BossSpawnCapSavedData.unload(serverLevel);
        }
    }

    @SubscribeEvent
    public static void onEntityJoinLevel(EntityJoinLevelEvent event) {
        if (event.getLevel().isClientSide()) {
            if (event.getEntity() instanceof LivingEntity living) {
                MobModifierApplier.enforceHitbox(living);
                MobModifierApplier.trackScaledEntity(living);
            }
            return;
        }

        if (!(event.getEntity() instanceof LivingEntity living)) return;

        if (living instanceof Mob mob && event.getLevel() instanceof ServerLevel serverLevel) {
            String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(living.getType()).toString();
            if (event.loadedFromDisk()) {
                BossSpawnCapSavedData.recordExisting(serverLevel, entityId, living.getUUID(), living.getX(), living.getZ());
            } else if (!EXEMPT_PLAYER_SPAWNS.remove(mob)) {
                if (BossSpawnCapSavedData.isBlockedByThirdPartyDistance(serverLevel, entityId, mob.getType(), mob, mob.getX(), mob.getZ())
                        || !BossSpawnCapSavedData.tryClaim(serverLevel, entityId, mob.getUUID(), mob.getX(), mob.getZ())) {
                    event.setCanceled(true);
                    return;
                }
                if (!BossSpawnCapSavedData.getMatchingRules(entityId).isEmpty()) {
                    mob.setPersistenceRequired();
                }
            }
        }

        MobModifierApplier.trackScaledEntity(living);

        // Apply permanent attributes and ensure transient AI goals are attached on every join (chunk load or initial spawn).
        // When no rule matches (or modifications are globally disabled) this also removes modifiers added earlier.
        MobModifierApplier.refreshEntity(living);
    }
}
