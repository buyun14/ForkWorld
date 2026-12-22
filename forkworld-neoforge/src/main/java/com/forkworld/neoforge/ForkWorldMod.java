package com.forkworld.neoforge;

import com.forkworld.neoforge.backup.OnlineBackupCoordinator;
import com.forkworld.neoforge.command.ForkWorldCommand;
import com.forkworld.neoforge.config.ForkWorldConfig;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/**
 * ForkWorld NeoForge 26.3 entrypoint.
 */
@Mod(ForkWorldMod.MOD_ID)
public final class ForkWorldMod {
    public static final String MOD_ID = "forkworld";

    private final OnlineBackupCoordinator coordinator = new OnlineBackupCoordinator();

    public ForkWorldMod(ModContainer container) {
        container.registerConfig(ModConfig.Type.LOCAL, ForkWorldConfig.SPEC);

        NeoForge.EVENT_BUS.addListener(this::onRegisterCommands);
        NeoForge.EVENT_BUS.addListener(this::onServerStarting);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);
        NeoForge.EVENT_BUS.addListener(this::onServerTickPost);
        NeoForge.EVENT_BUS.addListener(this::onPlayerLoggedOut);
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        ForkWorldCommand.register(event.getDispatcher(), coordinator);
    }

    private void onServerStarting(ServerStartingEvent event) {
        coordinator.start(event.getServer());
    }

    private void onServerStopping(ServerStoppingEvent event) {
        coordinator.stop();
    }

    private void onServerTickPost(ServerTickEvent.Post event) {
        coordinator.onServerTick(event.getServer());
    }

    private void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity().level().getServer() != null) {
            coordinator.onPlayerLoggedOut(event.getEntity().level().getServer());
        }
    }
}
