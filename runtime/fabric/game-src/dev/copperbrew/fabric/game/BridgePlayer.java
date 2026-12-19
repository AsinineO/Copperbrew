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

    static BridgePlayer create(Bridge bridge, BridgeServer server, BridgeLevel level, UUID uuid, String name) {
        return new BridgePlayer(bridge, server, level, uuid, name);
    }

    /** What Horizon says of the player before a call. */
    void update(Vec3 position, boolean sneaking, boolean creative) {
        this.sneaking = sneaking;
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

    private net.minecraft.resources.RegistryOps<net.minecraft.nbt.Tag> ops() {
        return bridge.server().registryAccess().createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE);
    }

    /** Where a placeholder keeps the item it stands for. */
    private static final String FOREIGN = "copperbrew_foreign_item";

    String encode(net.minecraft.world.item.ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return null;
        }
        var data = stack.get(net.minecraft.core.component.DataComponents.CUSTOM_DATA);
        if (data != null && data.copyTag().contains(FOREIGN)) {
            return data.copyTag().getStringOr(FOREIGN, null);
        }
        return net.minecraft.world.item.ItemStack.CODEC.encodeStart(ops(), stack).result().map(Object::toString).orElse(null);
    }

    net.minecraft.world.item.ItemStack decode(String snbt) {
        if (snbt == null) {
            return net.minecraft.world.item.ItemStack.EMPTY;
        }
        try {
            var stack = net.minecraft.world.item.ItemStack.CODEC.parse(ops(), net.minecraft.nbt.TagParser.parseCompoundFully(snbt)).result();
            if (stack.isPresent()) {
                return stack.get();
            }
        } catch (com.mojang.brigadier.exceptions.CommandSyntaxException e) {
            // Below: kept as a placeholder.
        }
        // An item this process's mods do not have (another loader's mods' item): a placeholder
        // the mods' code sees as an occupied slot, carrying the item, which goes back to Horizon
        // as it came.
        var placeholder = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.BARRIER);
        var tag = new net.minecraft.nbt.CompoundTag();
        tag.putString(FOREIGN, snbt);
        placeholder.set(net.minecraft.core.component.DataComponents.CUSTOM_DATA, net.minecraft.world.item.component.CustomData.of(tag));
        return placeholder;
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
        return false;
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
        });
        setPosRaw(tx, ty, tz);
        blockPos = BlockPos.containing(tx, ty, tz);
        return true;
    }

    @Override
    public OptionalInt openMenu(MenuProvider provider) {
        bridge.note("menu " + provider.getDisplayName().getString() + " opened for " + getGameProfile().name());
        return super.openMenu(provider);
    }
}
