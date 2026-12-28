package fwsolar;
import net.minecraft.world.level.chunk.*;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.*;
import com.ishland.c2me.rewrites.chunksystem.common.ChunkLoadingContext;
import io.reactivex.rxjava3.core.Completable;
@Mixin(targets="com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk",remap=false)
abstract class Probe {
 @Unique private static int solar$seen;
 @Inject(method="asyncSave",at=@At("HEAD"),cancellable=true)
 private void solar$test(ChunkLoadingContext ctx,ChunkAccess ch,CallbackInfoReturnable<Completable> cb) {
   if (!(ch instanceof ProtoChunk) || ch instanceof ImposterProtoChunk) return;
   var access=(MapAccess)(Object)ctx.tacs();
   var world=access.solar$getLevel();
   if (!world.dimension().identifier().toString().equals("unbound:solar_system")) return;
   if (!world.getServer().isSameThread()) throw new IllegalStateException("wrong thread");
   boolean saved=access.solar$save(ch);
   if ((++solar$seen % 500)==1) System.out.println("FWTEST proto="+solar$seen+" saved="+saved);
   cb.setReturnValue(Completable.complete());
 }
}
