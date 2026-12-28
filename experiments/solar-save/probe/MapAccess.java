package fwsolar;
import net.minecraft.server.level.*;
import net.minecraft.world.level.chunk.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.*;
@Mixin(ChunkMap.class)
public interface MapAccess {
 @Accessor("level") ServerLevel solar$getLevel();
 @Invoker("save") boolean solar$save(ChunkAccess chunk);
}
