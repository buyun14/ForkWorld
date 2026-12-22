package com.forkworld.neoforge.mixin;

import com.forkworld.neoforge.backup.DirtyRegionTracker;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.nio.file.Path;

/**
 * Tracks dirty chunk writes/clears at the unified RegionFile convergence point.
 * Verified against MC 26.3 + C2ME 0.4.2: C2MEStorageThread bypasses RegionFileStorage.write
 * and calls IRegionFile.invokeWriteChunk (RegionFile.write) and RegionFile.clear directly.
 */
@Mixin(RegionFile.class)
public abstract class RegionFileMixin {
    @Shadow
    @Final
    private Path path;

    @Inject(
            method = "write(Lnet/minecraft/world/level/ChunkPos;Ljava/nio/ByteBuffer;)V",
            at = @At("TAIL")
    )
    private void forkworld$onWrite(ChunkPos pos, ByteBuffer data, CallbackInfo ci) {
        DirtyRegionTracker.getInstance().markDirty(this.path, pos.x(), pos.z());
    }

    @Inject(
            method = "clear(Lnet/minecraft/world/level/ChunkPos;)V",
            at = @At("TAIL")
    )
    private void forkworld$onClear(ChunkPos pos, CallbackInfo ci) {
        DirtyRegionTracker.getInstance().markDirty(this.path, pos.x(), pos.z());
    }
}
