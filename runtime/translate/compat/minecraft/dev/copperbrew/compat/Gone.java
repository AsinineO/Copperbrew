package dev.copperbrew.compat;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.codec.RegistryCodecs;
import net.minecraft.core.registries.codec.RegistryFileCodec;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.codec.StreamDecoder;
import net.minecraft.network.codec.StreamEncoder;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Prediction;
import net.minecraft.util.context.ContextKey;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.InteractionHand;
import net.minecraft.ChatFormatting;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.StandingAndWallBlockItem;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.BonemealSource;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.grower.TreeGrower;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.TeamColor;
import net.minecraft.world.scores.PlayerTeam;
import org.joml.Quaternionfc;

/**
 * What Minecraft 26.1 had and 26.3 does not, for mods made for it. The translator finds a method
 * here by name and types (see its {@code Shims}): a method's object comes first, {@code Owner_static_x}
 * is a static one, {@code new_Owner} a constructor, {@code get_x}/{@code set_x} a field,
 * {@code byName_Owner} any constant of a holder, {@code default_Type} what a new parameter is given.
 */
public final class Gone {
    private Gone() {
    }

    // --- item models ---

    /** The list an item model of a mod adds its faces to: 26.3's layer is given all at once, so again with each. */
    public static List<net.minecraft.client.resources.model.geometry.BakedQuad> prepareQuadList(
            net.minecraft.client.renderer.item.ItemStackRenderState.LayerRenderState layer) {
        return new java.util.AbstractList<>() {
            private final List<net.minecraft.client.resources.model.geometry.BakedQuad> quads = new java.util.ArrayList<>();

            @Override
            public void add(int at, net.minecraft.client.resources.model.geometry.BakedQuad quad) {
                quads.add(at, quad);
                give();
            }

            @Override
            public boolean addAll(java.util.Collection<? extends net.minecraft.client.resources.model.geometry.BakedQuad> more) {
                boolean changed = quads.addAll(more);
                give();
                return changed;
            }

            @Override
            public net.minecraft.client.resources.model.geometry.BakedQuad get(int at) {
                return quads.get(at);
            }

            @Override
            public int size() {
                return quads.size();
            }

            private void give() {
                layer.setQuads(net.minecraft.client.resources.model.geometry.ItemQuads.split(List.copyOf(quads)));
            }
        };
    }

    public static net.minecraft.client.gui.components.ChatComponent getChat(net.minecraft.client.gui.Gui gui) {
        return gui.hud.getChat();
    }

    public static BlockPos new_BlockPos(net.minecraft.core.Vec3i at) {
        return new BlockPos(at.getX(), at.getY(), at.getZ());
    }

    /** Its two names come from the entity now, or are one. */
    public static net.minecraft.commands.CommandSourceStack new_CommandSourceStack(net.minecraft.commands.CommandSource source,
            net.minecraft.world.phys.Vec3 at, net.minecraft.world.phys.Vec2 turn, net.minecraft.server.level.ServerLevel level,
            net.minecraft.server.permissions.PermissionSet may, String name, net.minecraft.network.chat.Component shown,
            net.minecraft.server.MinecraftServer server, net.minecraft.world.entity.Entity entity) {
        return entity != null ? new net.minecraft.commands.CommandSourceStack(source, at, turn, level, may, server, entity)
                : new net.minecraft.commands.CommandSourceStack(source, at, turn, level, may, shown, server);
    }

    // --- fuel ---

    public static FuelValues fuelValues(net.minecraft.world.level.Level level) {
        return new FuelValues(level);
    }

    public static int getBurnTime(net.minecraft.world.item.ItemStack stack, net.minecraft.world.item.crafting.RecipeType<?> kind, FuelValues fuels) {
        return fuels.burnDuration(stack);
    }

    public static net.minecraft.world.item.ItemStackTemplate getCraftingRemainder(net.minecraft.world.item.ItemStack stack) {
        return stack.getItem().getCraftingRemainder();
    }

    // --- an entity's movement between ticks ---

    public static net.minecraft.world.entity.InterpolationHandler new_InterpolationHandler(net.minecraft.world.entity.Entity entity) {
        return net.minecraft.world.entity.LinearInterpolationHandler.create(entity);
    }

    public static net.minecraft.world.entity.InterpolationHandler new_InterpolationHandler(net.minecraft.world.entity.Entity entity, int steps) {
        return net.minecraft.world.entity.LinearInterpolationHandler.create(entity, steps);
    }

    public static net.minecraft.world.entity.InterpolationHandler new_InterpolationHandler(net.minecraft.world.entity.Entity entity,
            java.util.function.Consumer<net.minecraft.world.entity.InterpolationHandler> started) {
        return net.minecraft.world.entity.LinearInterpolationHandler.create(entity);
    }

    public static net.minecraft.world.entity.InterpolationHandler new_InterpolationHandler(net.minecraft.world.entity.Entity entity, int steps,
            java.util.function.Consumer<net.minecraft.world.entity.InterpolationHandler> started) {
        return net.minecraft.world.entity.LinearInterpolationHandler.create(entity, steps);
    }

    public static net.minecraft.world.phys.Vec3 position(net.minecraft.world.entity.InterpolationHandler moving) {
        return moving.target().position();
    }

    public static float yRot(net.minecraft.world.entity.InterpolationHandler moving) {
        return moving.target().yRot();
    }

    public static float xRot(net.minecraft.world.entity.InterpolationHandler moving) {
        return moving.target().xRot();
    }

    public static void interpolateTo(net.minecraft.world.entity.InterpolationHandler moving, net.minecraft.world.phys.Vec3 to, float yRot, float xRot) {
        moving.interpolateTo(net.minecraft.world.entity.PositionPath.of(to), yRot, xRot, true);
    }

    public static void setInterpolationLength(net.minecraft.world.entity.InterpolationHandler moving, int steps) {
        if (moving instanceof net.minecraft.world.entity.LinearInterpolationHandler linear) {
            linear.setInterpolationLength(steps);
        }
    }

    // --- resources ---

    public static Map<Identifier, net.minecraft.server.packs.resources.Resource> listResources(net.minecraft.server.packs.resources.ResourceManager from,
            String folder, java.util.function.Predicate<Identifier> wanted) {
        return from.listResources(folder, wanted::test);
    }

    public static Map<Identifier, List<net.minecraft.server.packs.resources.Resource>> listResourceStacks(
            net.minecraft.server.packs.resources.ResourceManager from, String folder, java.util.function.Predicate<Identifier> wanted) {
        return from.listResourceStacks(folder, wanted::test);
    }

    // --- parameters that are new ---

    public static Prediction default_Prediction() {
        return Prediction.SERVER_ONLY;
    }

    public static BonemealSource default_BonemealSource() {
        return BonemealSource.INTERACTION;
    }

    // --- constants, now in collections by colour or weathering ---

    public static Block byName_Blocks(String name) {
        return BuiltInRegistries.BLOCK.getValue(Identifier.withDefaultNamespace(name));
    }

    public static Item byName_Items(String name) {
        return BuiltInRegistries.ITEM.getValue(Identifier.withDefaultNamespace(name));
    }

    public static TagKey<Block> byName_BlockTags(String name) {
        return TagKey.create(Registries.BLOCK, tag(name));
    }

    public static TagKey<Item> byName_ItemTags(String name) {
        return TagKey.create(Registries.ITEM, tag(name));
    }

    /** Ore tags went to the loaders' common ones. */
    private static Identifier tag(String name) {
        return name.endsWith("_ores") ? Identifier.fromNamespaceAndPath("c", "ores/" + name.substring(0, name.length() - 5))
                : Identifier.withDefaultNamespace(name);
    }

    public static PushReaction get_PushReaction_static_NORMAL() {
        return PushReaction.PUSH_PULL;
    }

    public static PushReaction get_PushReaction_static_DESTROY() {
        return PushReaction.POPPED;
    }

    public static PushReaction get_PushReaction_static_BLOCK() {
        return PushReaction.IMMOVEABLE;
    }

    public static PushReaction get_PushReaction_static_IGNORE() {
        return PushReaction.IGNORE_ENTITY;
    }

    public static PushReaction get_PushReaction_static_PUSH_ONLY() {
        return PushReaction.PUSH;
    }

    public static ResourceKey<?> get_Registries_static_CONFIGURED_FEATURE() {
        return Registries.FEATURE;
    }

    // --- features: what was registered as a feature is its type now ---

    public static ResourceKey<?> instead_Registries_static_FEATURE() {
        return Registries.FEATURE_TYPE;
    }

    public static net.minecraft.core.Registry<?> get_BuiltInRegistries_static_FEATURE() {
        return BuiltInRegistries.FEATURE_TYPE;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Feature new_Feature(Feature feature, FeatureConfiguration config) {
        return new OldFeature.Configured((OldFeature<?>) feature, config);
    }

    public static OldType.Processor byName_Processor(String name) {
        return new OldType.Known(BuiltInRegistries.STRUCTURE_PROCESSOR.getValue(Identifier.withDefaultNamespace(name)));
    }

    public static OldType.Modifier byName_Modifier(String name) {
        return new OldType.Known(BuiltInRegistries.PLACEMENT_MODIFIER_TYPE.getValue(Identifier.withDefaultNamespace(name)));
    }

    public static OldType.Placement byName_Placement(String name) {
        return new OldType.Known(BuiltInRegistries.STRUCTURE_PLACEMENT.getValue(Identifier.withDefaultNamespace(name)));
    }

    public static OldType.StateProvider byName_StateProvider(String name) {
        return new OldType.Known(BuiltInRegistries.BLOCK_STATE_PROVIDER_TYPE.getValue(Identifier.withDefaultNamespace(name)));
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static OldType.Processor Processor_static_register(String name, MapCodec<?> codec) {
        OldType.Known type = new OldType.Known(codec);
        net.minecraft.core.Registry.register((net.minecraft.core.Registry) BuiltInRegistries.STRUCTURE_PROCESSOR, name, type);
        return type;
    }

    public static OldType.StateProvider new_StateProvider(MapCodec<?> codec) {
        return new OldType.Known(codec);
    }

    public static java.util.function.Predicate<net.minecraft.world.level.block.state.BlockState> Feature_static_isReplaceable(TagKey<Block> not) {
        return state -> !state.is(not);
    }

    public static boolean Feature_static_checkNeighbors(Function<BlockPos, net.minecraft.world.level.block.state.BlockState> at, BlockPos pos,
            java.util.function.Predicate<net.minecraft.world.level.block.state.BlockState> wanted) {
        for (Direction direction : Direction.values()) {
            if (wanted.test(at.apply(pos.relative(direction)))) {
                return true;
            }
        }
        return false;
    }

    public static boolean Feature_static_isAdjacentToAir(Function<BlockPos, net.minecraft.world.level.block.state.BlockState> at, BlockPos pos) {
        return Feature_static_checkNeighbors(at, pos, BlockBehaviour.BlockStateBase::isAir);
    }

    // --- blocks and items ---

    public static StandingAndWallBlockItem new_StandingAndWallBlockItem(Block standing, Block wall, Item.Properties properties) {
        return new StandingAndWallBlockItem(standing, wall, Direction.DOWN, properties);
    }

    /** Blocks lost their codecs: one that cannot be read, for code that only hands it on. */
    public static <B extends Block> MapCodec<B> Block_static_simpleCodec(Function<BlockBehaviour.Properties, B> made) {
        return MapCodec.unit(() -> made.apply(BlockBehaviour.Properties.of()));
    }

    public static <B extends Block> RecordCodecBuilder<B, BlockBehaviour.Properties> Block_static_propertiesCodec() {
        return RecordCodecBuilder.point(BlockBehaviour.Properties.of());
    }

    public static TreeGrower new_TreeGrower(String name, Optional<ResourceKey<Feature>> mega, Optional<ResourceKey<Feature>> tree,
            Optional<ResourceKey<Feature>> flowers) {
        return new TreeGrower(name, list(tree), list(mega), list(flowers), tree.or(() -> mega).orElse(null));
    }

    private static <T> WeightedList<T> list(Optional<T> one) {
        return one.map(WeightedList::of).orElseGet(WeightedList::of);
    }

    // --- places ---

    public static Vec3 getCenter(BlockPos pos) {
        return Vec3.atCenterOf(pos);
    }

    public static Vec3 getBottomCenter(BlockPos pos) {
        return Vec3.atBottomCenterOf(pos);
    }

    // --- entities ---

    public static boolean get_hurtMarked(Entity entity) {
        return entity.syncVelocity;
    }

    public static void set_hurtMarked(Entity entity, boolean marked) {
        entity.syncVelocity = marked;
    }

    public static void knockback(LivingEntity entity, double strength, double x, double z) {
        entity.knockback(strength, x, z, entity.damageSources().generic(), 0);
    }

    public static void swing(LivingEntity entity, InteractionHand hand) {
        entity.swing(hand, SwingAnimation.DEFAULT, false);
    }

    public static void swing(LivingEntity entity, InteractionHand hand, boolean tellSelf) {
        entity.swing(hand, SwingAnimation.DEFAULT, tellSelf);
    }

    public static float getAttackAnim(LivingEntity entity, float partial) {
        return entity.getSwingAnimation(partial);
    }

    public static boolean get_swinging(LivingEntity entity) {
        return entity.isSwinging();
    }

    public static void set_swinging(LivingEntity entity, boolean swinging) {
        // The swing is the entity's own state now.
    }

    public static InteractionHand get_swingingArm(LivingEntity entity) {
        var swing = entity.getCurrentSwing();
        return swing == null ? InteractionHand.MAIN_HAND : swing.hand();
    }

    public static void set_swingingArm(LivingEntity entity, InteractionHand hand) {
        // As above.
    }

    public static int get_swingTime(LivingEntity entity) {
        var swing = entity.getCurrentSwing();
        return swing == null ? 0 : (int) (entity.getSwingAnimation(1) * swing.durationTicks());
    }

    public static void set_swingTime(LivingEntity entity, int time) {
        // As above.
    }

    public static float get_attackAnim(LivingEntity entity) {
        return entity.getSwingAnimation(1);
    }

    public static void set_attackAnim(LivingEntity entity, float at) {
        // As above.
    }

    public static float get_oAttackAnim(LivingEntity entity) {
        return entity.getSwingAnimation(0);
    }

    public static void set_oAttackAnim(LivingEntity entity, float at) {
        // As above.
    }

    public static boolean randomTeleport(LivingEntity entity, double x, double y, double z, boolean particles) {
        return entity.randomTeleport(x, y, z, particles, state -> false);
    }

    public static Optional<EntityType<?>> EntityType_static_byString(String id) {
        return Optional.ofNullable(Identifier.tryParse(id)).flatMap(BuiltInRegistries.ENTITY_TYPE::getOptional);
    }

    // --- messages ---

    public static <T> void writeCollection(FriendlyByteBuf out, Collection<T> values, StreamEncoder<? super FriendlyByteBuf, T> each) {
        out.writeVarInt(values.size());
        for (T value : values) {
            each.encode(out, value);
        }
    }

    public static <T> List<T> readList(FriendlyByteBuf in, StreamDecoder<? super FriendlyByteBuf, T> each) {
        int size = in.readVarInt();
        List<T> values = new ArrayList<>(Math.min(size, 65536));
        for (int i = 0; i < size; i++) {
            values.add(each.decode(in));
        }
        return values;
    }

    public static <T, C extends Collection<T>> C readCollection(FriendlyByteBuf in, java.util.function.IntFunction<C> made,
            StreamDecoder<? super FriendlyByteBuf, T> each) {
        int size = in.readVarInt();
        C values = made.apply(Math.min(size, 65536));
        for (int i = 0; i < size; i++) {
            values.add(each.decode(in));
        }
        return values;
    }

    public static <K, V> void writeMap(FriendlyByteBuf out, Map<K, V> map, StreamEncoder<? super FriendlyByteBuf, K> key,
            StreamEncoder<? super FriendlyByteBuf, V> value) {
        out.writeVarInt(map.size());
        map.forEach((k, v) -> {
            key.encode(out, k);
            value.encode(out, v);
        });
    }

    public static <K, V> Map<K, V> readMap(FriendlyByteBuf in, StreamDecoder<? super FriendlyByteBuf, K> key,
            StreamDecoder<? super FriendlyByteBuf, V> value) {
        return readMap(in, HashMap::new, key, value);
    }

    public static <K, V, M extends Map<K, V>> M readMap(FriendlyByteBuf in, java.util.function.IntFunction<M> made,
            StreamDecoder<? super FriendlyByteBuf, K> key, StreamDecoder<? super FriendlyByteBuf, V> value) {
        int size = in.readVarInt();
        M map = made.apply(Math.min(size, 65536));
        for (int i = 0; i < size; i++) {
            map.put(key.decode(in), value.decode(in));
        }
        return map;
    }

    // --- the client ---

    public static void setScreen(Minecraft minecraft, Screen screen) {
        minecraft.gui.setScreen(screen);
    }

    public static Screen get_screen(Minecraft minecraft) {
        return minecraft.gui.screen();
    }

    public static boolean get_hideGui(Options options) {
        return Minecraft.getInstance().gui.hud.isHidden();
    }

    public static void mulPose(PoseStack pose, Quaternionfc rotation) {
        pose.rotate(rotation);
    }

    /** Horizon's own renderer draws: a mod's pipeline is only described here, never compiled. */
    public static RenderPipeline.Builder withUniform(RenderPipeline.Builder pipeline, String name, UniformType type) {
        return pipeline;
    }

    public static RenderPipeline.Builder withSampler(RenderPipeline.Builder pipeline, String name) {
        return pipeline;
    }

    public static RenderPipeline.Builder withVertexFormat(RenderPipeline.Builder pipeline, VertexFormat format, PrimitiveTopology mode) {
        return pipeline.withVertexBinding(0, format).withPrimitiveTopology(mode);
    }

    public static RenderPipeline.Snippet get_RenderPipelines_static_MATRICES_PROJECTION_SNIPPET() {
        return RenderPipeline.builder().buildSnippet();
    }

    public static RenderPipeline.Snippet get_RenderPipelines_static_FOG_SNIPPET() {
        return RenderPipeline.builder().buildSnippet();
    }

    public static VertexFormat get_DefaultVertexFormat_static_EMPTY() {
        return DefaultVertexFormat.POSITION;
    }

    public static InputConstants.Type get_Type_static_KEYSYM() {
        return InputConstants.Type.KEYBOARD;
    }

    public static boolean InputConstants_static_isKeyDown(Window window, int key) {
        return InputConstants.isKeyDown(OldKeys.now(key));
    }

    public static RenderType RenderTypes_static_armorTranslucent(Identifier texture) {
        return RenderTypes.entityTranslucent(texture);
    }

    public static RenderType Sheets_static_translucentBlockSheet() {
        return Sheets.translucentBlockItemSheet();
    }

    public static RenderType Sheets_static_cutoutBlockSheet() {
        return Sheets.cutoutBlockItemSheet();
    }

    public static <S> void submitModel(OrderedSubmitNodeCollector to, Model<? super S> model, S state, PoseStack pose, RenderType type,
            int light, int overlay, int tint, TextureAtlasSprite sprite, int outline, ModelFeatureRenderer.CrumblingOverlay cracks) {
        to.submitModel(model, state, pose, type, light, overlay, tint, sprite, outline);
        cracks(to, model, state, pose, type, light, overlay, tint, cracks);
    }

    public static <S> void submitModel(OrderedSubmitNodeCollector to, Model<? super S> model, S state, PoseStack pose, RenderType type,
            int light, int overlay, int outline, ModelFeatureRenderer.CrumblingOverlay cracks) {
        to.submitModel(model, state, pose, type, light, overlay, outline);
        cracks(to, model, state, pose, type, light, overlay, -1, cracks);
    }

    public static <S> void submitModel(OrderedSubmitNodeCollector to, Model<? super S> model, S state, PoseStack pose, Identifier texture,
            int light, int overlay, int outline, ModelFeatureRenderer.CrumblingOverlay cracks) {
        to.submitModel(model, state, pose, texture, light, overlay, outline);
    }

    private static <S> void cracks(OrderedSubmitNodeCollector to, Model<? super S> model, S state, PoseStack pose, RenderType type,
            int light, int overlay, int tint, ModelFeatureRenderer.CrumblingOverlay cracks) {
        if (cracks != null) {
            to.submitCrumblingOverlay(model, state, pose, type, light, overlay, tint, cracks);
        }
    }

    public static void submitModelPart(OrderedSubmitNodeCollector to, ModelPart part, PoseStack pose, RenderType type, int light, int overlay,
            TextureAtlasSprite sprite, int tint, ModelFeatureRenderer.CrumblingOverlay cracks) {
        to.submitModelPart(part, pose, type, light, overlay, sprite, tint);
    }

    public static void submitModelPart(OrderedSubmitNodeCollector to, ModelPart part, PoseStack pose, RenderType type, int light, int overlay,
            TextureAtlasSprite sprite, boolean sheeted, boolean foil) {
        to.submitModelPart(part, pose, type, light, overlay, sprite);
    }

    public static void submitModelPart(OrderedSubmitNodeCollector to, ModelPart part, PoseStack pose, RenderType type, int light, int overlay,
            TextureAtlasSprite sprite, boolean sheeted, boolean foil, int tint, ModelFeatureRenderer.CrumblingOverlay cracks, int outline) {
        to.submitModelPart(part, pose, type, light, overlay, sprite, tint, outline);
    }

    public static void submitNameTag(OrderedSubmitNodeCollector to, PoseStack pose, Vec3 at, int offset, Component name, boolean seeThrough,
            int light, double distance, CameraRenderState camera) {
        to.submitNameTag(pose, at, offset, name, seeThrough, light, camera);
    }

    // --- the rest ---

    @SuppressWarnings("deprecation")
    public static boolean blocksMotion(BlockBehaviour.BlockStateBase state) {
        return state.isSolid() && state.getBlock() != Blocks.COBWEB && state.getBlock() != Blocks.BAMBOO_SAPLING;
    }

    public static <T> T getOptionalParameter(LootContext context, ContextKey<T> key) {
        return context.getOptional(key);
    }

    public static Set<Map.Entry<DataComponentType<?>, Optional<?>>> entrySet(DataComponentPatch patch) {
        Set<Map.Entry<DataComponentType<?>, Optional<?>>> entries = new HashSet<>();
        var parts = patch.split();
        parts.added().forEach(added -> entries.add(Map.entry(added.type(), Optional.of(added.value()))));
        parts.removed().forEach(removed -> entries.add(Map.entry(removed, Optional.empty())));
        return entries;
    }

    // --- colours: ChatFormatting only says which code it is now ---

    public static String getName(ChatFormatting format) {
        return format.name().toLowerCase(java.util.Locale.ROOT);
    }

    public static String getSerializedName(ChatFormatting format) {
        return getName(format);
    }

    public static char getChar(ChatFormatting format) {
        return format.toString().charAt(1);
    }

    public static boolean isColor(ChatFormatting format) {
        return TextColor.fromLegacyFormat(format) != null;
    }

    public static boolean isFormat(ChatFormatting format) {
        return !isColor(format) && format != ChatFormatting.RESET;
    }

    public static Integer getColor(ChatFormatting format) {
        TextColor color = TextColor.fromLegacyFormat(format);
        return color == null ? null : color.getValue();
    }

    public static int getId(ChatFormatting format) {
        return isColor(format) ? format.ordinal() : -1;
    }

    public static ChatFormatting ChatFormatting_static_getById(int id) {
        return id < 0 ? ChatFormatting.RESET
                : java.util.Arrays.stream(ChatFormatting.values()).filter(f -> getId(f) == id).findFirst().orElse(null);
    }

    public static ChatFormatting ChatFormatting_static_getByName(String name) {
        String wanted = name == null ? null : name.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "");
        return java.util.Arrays.stream(ChatFormatting.values()).filter(f -> getName(f).replace("_", "").equals(wanted)).findFirst().orElse(null);
    }

    public static Collection<String> ChatFormatting_static_getNames(boolean colors, boolean formats) {
        return java.util.Arrays.stream(ChatFormatting.values()).filter(f -> (!isColor(f) || colors) && (!isFormat(f) || formats))
                .map(Gone::getName).toList();
    }

    private static Codec<ChatFormatting> named(java.util.function.Predicate<ChatFormatting> which) {
        return Codec.STRING.comapFlatMap(name -> java.util.Arrays.stream(ChatFormatting.values())
                .filter(f -> which.test(f) && getName(f).equals(name)).findFirst().map(DataResult::success)
                .orElseGet(() -> DataResult.error(() -> "Unknown element name:" + name)), Gone::getName);
    }

    public static Codec<ChatFormatting> get_ChatFormatting_static_CODEC() {
        return named(f -> true);
    }

    public static Codec<ChatFormatting> get_ChatFormatting_static_COLOR_CODEC() {
        return named(Gone::isColor);
    }

    public static ChatFormatting getColor(PlayerTeam team) {
        return team.getColor().map(c -> ChatFormatting.valueOf(c.name())).orElse(ChatFormatting.RESET);
    }

    public static void setColor(PlayerTeam team, ChatFormatting color) {
        team.setColor(isColor(color) ? Optional.of(TeamColor.valueOf(color.name())) : Optional.empty());
    }

    // --- signs ---

    private static SignTextSlot slot(boolean front) {
        return front ? SignTextSlot.FRONT : SignTextSlot.BACK;
    }

    public static SignText getText(SignBlockEntity sign, boolean front) {
        return sign.getText(slot(front));
    }

    public static SignText getFrontText(SignBlockEntity sign) {
        return sign.getText(SignTextSlot.FRONT);
    }

    public static SignText getBackText(SignBlockEntity sign) {
        return sign.getText(SignTextSlot.BACK);
    }

    public static boolean setText(SignBlockEntity sign, SignText text, boolean front) {
        boolean changed = !text.equals(sign.getText(slot(front)));
        sign.setText(text, slot(front));
        return changed;
    }

    public static boolean updateText(SignBlockEntity sign, UnaryOperator<SignText> change, boolean front) {
        return sign.updateText(change, slot(front));
    }

    public static boolean isFacingFrontText(SignBlockEntity sign, Player player) {
        return sign.getSlotPlayerIsFacing(player) == SignTextSlot.FRONT;
    }

    public static Component getMessage(SignText text, int line, boolean filtered) {
        return text.getMessages(filtered).get(line);
    }

    public static Component[] getMessages(SignText text, boolean filtered) {
        return text.getMessages(filtered).toArray(Component[]::new);
    }

    public static SignText setMessage(SignText text, int line, Component message) {
        return text.asMutable().setLine(line, message).asImmutable();
    }

    public static SignText setMessage(SignText text, int line, Component message, Component filtered) {
        return text.asMutable().setLine(line, message, filtered).asImmutable();
    }

    public static SignText setColor(SignText text, DyeColor color) {
        return text.withColor(color);
    }

    public static SignText setHasGlowingText(SignText text, boolean glows) {
        return text.withGlowingText(glows);
    }

    public static SignText new_SignText() {
        return SignText.EMPTY;
    }

    // --- one or two of a kind ---

    public static Optional<Entity> EntityType_static_create(ValueInput saved, Level level, EntitySpawnReason reason) {
        return EntityType.by(saved).flatMap(type -> EntityType.create(type, saved, level, reason));
    }

    public static Identifier get_TextureManager_static_INTENTIONAL_MISSING_TEXTURE() {
        return Identifier.withDefaultNamespace("");
    }

    public static Codec<DensityFunction> get_DensityFunction_static_HOLDER_HELPER_CODEC() {
        return DensityFunction.CODEC;
    }

    public static <E> Codec<net.minecraft.core.HolderSet<E>> RegistryCodecs_static_homogeneousList(ResourceKey<? extends net.minecraft.core.Registry<E>> registry) {
        return RegistryCodecs.holderSet(registry);
    }

    public static <E> Codec<net.minecraft.core.HolderSet<E>> RegistryCodecs_static_homogeneousList(ResourceKey<? extends net.minecraft.core.Registry<E>> registry, boolean inline) {
        return RegistryCodecs.holderSet(registry, inline);
    }

    public static <E> Codec<net.minecraft.core.HolderSet<E>> RegistryCodecs_static_homogeneousList(ResourceKey<? extends net.minecraft.core.Registry<E>> registry, Codec<E> element) {
        return RegistryCodecs.holderSet(registry, element);
    }

    public static <E> Codec<net.minecraft.core.HolderSet<E>> RegistryCodecs_static_homogeneousList(ResourceKey<? extends net.minecraft.core.Registry<E>> registry, Codec<E> element, boolean inline) {
        return RegistryCodecs.holderSet(registry, element, inline);
    }

    public static <E> Codec<net.minecraft.core.Holder<E>> RegistryFileCodec_static_create(ResourceKey<? extends net.minecraft.core.Registry<E>> registry, Codec<E> element) {
        return RegistryFileCodec.create(registry, element, true);
    }
}
