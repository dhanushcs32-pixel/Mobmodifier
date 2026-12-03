package com.serenemobmodifier;

import com.mojang.logging.LogUtils;
import com.serenemobmodifier.command.MobModifierCommand;
import com.serenemobmodifier.config.MobModifierConfig;
import com.serenemobmodifier.event.EntitySpawnHandler;
import com.serenemobmodifier.logic.BossSpawnCapSavedData;
import com.serenemobmodifier.logic.MobModifierApplier;
import com.serenemobmodifier.logic.cerbon.CerbonsApiBridge;
import com.serenemobmodifier.logic.spine.SpineSegmentManager;
import com.serenemobmodifier.network.NetworkRegistration;
import com.serenemobmodifier.logic.sable.SableBridge;
import com.serenemobmodifier.util.HitboxParticleOutliner;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import org.slf4j.Logger;

@Mod(SereneMobModifier.MOD_ID)
public class SereneMobModifier {
    public static final String MOD_ID = "serenemobmodifier";
    public static final Logger LOGGER = LogUtils.getLogger();

    public SereneMobModifier(IEventBus modEventBus, ModContainer modContainer) {
        LOGGER.info("[SereneMobModifier] Initializing runtime entity value modifier.");

        modContainer.registerConfig(ModConfig.Type.COMMON, MobModifierConfig.SPEC);
        NeoForge.EVENT_BUS.register(EntitySpawnHandler.class);
        modEventBus.addListener(EntitySpawnHandler::onEntityAttributeModification);
        modEventBus.addListener(this::onConfigReloading);
        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onServerStopped);
    }

    private void onConfigReloading(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() == MobModifierConfig.SPEC) {
            MobModifierApplier.invalidateRuleCache();
            BossSpawnCapSavedData.invalidateRuleCache();
            var server = ServerLifecycleHooks.getCurrentServer();
            if (server != null) {
                server.execute(NetworkRegistration::syncRulesToAll);
            }
        }
    }

    private void onServerStopped(ServerStoppedEvent event) {
        SableBridge.clearCache();
        HitboxParticleOutliner.clear();
        BossSpawnCapSavedData.clearCache();
        MobModifierApplier.clearCaches();
        CerbonsApiBridge.clearCaches();
        SpineSegmentManager.clearCaches();
        EntitySpawnHandler.clearCaches();
        NetworkRegistration.clearCaches();
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        MobModifierCommand.register(event.getDispatcher());
    }
}
