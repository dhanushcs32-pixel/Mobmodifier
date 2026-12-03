package com.serenemobmodifier.client;

import com.mojang.blaze3d.platform.InputConstants;
import com.serenemobmodifier.SereneMobModifier;
import com.serenemobmodifier.client.gui.MobModifierScreen;
import com.serenemobmodifier.logic.MobModifierApplier;
import com.serenemobmodifier.logic.cerbon.CerbonsApiBridge;
import com.serenemobmodifier.logic.spine.SpineSegmentManager;
import com.serenemobmodifier.network.ClientRuleCache;
import com.serenemobmodifier.network.MeleeAttackSegmentPayload;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Registers the key binding that opens the Mob Modifier configuration GUI and
 * listens
 * for client-side empty-click melee swings against outer multi-part / spine
 * segments.
 */
public final class KeyBindings {

    public static final KeyMapping OPEN_MENU = new KeyMapping(
            "key.serenemobmodifier.open_menu",
            InputConstants.Type.KEYSYM,
            GLFW.GLFW_KEY_M,
            "key.categories.serenemobmodifier");

    private KeyBindings() {
    }

    // ── Mod event bus: registration ──────────────────────────────────────────

    @EventBusSubscriber(modid = SereneMobModifier.MOD_ID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.MOD)
    public static final class ModEvents {
        @SubscribeEvent
        public static void onRegisterKeyMappings(RegisterKeyMappingsEvent event) {
            event.register(OPEN_MENU);
            SereneMobModifier.LOGGER.debug("[SereneMobModifier] Registered key binding: M → Open Mob Modifier Menu");
        }
    }

    // ── Game event bus: tick & interaction listener ──────────────────────────

    @EventBusSubscriber(modid = SereneMobModifier.MOD_ID, value = Dist.CLIENT, bus = EventBusSubscriber.Bus.GAME)
    public static final class GameEvents {
        /**
         * Forget the previous server's rules so they are never shown while connected to
         * a different one.
         */
        @SubscribeEvent
        public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
            ClientRuleCache.clear();
            SpineSegmentManager.clearCaches();
            if (Minecraft.getInstance().getSingleplayerServer() == null) {
                MobModifierApplier.clearCaches();
                CerbonsApiBridge.clearCaches();
            }
        }

        @SubscribeEvent
        public static void onClientTick(ClientTickEvent.Post event) {
            Minecraft mc = Minecraft.getInstance();
            while (OPEN_MENU.consumeClick()) {
                if (mc.screen == null) {
                    mc.setScreen(new MobModifierScreen());
                }
            }
        }

        /**
         * Intercepts left-clicks in empty air when aiming at outer segments of large
         * sea monsters
         * (where vanilla client picking or CerbonsAPI attackHook missed the entity) and
         * transmits
         * an attack packet to the server.
         */
        @SubscribeEvent
        public static void onLeftClickEmpty(PlayerInteractEvent.LeftClickEmpty event) {
            if (!event.getLevel().isClientSide())
                return;
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null || mc.player.isSpectator())
                return;
            if (mc.getConnection() == null || !mc.getConnection().hasChannel(MeleeAttackSegmentPayload.TYPE))
                return;

            LivingEntity bestTarget = findAimedMultipartTarget(mc, Double.MAX_VALUE);
            if (bestTarget != null) {
                PacketDistributor.sendToServer(new MeleeAttackSegmentPayload(bestTarget.getId()));
            }
        }

        /**
         * Also catch swings aimed at an outer segment sitting in front of a ship deck
         * or seabed block.
         */
        @SubscribeEvent
        public static void onLeftClickBlock(PlayerInteractEvent.LeftClickBlock event) {
            if (!event.getLevel().isClientSide() || event.getAction() != PlayerInteractEvent.LeftClickBlock.Action.START)
                return;
            Minecraft mc = Minecraft.getInstance();
            if (mc.player == null || mc.level == null || mc.player.isSpectator())
                return;
            if (mc.getConnection() == null || !mc.getConnection().hasChannel(MeleeAttackSegmentPayload.TYPE))
                return;

            Vec3 eyePos = mc.player.getEyePosition(1.0f);
            double blockDistSq = mc.hitResult != null
                    ? eyePos.distanceToSqr(mc.hitResult.getLocation())
                    : eyePos.distanceToSqr(Vec3.atCenterOf(event.getPos()));
            LivingEntity bestTarget = findAimedMultipartTarget(mc, blockDistSq);
            if (bestTarget != null) {
                PacketDistributor.sendToServer(new MeleeAttackSegmentPayload(bestTarget.getId()));
                mc.player.swing(net.minecraft.world.InteractionHand.MAIN_HAND);
                mc.player.resetAttackStrengthTicker();
                event.setCanceled(true);
            }
        }

        private static LivingEntity findAimedMultipartTarget(Minecraft mc, double maxDistSq) {
            double reach = mc.player.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
            reach = Math.max(reach, 3.0) + 1.5;
            Vec3 eyePos = mc.player.getEyePosition(1.0f);
            Vec3 viewVec = mc.player.getViewVector(1.0f);
            Vec3 reachEnd = eyePos.add(viewVec.scale(reach));
            BlockHitResult blockClip = mc.level.clip(new ClipContext(
                    eyePos, reachEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc.player));
            if (blockClip.getType() != HitResult.Type.MISS) {
                reachEnd = blockClip.getLocation();
            }

            List<LivingEntity> candidates = new ArrayList<>();
            for (LivingEntity tracked : MobModifierApplier.getTrackedScaledEntities()) {
                if (tracked != null && tracked != mc.player && tracked.isAlive() && !tracked.isRemoved()
                        && tracked.level() == mc.level
                        && MobModifierApplier.isTrueMultipart(tracked)
                        && tracked.position().distanceToSqr(eyePos) <= 64.0 * 64.0) {
                    candidates.add(tracked);
                }
            }
            AABB searchBox = mc.player.getBoundingBox().expandTowards(viewVec.scale(reach)).inflate(6.0);
            for (LivingEntity nearby : mc.level.getEntitiesOfClass(LivingEntity.class, searchBox,
                    e -> e != mc.player && e.isAlive() && MobModifierApplier.isTrueMultipart(e))) {
                if (!candidates.contains(nearby)) {
                    candidates.add(nearby);
                }
            }

            LivingEntity bestTarget = null;
            double closestDistSq = maxDistSq;

            for (LivingEntity target : candidates) {
                for (AABB seg : MobModifierApplier.getActiveHitboxSegments(target)) {
                    Optional<Vec3> clip = seg.inflate(0.35).clip(eyePos, reachEnd);
                    if (clip.isPresent()) {
                        double d = eyePos.distanceToSqr(clip.get());
                        if (d < closestDistSq) {
                            closestDistSq = d;
                            bestTarget = target;
                        }
                    }
                }
            }
            return bestTarget;
        }
    }
}
