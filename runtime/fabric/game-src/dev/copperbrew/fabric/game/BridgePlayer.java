package dev.copperbrew.fabric.game;

import com.mojang.authlib.GameProfile;
import java.util.OptionalInt;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.phys.Vec3;

/**
 * A player of Horizon's, as the mods' code sees one: the {@code ServerPlayer} Minecraft would pass.
 * One per player, kept for the bridge's life so what mods attach to a player stays with it; what
 * Horizon knows of the player (position, sneaking, game mode) is set before each call. What the
 * mods do to the player (a message, a menu) is collected and sent back to Horizon with the answer.
 *
 * <p>Unlike the level and server, it is constructed, against them.
 */
public class BridgePlayer extends ServerPlayer {
    private Bridge bridge;
    private BridgeLevel bridgeLevel;
    private boolean sneaking;
    private boolean creative;
    private boolean spectator;
    private BlockPos blockPos;

    /**
     * Minecraft's own constructor runs, so the fields mods add to every player (Balm's saved data)
     * are set up as in Minecraft; it reads the stand-in server and level.
     */
    private BridgePlayer(Bridge bridge, BridgeServer server, BridgeLevel level, UUID uuid, String name) {
        super(server, level, new GameProfile(uuid, name), net.minecraft.server.level.ClientInformation.createDefault());
        this.bridge = bridge;
        this.bridgeLevel = level;
        this.blockPos = BlockPos.ZERO;
        try {
            this.connection = BridgeConnection.create(bridge, this);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    Bridge bridge() {
        return bridge;
    }

    static BridgePlayer create(Bridge bridge, BridgeServer server, BridgeLevel level, UUID uuid, String name) {
        return new BridgePlayer(bridge, server, level, uuid, name);
    }

    // --- the mods' data on the player, kept between sessions ---

    /**
     * What Horizon keeps of a player (its inventory, place, health...) is Horizon's; the rest of
     * the player's saved data is the mods' (Balm's and Fabric's data on players, NeoForge's
     * attachments, a mod's own fields): it is kept in {@code <world>/copperbrew/playerdata}, as
     * Minecraft keeps a player's file, and read back when the player comes again.
     */
    private static final java.util.Set<String> HORIZONS = java.util.Set.of(
            "Inventory", "EnderItems", "equipment", "Pos", "Motion", "Rotation", "Health", "foodLevel",
            "foodSaturationLevel", "foodExhaustionLevel", "foodTickTimer", "XpLevel", "XpP", "XpTotal",
            "XpSeed", "Score", "active_effects", "Dimension", "SelectedItemSlot", "playerGameType",
            "previousPlayerGameType", "abilities");

    private static java.nio.file.Path file(java.nio.file.Path folder, UUID uuid) {
        return folder.resolve("playerdata").resolve(uuid + ".dat");
    }

    /** Reads the player's saved data, if any; what Horizon keeps is left as Horizon says. */
    void loadData(java.nio.file.Path folder) {
        if (folder == null) {
            return;
        }
        java.nio.file.Path file = file(folder, getUUID());
        if (!java.nio.file.Files.exists(file)) {
            return;
        }
        try {
            var tag = net.minecraft.nbt.NbtIo.readCompressed(file, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
            HORIZONS.forEach(tag::remove);
            load(net.minecraft.world.level.storage.TagValueInput.create(net.minecraft.util.ProblemReporter.DISCARDING,
                    bridge.server().registryAccess(), tag));
        } catch (java.io.IOException | RuntimeException e) {
            bridge.problem("saved data of player " + getGameProfile().name() + " not read: " + e);
        }
    }

    /** Writes the player's saved data (the mods' part of it is what matters). */
    void saveData(java.nio.file.Path folder) throws java.io.IOException {
        if (folder == null) {
            return;
        }
        var out = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                net.minecraft.util.ProblemReporter.DISCARDING, bridge.server().registryAccess());
        saveWithoutId(out);
        var tag = out.buildResult();
        HORIZONS.forEach(tag::remove);
        if (tag.equals(saved)) {
            return; // unchanged since last written
        }
        java.nio.file.Path file = file(folder, getUUID());
        java.nio.file.Files.createDirectories(file.getParent());
        java.nio.file.Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        net.minecraft.nbt.NbtIo.writeCompressed(tag, temporary);
        java.nio.file.Files.move(temporary, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        saved = tag;
    }

    /** The data last written. */
    private net.minecraft.nbt.CompoundTag saved;

    /** What Horizon says of the player before a call. */
    void update(BridgeLevel level, Vec3 position, boolean sneaking, boolean creative, boolean spectator) {
        bridgeLevel = level;
        this.sneaking = sneaking;
        this.spectator = spectator;
        this.creative = creative;
        setPosRaw(position.x, position.y, position.z);
        // Its box follows (mobs' reach and searches test it), as Entity.setPos does.
        setBoundingBox(makeBoundingBox());
        blockPos = BlockPos.containing(position);
        getAbilities().instabuild = creative;
        getAbilities().mayfly = creative;
    }

    // --- the inventory, kept the same as Horizon's ---

    /** Each slot as last agreed with Horizon (SNBT as Java writes it, null for empty), by Inventory's numbers. */
    private final String[] known = new String[64];
    /** Each slot as Horizon last sent it, in Horizon's text. */
    private final String[] fromHorizon = new String[64];
    /** Whether Horizon's inventory has been received: before that nothing is reported back. */
    private boolean inventorySynced;

    /**
     * Horizon's inventory (every non-empty slot as {@code [slot, snbt]}): the Java player's slots
     * become the same, so mods' menus and code see the player's real items.
     */
    void applyInventory(com.google.gson.JsonArray slots) {
        var inventory = getInventory();
        String[] incoming = new String[known.length];
        for (var e : slots) {
            var pair = e.getAsJsonArray();
            int slot = pair.get(0).getAsInt();
            if (slot >= 0 && slot < incoming.length) {
                incoming[slot] = pair.get(1).getAsString();
            }
        }
        if (Boolean.getBoolean("copperbrew.debug.use")) {
            System.err.println("Copperbrew inventory: from Horizon " + slots);
        }
        for (int i = 0; i < Math.min(inventory.getContainerSize(), known.length); i++) {
            if (!inventorySynced || !java.util.Objects.equals(incoming[i], fromHorizon[i])) {
                inventory.setItem(i, decode(incoming[i]));
            }
            fromHorizon[i] = incoming[i];
            // Kept as Java writes it (Horizon's text quotes keys, Java's does not), so only a real
            // change by the mods is reported back.
            known[i] = encode(inventory.getItem(i));
        }
        inventorySynced = true;
    }

    /** The slots the mods changed since Horizon's inventory was last applied or reported: {@code [slot, snbt or null]}. */
    com.google.gson.JsonArray inventoryChanges() {
        com.google.gson.JsonArray changes = new com.google.gson.JsonArray();
        if (!inventorySynced) {
            return changes;
        }
        var inventory = getInventory();
        for (int i = 0; i < Math.min(inventory.getContainerSize(), known.length); i++) {
            String now = encode(inventory.getItem(i));
            if (!java.util.Objects.equals(now, known[i])) {
                com.google.gson.JsonArray change = new com.google.gson.JsonArray();
                change.add(i);
                if (now == null) {
                    change.add(com.google.gson.JsonNull.INSTANCE);
                } else {
                    change.add(now);
                }
                changes.add(change);
                if (Boolean.getBoolean("copperbrew.debug.use")) {
                    System.err.println("Copperbrew inventory: slot " + i + " was " + known[i] + ", now " + now);
                }
                known[i] = now;
            }
        }
        return changes;
    }

    private static net.minecraft.resources.RegistryOps<net.minecraft.nbt.Tag> ops() {
        return BridgeServer.current().registryAccess().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE);
    }

    /** Where a placeholder keeps the item it stands for. */
    private static final String FOREIGN = "copperbrew_foreign_item";

    static String encode(net.minecraft.world.item.ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        var foreign = foreign(stack);
        if (foreign != null) {
            // The count is the placeholder's: the menu may have split or merged it.
            foreign.putInt("count", stack.getCount());
            return foreign.toString();
        }
        return net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops(), stack).result().map(Object::toString).orElse(null);
    }

    /** The item a placeholder stands for (its SNBT as a tag), or null for any other stack. */
    static net.minecraft.nbt.CompoundTag foreign(net.minecraft.world.item.ItemStack stack) {
        var data = stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
        if (data == null) {
            return null;
        }
        String snbt = data.copyTag().getStringOr(FOREIGN, null);
        if (snbt == null) {
            return null;
        }
        try {
            return net.minecraft.nbt.TagParser.parseCompoundFully(snbt);
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            return null;
        }
    }

    /** The id of the item a placeholder stands for, else the stack's own id. */
    static String shownId(net.minecraft.world.item.ItemStack stack) {
        var foreign = foreign(stack);
        if (foreign != null && foreign.getString("id").isPresent()) {
            return foreign.getString("id").get();
        }
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
    }

    static net.minecraft.world.item.ItemStack decode(String snbt) {
        if (snbt == null) {
            return net.minecraft.world.item.ItemStack.EMPTY;
        }
        try {
            var stack = net.minecraft.world.item.ItemStack.CODEC.parse(ops(), net.minecraft.nbt.TagParser.parseCompoundFully(snbt)).result();
            if (stack.isPresent() && !stack.get().isEmpty()) { // 1.16 reads an item it does not know as air
                return stack.get();
            }
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            // Below: kept as a placeholder.
        }
        // An item this process's mods do not have (another loader's mods' item): a placeholder
        // the mods' code sees as an occupied slot, carrying the item, which goes back to Horizon
        // as it came.
        var placeholder = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BARRIER);
        try {
            placeholder.setCount(Math.max(1, Math.min(64, net.minecraft.nbt.TagParser.parseCompoundFully(snbt).getIntOr("count", 1))));
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            // One.
        }
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putString(FOREIGN, snbt);
        placeholder.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(tag));
        // Named as the item it stands for, wherever a screen shows its name (the language files
        // have the other loader's mods' names too).
        placeholder.set(net.minecraft.core.component.DataComponents.ITEM_NAME, foreignName(shownId(placeholder)));
        return placeholder;
    }

    /** The name of another loader's mods' item, by its id: its translation, else the id. */
    static net.minecraft.network.chat.Component foreignName(String id) {
        var key = net.minecraft.resources.Identifier.tryParse(id);
        String translation = id;
        if (key != null) {
            String suffix = key.getNamespace() + "." + key.getPath().replace('/', '.');
            var language = net.minecraft.locale.Language.getInstance();
            translation = language.has("item." + suffix) || !language.has("block." + suffix) ? "item." + suffix : "block." + suffix;
        }
        return net.minecraft.network.chat.Component.translatableWithFallback(translation, id);
    }

    @Override
    public ServerLevel level() {
        return bridgeLevel != null ? bridgeLevel : super.level();
    }

    @Override
    public boolean isShiftKeyDown() {
        return sneaking;
    }

    @Override
    public boolean isCreative() {
        return creative;
    }

    @Override
    public boolean isSpectator() {
        return spectator;
    }

    @Override
    public BlockPos blockPosition() {
        return blockPos != null ? blockPos : BlockPos.ZERO;
    }

    @Override
    public Component getName() {
        return Component.literal(getGameProfile().name());
    }

    @Override
    public Component getDisplayName() {
        return getName();
    }

    @Override
    public void sendOverlayMessage(Component message) {
        bridge.tell(this, "overlay", message);
    }

    @Override
    public void sendSystemMessage(Component message) {
        bridge.tell(this, "chat", message);
    }

    @Override
    public void sendSystemMessage(Component message, boolean overlay) {
        bridge.tell(this, overlay ? "overlay" : "chat", message);
    }

    /** Health and food as last agreed with Horizon: a difference after a call is the mods' doing. */
    private float agreedHealth = Float.NaN;
    private int agreedFood = -1;

    /** Horizon's facing, health, food and effects for the player, before a call. */
    void body(com.google.gson.JsonObject o) {
        if (o.get("look") instanceof com.google.gson.JsonArray look) {
            setYRot(look.get(0).getAsFloat());
            setXRot(look.get(1).getAsFloat());
            setYHeadRot(getYRot());
        }
        if (o.get("max_health") instanceof com.google.gson.JsonPrimitive most) {
            getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.MAX_HEALTH).setBaseValue(most.getAsDouble());
        }
        if (o.get("health") instanceof com.google.gson.JsonPrimitive health) {
            setHealth(health.getAsFloat());
            agreedHealth = getHealth();
        }
        if (o.get("food") instanceof com.google.gson.JsonArray food) {
            getFoodData().setFoodLevel(agreedFood = food.get(0).getAsInt());
            getFoodData().setSaturation(food.get(1).getAsFloat());
        }
        if (o.get("effects") instanceof com.google.gson.JsonArray effects) {
            var active = getActiveEffectsMap();
            active.clear();
            for (var e : effects) {
                var a = e.getAsJsonArray();
                net.minecraft.core.registries.BuiltInRegistries.MOB_EFFECT.get(net.minecraft.resources.Identifier.parse(a.get(0).getAsString()))
                        .ifPresent(effect -> active.put(effect, new net.minecraft.world.effect.MobEffectInstance(effect, a.get(1).getAsInt(),
                                a.get(2).getAsInt(), a.get(3).getAsBoolean(), a.get(4).getAsBoolean(), a.get(5).getAsBoolean())));
            }
        }
    }

    /** The held item is in use with {@code left} ticks to go, as Horizon counts them. */
    void using(int left) {
        if (!isUsingItem()) {
            startUsingItem(getUsedItemHand());
        }
        useItem = getItemInHand(getUsedItemHand());
        useItemRemaining = left;
    }

    /** After an item's action: a push its code gave the player (a leap, a launch) goes to Horizon's. */
    void reportMotion(Vec3 before) {
        Vec3 now = getDeltaMovement();
        if (!now.equals(before)) {
            bridge.toPlayer(this, "motion", o -> {
                var to = new com.google.gson.JsonArray();
                to.add(now.x);
                to.add(now.y);
                to.add(now.z);
                o.add("to", to);
            });
        }
    }

    /** After a call: health and food the mods' code changed go to Horizon's player. */
    void reportVitals() {
        boolean healed = !Float.isNaN(agreedHealth) && getHealth() != agreedHealth;
        boolean fed = agreedFood >= 0 && getFoodData().getFoodLevel() != agreedFood;
        if (healed || fed) {
            bridge.toPlayer(this, "vitals", o -> {
                if (healed) o.addProperty("health", agreedHealth = getHealth());
                if (fed) o.addProperty("food", agreedFood = getFoodData().getFoodLevel());
            });
        }
    }

    /** An effect the mods' code gives the player: Horizon gives it, by its own rules. */
    @Override
    public boolean addEffect(net.minecraft.world.effect.MobEffectInstance effect, Entity source) {
        bridge.toPlayer(this, "effect", o -> {
            o.addProperty("id", effect.getEffect().unwrapKey().orElseThrow().identifier().toString());
            o.addProperty("duration", effect.getDuration());
            o.addProperty("amplifier", effect.getAmplifier());
            o.addProperty("ambient", effect.isAmbient());
            o.addProperty("visible", effect.isVisible());
            o.addProperty("icon", effect.showIcon());
        });
        getActiveEffectsMap().put(effect.getEffect(), new net.minecraft.world.effect.MobEffectInstance(effect));
        return true;
    }

    @Override
    public boolean removeEffect(net.minecraft.core.Holder<net.minecraft.world.effect.MobEffect> effect) {
        if (getActiveEffectsMap().remove(effect) == null) {
            return false;
        }
        bridge.toPlayer(this, "effect", o -> {
            o.addProperty("id", effect.unwrapKey().orElseThrow().identifier().toString());
            o.addProperty("gone", true);
        });
        return true;
    }

    /** Horizon's experience for the player, before a call. */
    void experience(int level, float progress, int total) {
        experienceLevel = level;
        experienceProgress = progress;
        totalExperience = total;
    }

    /**
     * A mod's creature (or the mods' code) hurts the player: Horizon hurts its player, by the
     * damage type and the attacker's body, and the player's armour and effects work as they do.
     */
    @Override
    public boolean hurtServer(ServerLevel level, net.minecraft.world.damagesource.DamageSource source, float amount) {
        var key = source.typeHolder().unwrapKey();
        Entity attacker = source.getEntity();
        if (Boolean.getBoolean("copperbrew.debug.creatures")) {
            bridge.problem("debug player hurt by " + attacker + " for " + amount);
        }
        bridge.toPlayer(this, "hurt", o -> {
            o.addProperty("type", key.map(k -> k.identifier().toString()).orElse("minecraft:generic"));
            o.addProperty("amount", amount);
            if (attacker != null) {
                o.addProperty("attacker", attacker.getUUID().toString());
            }
        });
        return true;
    }

    @Override
    public void giveExperienceLevels(int levels) {
        super.giveExperienceLevels(levels);
        if (levels != 0) bridge.toPlayer(this, "xp", o -> o.addProperty("levels", levels));
    }

    @Override
    public void giveExperiencePoints(int points) {
        super.giveExperiencePoints(points);
        if (points != 0) bridge.toPlayer(this, "xp", o -> o.addProperty("points", points));
    }

    /** Whether a portal here is a window Rust takes them through: the portal's own code leaves them be. */
    boolean windowed;

    /** The mods' blocks they stand in (a portal, thorns, a conveyor) act on them, as when Minecraft moves an entity. */
    void touch(BridgeLevel level) {
        try {
            bridge.runsAgain = true;
            processPortalCooldown();
        } catch (Bridge.ChunkNotLoaded loading) {
            setPortalCooldown(0); // they did not travel: the portal has them again next tick
            return;
        } finally {
            bridge.runsAgain = false;
        }
        if (isSpectator() || windowed) {
            return;
        }
        for (BlockPos pos : BlockPos.betweenClosed(BlockPos.containing(getX() - 0.299, getY() + 0.001, getZ() - 0.299),
                BlockPos.containing(getX() + 0.299, getY() + getBbHeight() - 0.001, getZ() + 0.299))) {
            var state = level.getBlockState(pos);
            if (state.isAir() || "minecraft".equals(net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(state.getBlock()).getNamespace())
                    || state.getBlock() instanceof net.minecraft.world.level.block.Portal) { // asked by Rust
                continue;
            }
            try {
                bridge.runsAgain = true;
                state.entityInside(level, pos.immutable(), this, net.minecraft.world.entity.InsideBlockEffectApplier.NOOP, true);
            } catch (Bridge.ChunkNotLoaded loading) {
                return;
            } catch (RuntimeException | LinkageError e) {
                bridge.problem(e);
            } finally {
                bridge.runsAgain = false;
            }
        }
    }

    /** The portal the next teleport goes through, for Rust to place the player exactly. */
    com.google.gson.JsonObject through;

    @Override
    public boolean teleportTo(ServerLevel level, double x, double y, double z,
            java.util.Set<net.minecraft.world.entity.Relative> relatives, float yaw, float pitch, boolean setCamera) {
        double tx = relatives.contains(net.minecraft.world.entity.Relative.X) ? getX() + x : x;
        double ty = relatives.contains(net.minecraft.world.entity.Relative.Y) ? getY() + y : y;
        double tz = relatives.contains(net.minecraft.world.entity.Relative.Z) ? getZ() + z : z;
        float tyaw = relatives.contains(net.minecraft.world.entity.Relative.Y_ROT) ? getYRot() + yaw : yaw;
        float tpitch = relatives.contains(net.minecraft.world.entity.Relative.X_ROT) ? getXRot() + pitch : pitch;
        bridge.toPlayer(this, "teleport", o -> {
            o.addProperty("dimension", level.dimension().identifier().toString());
            com.google.gson.JsonArray at = new com.google.gson.JsonArray();
            at.add(tx);
            at.add(ty);
            at.add(tz);
            o.add("at", at);
            com.google.gson.JsonArray rot = new com.google.gson.JsonArray();
            rot.add(tyaw);
            rot.add(tpitch);
            o.add("rotation", rot);
            o.add("through", through);
        });
        through = null;
        if (level != level()) {
            stopRiding();
            bridgeLevel = (BridgeLevel) level; // for the rest of this call: `update` has them where Horizon says again
        }
        setPosRaw(tx, ty, tz);
        blockPos = BlockPos.containing(tx, ty, tz);
        return true;
    }

    /** Mods' portals, rockets and beds send a player off this way; Horizon does the travelling. */
    @Override
    public ServerPlayer teleport(net.minecraft.world.level.portal.TeleportTransition to) {
        teleportTo(to.newLevel(), to.position().x, to.position().y, to.position().z, to.relatives(), to.yRot(), to.xRot(), false);
        to.postTeleportTransition().onTransition(this);
        return this;
    }

    @Override
    public OptionalInt openMenu(MenuProvider provider) {
        bridge.note("menu " + provider.getDisplayName().getString() + " opened for " + getGameProfile().name());
        return super.openMenu(provider);
    }
}
