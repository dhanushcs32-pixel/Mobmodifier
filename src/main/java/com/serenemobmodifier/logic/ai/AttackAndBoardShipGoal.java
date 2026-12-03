package com.serenemobmodifier.logic.ai;

import com.serenemobmodifier.logic.cerbon.CerbonsApiBridge;
import com.serenemobmodifier.logic.spine.SpineSegmentManager;
import com.serenemobmodifier.logic.sable.LadderBoardingPoint;
import com.serenemobmodifier.logic.sable.SableBridge;
import com.serenemobmodifier.logic.sable.SableShipData;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;

/**
 * Advanced AI goal for boat-targeting mobs.
 *
 * <p>Directs aquatic and hostile mobs to hunt vanilla boats and actively intercept,
 * board, or ram assembled Sable / Serene Sailing sub-level ships:
 * <ul>
 *   <li><b>Priority A (Ladder Boarding):</b> If the ship has exterior ladders, vines,
 *       climbable blocks, or low gunwales, the mob intercepts the ladder base,
 *       hoists up the rungs at climbing velocity onto the deck, and prowls the deck
 *       to attack players and ship components.</li>
 *   <li><b>Priority B (Hull Attack &amp; Ramming):</b> When approaching or when no ladders
 *       are reachable, the mob swims to intercept the waterline hull planks, delivers
 *       melee attacks with wooden impact sounds every 20 ticks, and applies physical
 *       rocking impulses to the ship.</li>
 * </ul>
 */
public class AttackAndBoardShipGoal extends Goal {

    public enum Stage {
        IDLE,
        APPROACH_BOAT,
        APPROACH_SHIP_LADDER,
        CLIMBING_LADDER,
        ON_DECK,
        APPROACH_SHIP_HULL,
        ATTACKING_SHIP_HULL
    }

    protected final Mob mob;
    protected final double searchRadius;
    /** Whether this mob is configured as hostile to players (the rule's "Hostile to Players" toggle). */
    protected final boolean attackPlayers;

    protected Boat targetBoat;
    protected SableShipData targetShip;
    protected LadderBoardingPoint targetLadder;
    protected BlockPos targetHullLocal;

    protected Stage stage = Stage.IDLE;
    protected int attackCooldown = 0;
    protected int climbTicks = 0;
    protected int onDeckTicks = 0;

    /** Polls remaining before the next (expensive) target scan in {@link #canUse()}. */
    private int scanDelay = 0;

    public AttackAndBoardShipGoal(Mob mob, double searchRadius, boolean attackPlayers) {
        this.mob = mob;
        this.searchRadius = searchRadius;
        this.attackPlayers = attackPlayers;
        this.setFlags(EnumSet.of(Goal.Flag.MOVE, Goal.Flag.LOOK));
    }

    @Override
    public boolean canUse() {
        // canUse() is polled every other tick for every idle mob, and the scans below (entity query over a
        // 2*radius cube, sub-level lookup) are expensive. Stagger them to roughly every 10 ticks per mob.
        if (this.scanDelay > 0) {
            this.scanDelay--;
            return false;
        }
        this.scanDelay = 4 + this.mob.getRandom().nextInt(3);

        // A nearby target that is not riding a boat belongs to the mob's normal combat AI
        if (shouldYieldToNearbyTarget()) {
            return false;
        }

        Vec3 mobPos = this.mob.position();

        // 1. Scan for assembled Sable ships carrying/occupied by Survival or Adventure players only
        SableShipData chosenShip = null;
        double closestShipDistSq = Double.MAX_VALUE;
        if (this.mob.level() instanceof ServerLevel serverLevel && SableBridge.isSableLoaded()) {
            List<SableShipData> nearbyShips = SableBridge.findNearbyShips(serverLevel, mobPos, this.searchRadius);
            for (SableShipData ship : nearbyShips) {
                if (!isShipInWater(ship) || !hasSurvivalPlayerOnShip(serverLevel, ship, 4.0)) continue;
                double dsq = ship.getWorldBounds().distanceToSqr(mobPos);
                if (dsq < closestShipDistSq) {
                    closestShipDistSq = dsq;
                    chosenShip = ship;
                }
            }
        }

        // 2. Scan for vanilla Boats piloted/occupied by Survival or Adventure players only
        Boat chosenBoat = null;
        double closestBoatDistSq = Double.MAX_VALUE;
        final double radiusSq = this.searchRadius * this.searchRadius;
        List<Boat> nearbyBoats = this.mob.level().getEntitiesOfClass(
                Boat.class,
                this.mob.getBoundingBox().inflate(this.searchRadius),
                b -> b.isAlive() && !b.isRemoved() && this.mob.distanceToSqr(b) < radiusSq && hasSurvivalPlayerInBoat(b)
        );
        for (Boat boat : nearbyBoats) {
            double dsq = this.mob.distanceToSqr(boat);
            if (dsq < closestBoatDistSq) {
                closestBoatDistSq = dsq;
                chosenBoat = boat;
            }
        }

        if (chosenShip != null && chosenBoat != null) {
            if (closestShipDistSq <= closestBoatDistSq) {
                if (setupShipTarget(chosenShip)) return true;
                setupBoatTarget(chosenBoat);
                return true;
            } else {
                setupBoatTarget(chosenBoat);
                return true;
            }
        } else if (chosenShip != null) {
            return setupShipTarget(chosenShip);
        } else if (chosenBoat != null) {
            setupBoatTarget(chosenBoat);
            return true;
        }

        return false;
    }

    /**
     * True when the mob's current attack target is standing close by and is not in a boat. The mob's own
     * melee goal (lower priority than this one) should handle it instead of this goal pulling the mob away
     * to attack an empty boat or ship.
     */
    private boolean shouldYieldToNearbyTarget() {
        LivingEntity currentTarget = this.mob.getTarget();
        if (currentTarget == null || !currentTarget.isAlive() || currentTarget.isRemoved()) return false;
        if (currentTarget instanceof Player p && !isSurvivalPlayer(p)) return false;
        boolean targetInBoat = currentTarget.getVehicle() instanceof Boat;
        if (targetInBoat) return false;
        // If target is elevated above the mob (e.g. standing on a ship deck), let this goal board/attack the ship.
        if (currentTarget.getY() - this.mob.getY() > 1.5) {
            return false;
        }
        if (this.targetShip != null && !this.targetShip.isRemoved()) {
            AABB bounds = this.targetShip.getWorldBounds();
            if (bounds != null && bounds.inflate(3.0).contains(currentTarget.position())) {
                return false;
            }
        }
        return this.mob.distanceToSqr(currentTarget) < 36.0;
    }

    private void setupBoatTarget(Boat boat) {
        this.targetBoat = boat;
        this.targetShip = null;
        this.targetLadder = null;
        this.targetHullLocal = null;
        this.stage = Stage.APPROACH_BOAT;
    }

    public static boolean canMobClimbLadders(Mob mob) {
        if (CerbonsApiBridge.isCerbonsMultipart(mob) || SpineSegmentManager.hasSpineSegments(mob)
                || mob.isMultipartEntity() || mob.isNoGravity() || mob.getBbWidth() > 1.6f) {
            return false;
        }
        if (mob instanceof net.minecraft.world.entity.animal.Squid) return false;
        if (mob instanceof net.minecraft.world.entity.animal.WaterAnimal && !(mob instanceof net.minecraft.world.entity.animal.Dolphin) && !(mob instanceof net.minecraft.world.entity.animal.Turtle)) return false;
        if (mob instanceof net.minecraft.world.entity.animal.AbstractFish) return false;
        if (mob instanceof net.minecraft.world.entity.monster.Guardian) return false;
        String id = mob.getType().getDescriptionId().toLowerCase(Locale.ROOT);
        if (id.contains("leviathan") || id.contains("kraken") || id.contains("abaia")
                || id.contains("bakunawa") || id.contains("bake_kujira")
                || id.contains("serpent") || id.contains("whale") || id.contains("shark")) {
            return false;
        }
        return true;
    }

    private static boolean isSurvivalPlayer(Player p) {
        return p != null && p.isAlive() && !p.isRemoved() && !p.isCreative() && !p.isSpectator();
    }

    private static boolean hasSurvivalPlayerOnShip(ServerLevel level, SableShipData ship, double pad) {
        if (level == null || ship == null || ship.isRemoved()) return false;
        AABB bounds = ship.getWorldBounds();
        if (bounds == null) return false;
        AABB check = bounds.inflate(pad);
        for (Player player : level.players()) {
            if (isSurvivalPlayer(player) && check.contains(player.position())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasSurvivalPlayerInBoat(Boat boat) {
        if (boat == null || !boat.isAlive() || boat.isRemoved()) return false;
        for (Entity passenger : boat.getPassengers()) {
            if (passenger instanceof Player player && isSurvivalPlayer(player)) {
                return true;
            }
        }
        return false;
    }

    private boolean isShipInWater(SableShipData ship) {
        if (ship == null || ship.isRemoved()) return false;
        AABB bounds = ship.getWorldBounds();
        return bounds != null && bounds.minY <= this.mob.level().getSeaLevel() + 3.0;
    }

    private boolean setupShipTarget(SableShipData ship) {
        this.targetShip = ship;
        this.targetBoat = null;
        this.climbTicks = 0;
        this.onDeckTicks = 0;

        SableShipData.ShipScanResult scan = ship.getScan(this.mob.level().getGameTime());

        // Priority A: Check for ladder boarding points (only for player-hostile climbing-capable mobs)
        LadderBoardingPoint bestLadder = null;
        if (this.attackPlayers && canMobClimbLadders(this.mob)) {
            bestLadder = findClosestBoardingPoint(ship, scan.ladders);
            if (bestLadder == null) {
                // Check for low gunwales if no ladder is present
                bestLadder = findClosestBoardingPoint(ship, scan.lowGunwales);
            }
        }

        if (bestLadder != null) {
            this.targetLadder = bestLadder;
            this.targetHullLocal = null;
            this.stage = Stage.APPROACH_SHIP_LADDER;
            return true;
        } else {
            // Priority B: Hull ramming / attack
            this.targetLadder = null;
            this.targetHullLocal = findClosestHullBlock(ship, scan.waterlineHullPerimeter);
            if (this.targetHullLocal == null) {
                this.targetShip = null;
                this.stage = Stage.IDLE;
                return false;
            }
            this.stage = Stage.APPROACH_SHIP_HULL;
            return true;
        }
    }

    private LadderBoardingPoint findClosestBoardingPoint(SableShipData ship, List<LadderBoardingPoint> points) {
        if (points == null || points.isEmpty()) return null;
        LadderBoardingPoint closest = null;
        double bestDistSq = Double.MAX_VALUE;
        Vec3 mobPos = this.mob.position();
        for (LadderBoardingPoint pt : points) {
            Vec3 frontPos = pt.getFrontWorld(ship);
            double dsq = mobPos.distanceToSqr(frontPos);
            if (dsq < bestDistSq) {
                bestDistSq = dsq;
                closest = pt;
            }
        }
        return closest;
    }

    private BlockPos findClosestHullBlock(SableShipData ship, List<BlockPos> hullBlocks) {
        if (hullBlocks == null || hullBlocks.isEmpty()) return null;
        BlockPos closest = null;
        double bestDistSq = Double.MAX_VALUE;
        Vec3 mobPos = this.mob.position();
        for (BlockPos hp : hullBlocks) {
            Vec3 worldPos = ship.transformPosition(Vec3.atCenterOf(hp));
            double dsq = mobPos.distanceToSqr(worldPos);
            if (dsq < bestDistSq) {
                bestDistSq = dsq;
                closest = hp;
            }
        }
        return closest;
    }

    @Override
    public boolean canContinueToUse() {
        // Previously only canUse() checked for a nearby target, so once started the mob kept hammering an empty
        // boat while a player stood next to it. (On deck the goal sets the target itself, so don't yield there.)
        if (this.stage != Stage.CLIMBING_LADDER && this.stage != Stage.ON_DECK && shouldYieldToNearbyTarget()) {
            return false;
        }

        if (this.targetBoat != null) {
            return this.targetBoat.isAlive()
                    && !this.targetBoat.isRemoved()
                    && hasSurvivalPlayerInBoat(this.targetBoat)
                    && this.mob.distanceToSqr(this.targetBoat) < (this.searchRadius * this.searchRadius);
        }

        if (this.targetShip != null) {
            if (!isShipInWater(this.targetShip)) return false;
            if (this.targetLadder == null && this.targetHullLocal == null) return false;
            if (this.mob.level() instanceof ServerLevel sl && !hasSurvivalPlayerOnShip(sl, this.targetShip, 8.0)) {
                return false;
            }
            double distSq = this.targetShip.getWorldBounds().distanceToSqr(this.mob.position());
            return distSq < (this.searchRadius * this.searchRadius);
        }

        return false;
    }

    /** True if this goal instance was built with the given settings (used to detect outdated goals). */
    public boolean hasSettings(double searchRadius, boolean attackPlayers) {
        return this.searchRadius == searchRadius && this.attackPlayers == attackPlayers;
    }

    /** True when this mob is actively pursuing/attacking a ship or boat near {@code pos}. */
    public boolean isActivelyAttackingNear(Vec3 pos, double maxDist) {
        if (this.stage == Stage.IDLE) return false;
        double maxSq = maxDist * maxDist;
        if (this.targetBoat != null && this.targetBoat.isAlive() && !this.targetBoat.isRemoved()) {
            return this.targetBoat.position().distanceToSqr(pos) <= maxSq;
        }
        if (this.targetShip != null && !this.targetShip.isRemoved()) {
            return this.targetShip.getWorldBounds().distanceToSqr(pos) <= maxSq;
        }
        return false;
    }

    /**
     * Without this, Mob#serverAiStep only ticks running goals on every second game tick (the parity depends
     * on the mob's id and spawn tick). The goal relies on {@code tickCount % 10/20/30} checks for navigation
     * and target refresh, which never fire for mobs whose polls land on odd tickCounts, and its "20 tick"
     * attack cooldown effectively lasted 40 ticks.
     */
    @Override
    public boolean requiresUpdateEveryTick() {
        return true;
    }

    @Override
    public void start() {
        this.attackCooldown = 0;
        this.climbTicks = 0;
        this.onDeckTicks = 0;
        if (this.mob.isInWater()) {
            this.mob.setSwimming(true);
        }
    }

    @Override
    public void tick() {
        if (this.attackCooldown > 0) {
            this.attackCooldown--;
        }

        // Dispatch based on active target and current stage
        if (this.targetBoat != null) {
            tickVanillaBoat();
        } else if (this.targetShip != null) {
            tickSableShip();
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Vanilla Boat Pursuit & Attack
    // ─────────────────────────────────────────────────────────────────────────────

    private void tickVanillaBoat() {
        if (this.targetBoat == null) return;

        double dx = this.targetBoat.getX() - this.mob.getX();
        double dy = (this.targetBoat.getY() - 0.25) - this.mob.getY();
        double dz = this.targetBoat.getZ() - this.mob.getZ();
        double distHorizontalSq = dx * dx + dz * dz;
        double distTotalSq = distHorizontalSq + (dy * dy);

        alignLookAndYaw(dx, dz, distHorizontalSq, new Vec3(this.targetBoat.getX(), this.targetBoat.getY(), this.targetBoat.getZ()));

        boolean isGiantBoss = CerbonsApiBridge.isCerbonsMultipart(this.mob)
                || SpineSegmentManager.hasSpineSegments(this.mob)
                || this.mob.isMultipartEntity()
                || this.mob.getBbWidth() > 2.2f;
        double reach = (this.mob.getBbWidth() * 0.5) + (this.targetBoat.getBbWidth() * 0.5)
                + (isGiantBoss ? (3.0 + this.mob.getScale() * 1.5) : 1.2);
        if (distTotalSq <= (reach * reach)) {
            if (this.mob.isInWater()) {
                this.mob.setDeltaMovement(this.mob.getDeltaMovement().scale(0.8));
            } else {
                this.mob.getNavigation().stop();
            }
            if (this.attackCooldown <= 0) {
                performVanillaBoatAttack();
            }
        } else {
            if (this.mob.isInWater()) {
                applyAquaticSwimVelocity(dx, dy, dz, distTotalSq, this.targetBoat.getY() - 0.35);
            } else {
                if (this.mob.tickCount % 10 == 0) {
                    this.mob.getNavigation().moveTo(this.targetBoat.getX(), this.targetBoat.getY(), this.targetBoat.getZ(), 1.25);
                }
            }
        }
    }

    private void performVanillaBoatAttack() {
        this.attackCooldown = 20;
        this.mob.swing(InteractionHand.MAIN_HAND);
        this.mob.playSound(SoundEvents.PLAYER_ATTACK_STRONG, 1.0F, 0.8F);
        this.mob.playSound(SoundEvents.ZOMBIE_ATTACK_WOODEN_DOOR, 0.7F, 1.1F);

        float damage = (float) this.mob.getAttributeValue(Attributes.ATTACK_DAMAGE);
        if (damage <= 0.0f) damage = 4.0f;

        List<Entity> passengers = new ArrayList<>(this.targetBoat.getPassengers());
        this.targetBoat.hurt(this.mob.damageSources().mobAttack(this.mob), damage);

        // Only hit passengers this mob is actually hostile to: players (when the rule makes it hostile to
        // players) or its current attack target. Villagers, pets and other mobs riding the boat are left alone.
        for (Entity passenger : passengers) {
            if (!(passenger instanceof LivingEntity livingPassenger)) continue;
            if (livingPassenger instanceof Player p && !isSurvivalPlayer(p)) continue;
            boolean isHostileTarget = livingPassenger == this.mob.getTarget()
                    || (this.attackPlayers && livingPassenger instanceof Player);
            if (!isHostileTarget) continue;

            livingPassenger.hurt(this.mob.damageSources().mobAttack(this.mob), damage);
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Sable Assembled Ship Pursuit, Boarding & Ramming
    // ─────────────────────────────────────────────────────────────────────────────

    private void tickSableShip() {
        if (this.targetShip == null || this.targetShip.isRemoved()) return;

        // Periodic target verification / refresh (every 30 ticks)
        if (this.mob.tickCount % 30 == 0 && this.stage != Stage.CLIMBING_LADDER && this.stage != Stage.ON_DECK) {
            SableShipData.ShipScanResult scan = this.targetShip.getScan(this.mob.level().getGameTime());
            LadderBoardingPoint ladder = null;
            if (this.attackPlayers && canMobClimbLadders(this.mob)) {
                ladder = findClosestBoardingPoint(this.targetShip, scan.ladders);
                if (ladder == null) {
                    ladder = findClosestBoardingPoint(this.targetShip, scan.lowGunwales);
                }
            }
            if (ladder != null) {
                this.targetLadder = ladder;
                this.stage = Stage.APPROACH_SHIP_LADDER;
            } else {
                BlockPos nearestHull = findClosestHullBlock(this.targetShip, scan.waterlineHullPerimeter);
                if (nearestHull != null) {
                    this.targetHullLocal = nearestHull;
                }
                if (this.stage != Stage.ATTACKING_SHIP_HULL) {
                    this.stage = Stage.APPROACH_SHIP_HULL;
                }
            }
        }

        switch (this.stage) {
            case APPROACH_SHIP_LADDER -> tickApproachShipLadder();
            case CLIMBING_LADDER     -> tickClimbingLadder();
            case ON_DECK             -> tickOnDeck();
            case APPROACH_SHIP_HULL, ATTACKING_SHIP_HULL -> tickApproachOrAttackHull();
            default -> {}
        }
    }

    /**
     * Priority A1: Navigate/swim toward the base of the ship's boarding ladder.
     */
    private void tickApproachShipLadder() {
        if (this.targetLadder == null || !canMobClimbLadders(this.mob)) {
            this.stage = Stage.APPROACH_SHIP_HULL;
            return;
        }

        Vec3 frontWorld = this.targetLadder.getFrontWorld(this.targetShip);
        Vec3 bottomWorld = this.targetLadder.getBottomWorld(this.targetShip);

        double dx = frontWorld.x - this.mob.getX();
        double dy = (frontWorld.y - 0.2) - this.mob.getY();
        double dz = frontWorld.z - this.mob.getZ();
        double distHorizontalSq = dx * dx + dz * dz;
        double distTotalSq = distHorizontalSq + (dy * dy);

        alignLookAndYaw(dx, dz, distHorizontalSq, frontWorld);

        if (this.mob.isInWater()) {
            applyAquaticSwimVelocity(dx, dy, dz, distTotalSq, frontWorld.y - 0.1);
        } else {
            if (this.mob.tickCount % 10 == 0) {
                this.mob.getNavigation().moveTo(frontWorld.x, frontWorld.y, frontWorld.z, 1.25);
            }
        }

        // Distance check to ladder base (1.75 blocks)
        double distToFront = this.mob.position().distanceTo(frontWorld);
        double distToBottom = this.mob.position().distanceTo(bottomWorld);
        if (Math.min(distToFront, distToBottom) <= 1.75) {
            this.stage = Stage.CLIMBING_LADDER;
            this.climbTicks = 0;
            this.mob.playSound(SoundEvents.LADDER_STEP, 1.0F, 1.0F);
        }
    }

    /**
     * Priority A2: Smoothly hoist the mob up the ladder rungs onto the ship's deck.
     */
    private void tickClimbingLadder() {
        if (this.targetLadder == null || !isShipInWater(this.targetShip) || !canMobClimbLadders(this.mob)) {
            this.stage = Stage.APPROACH_SHIP_HULL;
            return;
        }

        this.climbTicks++;

        Vec3 bottomWorld = this.targetLadder.getBottomWorld(this.targetShip);
        Vec3 topWorld = this.targetLadder.getTopWorld(this.targetShip);
        double deckWorldY = topWorld.y + 0.5;
        if (deckWorldY > this.mob.level().getSeaLevel() + 14.0) {
            this.stage = Stage.APPROACH_SHIP_HULL;
            return;
        }

        // 1. Face the ladder rungs
        double dx = bottomWorld.x - this.mob.getX();
        double dz = bottomWorld.z - this.mob.getZ();
        // Drop back into water if a moving ship sails away so the mob never levitates over open ocean.
        if (dx * dx + dz * dz > 9.0) {
            this.stage = Stage.APPROACH_SHIP_LADDER;
            return;
        }
        float targetYaw = (float) (Math.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        this.mob.setYRot(targetYaw);
        this.mob.yBodyRot = targetYaw;
        this.mob.yHeadRot = targetYaw;
        this.mob.getLookControl().setLookAt(bottomWorld.x, this.mob.getEyeY(), bottomWorld.z, 30.0F, 30.0F);

        // 2. Set upward climbing velocity (0.22 blocks/tick) and reset fall distance
        double vx = Mth.clamp(dx * 0.25, -0.15, 0.15);
        double vz = Mth.clamp(dz * 0.25, -0.15, 0.15);
        this.mob.setDeltaMovement(vx, 0.22, vz);
        this.mob.resetFallDistance();
        this.mob.fallDistance = 0.0F;

        if (this.mob.isInWater()) {
            this.mob.setSwimming(false);
        }

        if (this.climbTicks % 6 == 0) {
            this.mob.playSound(SoundEvents.LADDER_STEP, 0.8F, 1.0F);
        }

        // 3. Check if mob reached deck level (topOfLadderWorldY + 0.5)
        if (this.climbTicks > 120 && this.mob.getY() < (deckWorldY - 0.25)) {
            this.stage = Stage.APPROACH_SHIP_HULL;
            return;
        }
        if (this.mob.getY() >= (deckWorldY - 0.25)) {
            Vec3 stepWorld = this.targetLadder.getDeckStepWorld(this.targetShip);
            double fwdX = stepWorld.x - this.mob.getX();
            double fwdZ = stepWorld.z - this.mob.getZ();

            if (fwdX * fwdX + fwdZ * fwdZ > 16.0) {
                this.stage = Stage.APPROACH_SHIP_HULL;
                return;
            }
            // Smooth step forward onto deck
            this.mob.setDeltaMovement(fwdX * 0.35, 0.18, fwdZ * 0.35);
            this.mob.setPos(this.mob.getX() + fwdX * 0.2, deckWorldY, this.mob.getZ() + fwdZ * 0.2);
            this.mob.resetFallDistance();
            this.mob.fallDistance = 0.0F;

            this.stage = Stage.ON_DECK;
            this.onDeckTicks = 0;
            this.mob.playSound(SoundEvents.WOOD_STEP, 1.0F, 1.0F);
        }
    }

    /**
     * Priority A3: Mob is on deck; prowl the moving deck and hunt players or ship components.
     */
    private void tickOnDeck() {
        this.onDeckTicks++;

        // If mob fell overboard or is no longer within the ship's bounds, leave ON_DECK and re-approach.
        AABB shipBounds = this.targetShip.getWorldBounds();
        boolean outsideHull = shipBounds == null || !shipBounds.inflate(2.5).contains(this.mob.position());
        boolean inWaterLow = this.mob.isInWater() && (shipBounds == null
                || !shipBounds.inflate(0.5).contains(this.mob.position())
                || this.mob.getY() <= this.mob.level().getSeaLevel() + 0.5);
        if (outsideHull || inWaterLow) {
            this.stage = (this.attackPlayers && this.targetLadder != null && canMobClimbLadders(this.mob))
                    ? Stage.APPROACH_SHIP_LADDER : Stage.APPROACH_SHIP_HULL;
            return;
        }

        // Hunt survival players aboard/right beside the ship so boarded mobs don't walk off the deck toward shore players.
        Player nearestPlayer = null;
        if (this.attackPlayers && shipBounds != null) {
            AABB deckZone = shipBounds.inflate(5.0);
            double bestDistSq = Double.MAX_VALUE;
            for (Player p : this.mob.level().players()) {
                if (isSurvivalPlayer(p) && deckZone.contains(p.position())) {
                    double dsq = this.mob.distanceToSqr(p);
                    if (dsq < bestDistSq) {
                        bestDistSq = dsq;
                        nearestPlayer = p;
                    }
                }
            }
        }
        if (nearestPlayer != null) {
            this.mob.setTarget(nearestPlayer);
            if (this.mob.tickCount % 10 == 0) {
                this.mob.getNavigation().moveTo(nearestPlayer, 1.25);
            }
            // Sable ship decks sit in plot space so vanilla A* navigation often reports no path;
            // steer directly across the deck when pathfinding stalls.
            if (this.mob.getNavigation().isDone() || !this.mob.getNavigation().isInProgress()) {
                this.mob.getMoveControl().setWantedPosition(
                        nearestPlayer.getX(), nearestPlayer.getY(), nearestPlayer.getZ(), 1.25);
                this.mob.getLookControl().setLookAt(nearestPlayer, 30.0F, 30.0F);
            }

            // This goal holds MOVE|LOOK at priority 1, so the mob's own (lower priority) melee goal cannot run
            // while we are active. Deliver the melee attack here, otherwise boarded mobs never hurt anyone.
            double reach = this.mob.getBbWidth() * 2.0F;
            double reachSqr = reach * reach + nearestPlayer.getBbWidth();
            if (this.attackCooldown <= 0
                    && this.mob.distanceToSqr(nearestPlayer) <= reachSqr
                    && Math.abs(this.mob.getY() - nearestPlayer.getY()) <= 2.5
                    && this.mob.getSensing().hasLineOfSight(nearestPlayer)) {
                this.attackCooldown = 20;
                this.mob.swing(InteractionHand.MAIN_HAND);
                this.mob.doHurtTarget(nearestPlayer);
            }
        } else {
            // Pathfind across deck toward the ship's deck center or helm
            Vec3 deckCenter = this.targetShip.getDeckCenterWorld();
            if (this.mob.tickCount % 20 == 0) {
                this.mob.getNavigation().moveTo(deckCenter.x, deckCenter.y, deckCenter.z, 1.1);
            }
            if ((this.mob.getNavigation().isDone() || !this.mob.getNavigation().isInProgress())
                    && this.mob.position().distanceToSqr(deckCenter) > 4.0) {
                this.mob.getMoveControl().setWantedPosition(deckCenter.x, deckCenter.y, deckCenter.z, 1.1);
            }
        }
    }

    /**
     * Priority B: Intercept and ram the waterline hull planks.
     */
    private void tickApproachOrAttackHull() {
        if (this.targetHullLocal == null) {
            SableShipData.ShipScanResult scan = this.targetShip.getScan(this.mob.level().getGameTime());
            this.targetHullLocal = findClosestHullBlock(this.targetShip, scan.waterlineHullPerimeter);
            if (this.targetHullLocal == null) return;
        }

        Vec3 hullWorld = this.targetShip.transformPosition(Vec3.atCenterOf(this.targetHullLocal));

        double dx = hullWorld.x - this.mob.getX();
        double dy = (hullWorld.y - 0.2) - this.mob.getY();
        double dz = hullWorld.z - this.mob.getZ();
        double distHorizontalSq = dx * dx + dz * dz;
        double distTotalSq = distHorizontalSq + (dy * dy);

        alignLookAndYaw(dx, dz, distHorizontalSq, hullWorld);

        // Melee reach check scaled with mob width; giant multipart sea monsters keep hull standoff so their
        // elongated head/neck bites the ship without ramming their root collider through the hull.
        boolean isGiantBoss = CerbonsApiBridge.isCerbonsMultipart(this.mob)
                || SpineSegmentManager.hasSpineSegments(this.mob)
                || this.mob.isMultipartEntity()
                || this.mob.getBbWidth() > 2.2f;
        double reach = (this.mob.getBbWidth() * 0.5) + (isGiantBoss ? (3.5 + this.mob.getScale() * 2.0) : 1.8);
        double distToHull = this.mob.position().distanceTo(hullWorld);

        if (distToHull <= Math.max(reach, 2.5)) {
            this.stage = Stage.ATTACKING_SHIP_HULL;
            if (this.mob.isInWater()) {
                this.mob.setDeltaMovement(this.mob.getDeltaMovement().scale(0.8));
            } else {
                this.mob.getNavigation().stop();
            }
            if (this.attackCooldown <= 0) {
                performShipHullAttack(hullWorld);
            }
        } else {
            this.stage = Stage.APPROACH_SHIP_HULL;
            if (this.mob.isInWater()) {
                applyAquaticSwimVelocity(dx, dy, dz, distTotalSq, hullWorld.y - 0.2);
            } else {
                // Avoid triggering expensive 64-block A* land pathfinding on giant non-climbing sea monsters.
                if (canMobClimbLadders(this.mob) && this.mob.tickCount % 10 == 0) {
                    this.mob.getNavigation().moveTo(hullWorld.x, hullWorld.y, hullWorld.z, 1.25);
                }
            }
        }
    }

    private void performShipHullAttack(Vec3 hitPos) {
        this.attackCooldown = 20; // 20 ticks = 1 attack per second
        this.mob.swing(InteractionHand.MAIN_HAND);

        // Play authentic wooden hull impact sounds
        this.mob.playSound(SoundEvents.ZOMBIE_ATTACK_WOODEN_DOOR, 1.0F, 0.9F + (this.mob.getRandom().nextFloat() * 0.2F));
        this.mob.playSound(SoundEvents.PLAYER_ATTACK_STRONG, 0.8F, 0.8F);

        float damage = (float) this.mob.getAttributeValue(Attributes.ATTACK_DAMAGE);
        if (damage <= 0.0f) damage = 4.0f;

        // Apply physical knock and rocking impulse to the assembled ship contraption
        // Sable expects a plot-local position and a local-frame impulse, not world-space values.
        if (this.targetHullLocal != null && isShipInWater(this.targetShip)) {
            double hx = hitPos.x - this.mob.getX();
            double hz = hitPos.z - this.mob.getZ();
            double hLen = Math.sqrt(hx * hx + hz * hz);
            if (hLen > 1.0e-4) {
                // Strictly horizontal, capped ram impulse so sea monsters rock/shove hulls instead of launching them into orbit.
                double impulseMag = Mth.clamp(damage * 80.0, 400.0, 2800.0);
                Vec3 worldImpulse = new Vec3((hx / hLen) * impulseMag, 0.0, (hz / hLen) * impulseMag);
                Vec3 localImpulse = this.targetShip.transformNormalInverse(worldImpulse);
                if (localImpulse != null) {
                    SableBridge.applyImpulseAtPoint(this.targetShip.subLevel(), Vec3.atCenterOf(this.targetHullLocal), localImpulse);
                }
            }
        }

        // Damage players right at the struck hull edge (tight radius + LOS avoids hitting through enclosed cabins)
        double impactRadius = Mth.clamp(this.mob.getBbWidth() * 0.5, 2.0, 3.0);
        AABB impactZone = new AABB(hitPos.x - impactRadius, hitPos.y - 1.5, hitPos.z - impactRadius,
                hitPos.x + impactRadius, hitPos.y + 2.2, hitPos.z + impactRadius);
        if (this.attackPlayers) {
            List<Player> nearbyPlayers = this.mob.level().getEntitiesOfClass(
                    Player.class, impactZone, EntitySelector.NO_CREATIVE_OR_SPECTATOR);
            for (Player p : nearbyPlayers) {
                if (this.mob.getSensing().hasLineOfSight(p) || p.position().distanceToSqr(hitPos) <= 4.0) {
                    p.hurt(this.mob.damageSources().mobAttack(this.mob), damage);
                }
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────────
    // Movement & Look Helpers
    // ─────────────────────────────────────────────────────────────────────────────

    private void alignLookAndYaw(double dx, double dz, double distHorizontalSq, Vec3 targetPos) {
        if (distHorizontalSq > 0.05) {
            float targetYaw = (float) (Math.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
            boolean isGiantBoss = CerbonsApiBridge.isCerbonsMultipart(this.mob)
                    || SpineSegmentManager.hasSpineSegments(this.mob);
            float maxTurn = isGiantBoss ? 6.0F : 18.0F;
            float delta = Mth.wrapDegrees(targetYaw - this.mob.getYRot());
            float nextYaw = this.mob.getYRot() + Mth.clamp(delta, -maxTurn, maxTurn);
            this.mob.setYRot(nextYaw);
            this.mob.yBodyRot = nextYaw;
            this.mob.yHeadRot = nextYaw;
        }
        this.mob.getLookControl().setLookAt(targetPos.x, targetPos.y, targetPos.z, 15.0F, 15.0F);
    }

    private void applyAquaticSwimVelocity(double dx, double dy, double dz, double distTotalSq, double clampMaxY) {
        if (!this.mob.isInWater()) {
            return;
        }

        if (this.mob.canBreatheUnderwater() || this.mob.isSwimming()) {
            this.mob.setSwimming(true);
        }

        if (distTotalSq > 0.4) {
            double speedAttr = this.mob.getAttribute(Attributes.MOVEMENT_SPEED) != null
                    ? this.mob.getAttributeValue(Attributes.MOVEMENT_SPEED)
                    : 0.25;
            boolean isGiantBoss = CerbonsApiBridge.isCerbonsMultipart(this.mob)
                    || SpineSegmentManager.hasSpineSegments(this.mob);
            // Hard-cap swim speed so fast aquatic bosses (e.g. Leviathan with 1.3x speed) never rocket/teleport across water.
            double maxSwim = isGiantBoss ? 0.60 : 0.80;
            double swimSpeed = Mth.clamp(speedAttr * (isGiantBoss ? 1.15 : 1.45), 0.28, maxSwim);

            double dist = Math.sqrt(distTotalSq);
            double dirX = dx / dist;
            double dirY = dy / dist;
            double dirZ = dz / dist;

            if (this.mob.getY() >= clampMaxY && dirY > 0) {
                dirY = 0.0;
            }

            Vec3 currentMotion = this.mob.getDeltaMovement();
            double targetVx = dirX * swimSpeed;
            double targetVy = dirY * swimSpeed;
            double targetVz = dirZ * swimSpeed;

            double newVx = currentMotion.x + (targetVx - currentMotion.x) * 0.25;
            double newVz = currentMotion.z + (targetVz - currentMotion.z) * 0.25;
            double horizLen = Math.sqrt(newVx * newVx + newVz * newVz);
            if (horizLen > maxSwim && horizLen > 1.0e-4) {
                double scale = maxSwim / horizLen;
                newVx *= scale;
                newVz *= scale;
            }

            double newVy;
            if (this.mob.getY() >= clampMaxY && currentMotion.y <= 0) {
                newVy = currentMotion.y;
            } else {
                newVy = Mth.clamp(currentMotion.y + (targetVy - currentMotion.y) * 0.25, -0.5, 0.35);
            }

            this.mob.setDeltaMovement(newVx, newVy, newVz);
        }
    }

    @Override
    public void stop() {
        this.targetBoat = null;
        this.targetShip = null;
        this.targetLadder = null;
        this.targetHullLocal = null;
        this.stage = Stage.IDLE;
        this.mob.getNavigation().stop();
    }
}
