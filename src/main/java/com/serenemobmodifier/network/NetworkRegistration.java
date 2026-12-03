package com.serenemobmodifier.network;

import com.serenemobmodifier.SereneMobModifier;
import com.serenemobmodifier.config.MobModifierConfig;
import com.serenemobmodifier.logic.BossSpawnCapSavedData;
import com.serenemobmodifier.logic.MobModifierApplier;
import com.serenemobmodifier.logic.cerbon.CerbonsApiBridge;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.neoforged.neoforge.network.handling.IPayloadContext;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;

/**
 * Registers network payloads with NeoForge's payload handler system and provides
 * server-side handlers for rule modification and outer-segment melee attacks.
 */
@EventBusSubscriber(modid = SereneMobModifier.MOD_ID, bus = EventBusSubscriber.Bus.MOD)
public final class NetworkRegistration {

    private static final Map<UUID, Long> LAST_MELEE_PACKET_TICK = new ConcurrentHashMap<>();

    private NetworkRegistration() {}

    public static void clearCaches() {
        LAST_MELEE_PACKET_TICK.clear();
    }

    @SubscribeEvent
    public static void onRegisterPayloadHandlers(RegisterPayloadHandlersEvent event) {
        final PayloadRegistrar registrar = event.registrar(SereneMobModifier.MOD_ID).versioned("1.0.0");

        registrar.playToServer(
                UpdateMobRulePayload.TYPE,
                UpdateMobRulePayload.STREAM_CODEC,
                NetworkRegistration::handleUpdateMobRule
        );

        registrar.playToServer(
                MeleeAttackSegmentPayload.TYPE,
                MeleeAttackSegmentPayload.STREAM_CODEC,
                NetworkRegistration::handleMeleeAttackSegment
        );

        registrar.playToClient(
                SyncMobRulesPayload.TYPE,
                SyncMobRulesPayload.STREAM_CODEC,
                NetworkRegistration::handleSyncMobRules
        );

        SereneMobModifier.LOGGER.debug("[SereneMobModifier] Registered network payloads: update_mob_rule, melee_attack_segment, sync_mob_rules");
    }

    /** Builds a payload holding the server's current rule list. */
    public static SyncMobRulesPayload currentRulesPayload() {
        List<String> out = new ArrayList<>();
        List<?> configured = MobModifierConfig.MODIFIER_RULES.get();
        if (configured != null) {
            for (Object rule : configured) {
                out.add(String.valueOf(rule));
            }
        }
        return new SyncMobRulesPayload(out);
    }

    /** Sends the current rules to one player (used on login). */
    public static void syncRulesTo(ServerPlayer player) {
        PacketDistributor.sendToPlayer(player, currentRulesPayload());
    }

    /** Sends the current rules to every connected player (used after a rule changes). */
    public static void syncRulesToAll() {
        PacketDistributor.sendToAllPlayers(currentRulesPayload());
    }

    /** Client-side handler: remember the server's rules so the GUI can show them. */
    private static void handleSyncMobRules(SyncMobRulesPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> ClientRuleCache.set(payload.rules()));
    }

    /**
     * Server-side handler: validates that the sender has operator level >= 2 (or is in
     * singleplayer), then commits the rule to the in-memory config and persists to disk.
     */
    private static void handleUpdateMobRule(UpdateMobRulePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer serverPlayer)) return;

            boolean isWorldOwner = serverPlayer.getServer() != null
                    && serverPlayer.getServer().isSingleplayerOwner(serverPlayer.getGameProfile());
            if (!isWorldOwner && !serverPlayer.hasPermissions(2)) {
                serverPlayer.sendSystemMessage(
                        Component.literal("\u00A7c[SereneMobModifier] You do not have permission to modify mob rules.")
                );
                SereneMobModifier.LOGGER.warn("[SereneMobModifier] Player {} tried to modify rules without OP.",
                        serverPlayer.getName().getString());
                return;
            }

            String ruleString = payload.ruleString();
            String problem = MobModifierConfig.validateRule(ruleString);
            if (problem != null) {
                SereneMobModifier.LOGGER.warn("[SereneMobModifier] Rejected rule from {} ({}): {}",
                        serverPlayer.getName().getString(), problem, ruleString);
                serverPlayer.sendSystemMessage(
                        Component.literal("\u00A7c[SereneMobModifier] Rule rejected: " + problem)
                );
                return;
            }

            // Extract entity ID from the rule string
            String entityId = ruleString.split("\\|")[0].trim();

            // Commit to in-memory config and save to disk
            MobModifierConfig.updateRule(entityId, ruleString);
            MobModifierConfig.saveToDisk();
            MobModifierApplier.invalidateRuleCache();
            BossSpawnCapSavedData.invalidateRuleCache();

            // Keep every client's GUI in step with the server's rules
            syncRulesToAll();

            // Live-refresh only loaded entities matching the updated rule ID or namespace wildcard
            boolean isWildcard = entityId.endsWith(":*");
            String targetNs = isWildcard ? entityId.substring(0, entityId.length() - 2) : null;
            if (serverPlayer.getServer() != null) {
                for (net.minecraft.server.level.ServerLevel level : serverPlayer.getServer().getAllLevels()) {
                    for (Entity entity : level.getAllEntities()) {
                        if (entity instanceof LivingEntity living && living.isAlive()
                                && !(living instanceof Player) && living.getType() != EntityType.ARMOR_STAND) {
                            ResourceLocation key = BuiltInRegistries.ENTITY_TYPE.getKey(living.getType());
                            boolean matches = isWildcard
                                    ? key.getNamespace().equalsIgnoreCase(targetNs)
                                    : key.toString().equalsIgnoreCase(entityId);
                            if (matches) {
                                MobModifierApplier.refreshEntity(living);
                            }
                        }
                    }
                }
            }

            serverPlayer.sendSystemMessage(
                    Component.literal("\u00A7a[SereneMobModifier] Rule updated and applied for: " + entityId)
            );
            SereneMobModifier.LOGGER.info("[SereneMobModifier] Rule updated by {}: {}",
                    serverPlayer.getName().getString(), ruleString);
        });
    }

    /**
     * Server-side handler: executes a melee attack on an outer segment of a large/multipart mob.
     */
    private static void handleMeleeAttackSegment(MeleeAttackSegmentPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) return;
            if (player.isSpectator() || !player.isAlive()) return;

            long now = player.level().getGameTime();
            Long prevTick = LAST_MELEE_PACKET_TICK.get(player.getUUID());
            if (prevTick != null && now >= prevTick && (now - prevTick) < 3L) {
                return; // Rate limit: at most 1 outer-segment swing every 3 ticks
            }
            LAST_MELEE_PACKET_TICK.put(player.getUUID(), now);
            if (LAST_MELEE_PACKET_TICK.size() > 128) {
                LAST_MELEE_PACKET_TICK.entrySet().removeIf(e -> now < e.getValue() || (now - e.getValue()) > 400L);
            }

            Entity entity = player.level().getEntity(payload.targetEntityId());
            if (!(entity instanceof LivingEntity target) || target == player || target instanceof Player
                    || !target.isAlive() || target.isRemoved()) return;
            if (!MobModifierApplier.isTrueMultipart(target)) return;

            double reach = player.getAttributeValue(Attributes.ENTITY_INTERACTION_RANGE);
            reach = Math.max(reach, 3.0) + 3.0; // Generous reach tolerance for large multi-part hitboxes

            Vec3 eyePos = player.getEyePosition();
            Vec3 viewVec = player.getViewVector(1.0f);
            Vec3 reachEnd = eyePos.add(viewVec.scale(reach));
            BlockHitResult blockHit = player.level().clip(new ClipContext(
                    eyePos, reachEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player));
            if (blockHit.getType() != HitResult.Type.MISS) {
                reachEnd = blockHit.getLocation();
            }

            List<AABB> segments = MobModifierApplier.getActiveHitboxSegments(target);
            AABB hitSegment = null;
            double closestDistSq = Double.MAX_VALUE;
            for (AABB seg : segments) {
                var clip = seg.inflate(0.5).clip(eyePos, reachEnd);
                if (clip.isPresent()) {
                    double d = eyePos.distanceToSqr(clip.get());
                    if (d < closestDistSq) {
                        closestDistSq = d;
                        hitSegment = seg;
                    }
                }
            }

            if (hitSegment == null) return;

            if (CerbonsApiBridge.isCerbonsMultipart(target)) {
                CerbonsApiBridge.checkRaycastHit(target, eyePos, reachEnd);
            }

            AABB originalBb = target.getBoundingBox();
            Vec3 prePos = target.position();
            try {
                // Temporarily set bounding box to the struck segment so Sweeping Edge stays localized to the hit point.
                target.setBoundingBox(hitSegment);
                player.attack(target);
            } finally {
                if (CerbonsApiBridge.isCerbonsMultipart(target)) {
                    target.setBoundingBox(originalBb);
                    CerbonsApiBridge.scaleEntityBounds(target, target.getScale());
                } else if (target.position().distanceToSqr(prePos) < 1e-4) {
                    target.setBoundingBox(originalBb);
                } else {
                    target.refreshDimensions();
                }
            }
        });
    }
}
