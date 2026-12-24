package dev.copperbrew.fabric.mixin;

import org.spongepowered.asm.mixin.extensibility.IMixinConfig;
import org.spongepowered.asm.mixin.extensibility.IMixinErrorHandler;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/**
 * A mod's patch that cannot be prepared (it patches a class this Minecraft no longer has) is left
 * out with a line in the log, and the rest of the mod runs. Java's Minecraft stops there, so a mod
 * made for a near version may run here where it would not on Java. A patch that fails while it is
 * applied still stops, as it may have changed half the class by then.
 */
public final class SkipMissingTargets implements IMixinErrorHandler {
    @Override
    public ErrorAction onPrepareError(IMixinConfig config, Throwable error, IMixinInfo mixin, ErrorAction action) {
        System.out.println("skipped patch " + mixin.getName() + " of " + config.getName() + ": " + error.getMessage());
        return ErrorAction.NONE;
    }

    @Override
    public ErrorAction onApplyError(String target, Throwable error, IMixinInfo mixin, ErrorAction action) {
        return action;
    }
}
