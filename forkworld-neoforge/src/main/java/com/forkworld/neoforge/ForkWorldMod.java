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
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.block.BreakBlockEvent;
import net.neoforged.bus.api.EventPriority;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;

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
        NeoForge.EVENT_BUS.addListener(this::guardLocate);
        NeoForge.EVENT_BUS.addListener(this::beforeWorldLoad);
        NeoForge.EVENT_BUS.addListener(this::afterWorldClose);
        NeoForge.EVENT_BUS.addListener(this::onServerStarting);
        NeoForge.EVENT_BUS.addListener(this::onServerStopping);
        NeoForge.EVENT_BUS.addListener(this::onServerTickPost);
        NeoForge.EVENT_BUS.addListener(this::onPlayerLoggedOut);
        NeoForge.EVENT_BUS.addListener(this::onPlayerLoggedIn);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, this::onPlace);
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, this::onBreak);
    }

    private void onPlace(BlockEvent.EntityPlaceEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer) || !(event.getLevel() instanceof ServerLevel level)) return;
        if (event instanceof BlockEvent.EntityMultiPlaceEvent multi) {
            for (var snapshot : multi.getReplacedBlockSnapshots()) coordinator.markBuild(level,snapshot.getPos(),true);
        } else coordinator.markBuild(level,event.getPos(),true);
    }

    private void onBreak(BreakBlockEvent event) {
        if (event.getPlayer() instanceof ServerPlayer && event.getLevel() instanceof ServerLevel level)
            coordinator.markBuild(level,event.getPos(),false);
    }

    private void onRegisterCommands(RegisterCommandsEvent event) {
        ForkWorldCommand.register(event.getDispatcher(), coordinator);
    }

    private void beforeWorldLoad(net.neoforged.neoforge.event.server.ServerAboutToStartEvent event) {
        try {
            var world = event.getServer().getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT);
            com.forkworld.core.anvil.RegionCleanup.recoverInterrupted(world);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot recover interrupted ForkWorld cleanup", e);
        }
    }

    private void afterWorldClose(net.neoforged.neoforge.event.server.ServerStoppedEvent event) {
        coordinator.afterStop();
    }

    private void guardLocate(net.neoforged.neoforge.event.CommandEvent event) {
        var parsed = event.getParseResults();
        var ctx = parsed.getContext().getLastChild();
        var nodes = ctx.getNodes();
        if (nodes.size() != 3 || !nodes.get(0).getNode().getName().equals("locate")
                || !nodes.get(1).getNode().getName().equals("structure")
                || !nodes.get(2).getRange().get(parsed.getReader().getString()).equals("unbound:io_loki_bell")
                || !ForkWorldConfig.GUARD_LOKI_LOCATE.get()) return;
        event.setCanceled(true);
        parsed.getContext().getSource().sendFailure(net.minecraft.network.chat.Component.literal(
                "[ForkWorld] 洛基之钟的同步定位可能导致服务器超时。请打开 Web 地图 → 木卫一 → 结构寻址。"));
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

    private void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity().level().getServer() != null) coordinator.onPlayerLoggedIn();
    }

    private void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity().level().getServer() != null) {
            coordinator.onPlayerLoggedOut(event.getEntity().getUUID());
        }
    }
}
