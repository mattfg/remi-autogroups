package autogroups.mixin;

import autogroups.AutoGroups;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// when emi re-bakes, we also need to re-generate
@Mixin(targets = "dev.emi.emi.registry.EmiStackList", remap = false)
public class EmiStackListMixin {
    @Inject(method = "bake", at = @At("TAIL"), remap = false)
    private static void autogroups$generate(CallbackInfo info) {
        AutoGroups.generate();
    }
}
