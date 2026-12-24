package dev.copperbrew.fabric;

import com.llamalad7.mixinextras.MixinExtrasBootstrap;
import dev.copperbrew.fabric.mixin.CopperbrewMixinService;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import net.fabricmc.api.EnvType;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.FabricUtil;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigSource;
import org.spongepowered.asm.mixin.transformer.Config;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;

/**
 * Starts Mixin with every mod's mixin configs, as Fabric Loader does before the game's first class
 * loads: Mixin and MixinExtras start, each mod's configs for this side are added and labelled with
 * the mod's id, and Mixin moves to its default phase, after which the game class loader passes
 * classes through Mixin's transformer.
 */
final class MixinStart {
    private MixinStart() {}

    /** Returns the number of mixin configs added. */
    static int start(GameClassLoader game, CopperbrewLoader loader) throws ReflectiveOperationException {
        System.setProperty("mixin.service", CopperbrewMixinService.class.getName());
        CopperbrewMixinService.connect(game, game::isLoaded, game::preMixin);
        MixinBootstrap.init();
        // MixinExtras registers itself with the active transformer, so that is made first.
        IMixinTransformer transformer = CopperbrewMixinService.transformer();
        MixinExtrasBootstrap.init();
        Mixins.registerErrorHandlerClass(dev.copperbrew.fabric.mixin.SkipMissingTargets.class.getName());
        boolean client = loader.getEnvironmentType() == EnvType.CLIENT;
        MixinEnvironment.getDefaultEnvironment()
                .setSide(client ? MixinEnvironment.Side.CLIENT : MixinEnvironment.Side.SERVER);

        Map<String, Mod> owners = new HashMap<>();
        for (Mod mod : loader.ordered()) {
            for (String config : mod.mixinConfigs(client ? "client" : "server")) {
                if (owners.putIfAbsent(config, mod) != null) {
                    continue;
                }
                Mixins.addConfiguration(config, new IMixinConfigSource() {
                    @Override
                    public String getId() {
                        return mod.getId();
                    }

                    @Override
                    public String getDescription() {
                        return mod.jar.toString();
                    }
                });
            }
        }
        for (Config config : Mixins.getConfigs()) {
            Mod mod = owners.get(config.getName());
            if (mod != null) {
                config.getConfig().decorate(FabricUtil.KEY_MOD_ID, mod.getId());
                // The mods in the corpus need Fabric Loader 0.19, which uses Mixin's latest
                // behaviour; older mods would need the level of the loader they were built for.
                config.getConfig().decorate(FabricUtil.KEY_COMPATIBILITY, FabricUtil.COMPATIBILITY_LATEST);
            }
        }
        Method gotoPhase = MixinEnvironment.class.getDeclaredMethod("gotoPhase", MixinEnvironment.Phase.class);
        gotoPhase.setAccessible(true);
        gotoPhase.invoke(null, MixinEnvironment.Phase.INIT);
        gotoPhase.invoke(null, MixinEnvironment.Phase.DEFAULT);
        game.useMixin(transformer);
        return owners.size();
    }
}
