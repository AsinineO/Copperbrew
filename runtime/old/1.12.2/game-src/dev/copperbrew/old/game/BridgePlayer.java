package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.util.Map;
import java.util.Objects;
import net.minecraft.entity.Entity;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.EnumPacketDirection;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.client.CPacketPlayer;
import net.minecraft.network.play.server.SPacketRespawn;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.PlayerInteractionManager;
import net.minecraft.util.DamageSource;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.world.GameType;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.util.ITeleporter;
import net.minecraftforge.fml.common.FMLCommonHandler;

/** One of Horizon's players, as the mods' server side has them: what Horizon says of them comes before each call, what the mods change goes back after it. */
final class BridgePlayer extends EntityPlayerMP {
    /** What Horizon keeps itself, so the saved data here must not bring back. */
    private static final String[] HORIZONS = {"Inventory", "EnderItems", "Pos", "Motion", "Rotation", "Health", "foodLevel", "foodSaturationLevel",
        "foodExhaustionLevel", "foodTickTimer", "XpLevel", "XpP", "XpTotal", "XpSeed", "Score", "ActiveEffects", "Dimension", "SelectedItemSlot",
        "playerGameType", "abilities"};

    BridgePlayer(MinecraftServer server, WorldServer world, GameProfile profile) {
        super(server, world, profile, new PlayerInteractionManager(world));
    }

    @Override
    public void readEntityFromNBT(NBTTagCompound tag) {
        NBTTagCompound mods = tag.copy();
        for (String own : HORIZONS) {
            mods.removeTag(own);
        }
        super.readEntityFromNBT(mods);
    }

    @Override
    public void readFromNBT(NBTTagCompound tag) {
        super.readFromNBT(tag);
        if (!net.minecraftforge.common.DimensionManager.isDimensionRegistered(dimension)) { // of a mod since removed
            dimension = 0;
        }
    }

    // --- what Horizon says ---

    private boolean told;
    /** The number Horizon has them under. */
    int horizon = -1;

    void told(JsonObject o) {
        told = true;
        horizon = o.has("id") ? o.get("id").getAsInt() : horizon;
        if (o.get("pos") instanceof JsonArray) {
            var at = Ops.vector(o.getAsJsonArray("pos"));
            JsonArray look = o.get("look") instanceof JsonArray l ? l : null;
            setPositionAndRotation(at.x, at.y, at.z, look == null ? rotationYaw : look.get(0).getAsFloat(), look == null ? rotationPitch : look.get(1).getAsFloat());
            rotationYawHead = rotationYaw;
            renderYawOffset = o.has("body") && !o.get("body").isJsonNull() ? o.get("body").getAsFloat() : rotationYaw;
            onGround = true;
        }
        setSneaking(o.has("sneaking") && o.get("sneaking").getAsBoolean());
        windowed = o.has("windowed") && o.get("windowed").getAsBoolean();
        boolean creative = o.has("creative") && o.get("creative").getAsBoolean();
        if (creative != capabilities.isCreativeMode) {
            interactionManager.setGameType(creative ? GameType.CREATIVE : GameType.SURVIVAL);
        }
        if (o.has("selected")) {
            inventory.currentItem = o.get("selected").getAsInt();
        }
        if (o.get("inventory") instanceof JsonArray slots) {
            applyInventory(slots);
        }
        if (o.get("xp") instanceof JsonObject xp) {
            experienceLevel = xp.get("level").getAsInt();
            experience = xp.get("progress").getAsFloat();
            experienceTotal = xp.get("total").getAsInt();
        }
        if (o.has("max_health")) {
            getEntityAttribute(SharedMonsterAttributes.MAX_HEALTH).setBaseValue(o.get("max_health").getAsDouble());
        }
        if (o.has("health")) {
            setHealth(o.get("health").getAsFloat());
            agreedHealth = getHealth();
        }
        if (o.get("food") instanceof JsonArray food) {
            foodStats.setFoodLevel(agreedFood = food.get(0).getAsInt());
            foodStats.foodSaturationLevel = food.get(1).getAsFloat();
        }
        if (o.get("effects") instanceof JsonArray effects) {
            Map<Potion, PotionEffect> active = getActivePotionMap();
            active.clear();
            for (JsonElement e : effects) {
                JsonArray a = e.getAsJsonArray();
                Potion potion = Potion.getPotionFromResourceLocation(a.get(0).getAsString());
                if (potion != null) {
                    active.put(potion, new PotionEffect(potion, a.get(1).getAsInt(), a.get(2).getAsInt(), a.get(3).getAsBoolean(), a.get(4).getAsBoolean()));
                }
            }
        }
        told = false;
    }

    private float agreedHealth = Float.NaN;
    private int agreedFood = -1;

    void reportVitals() {
        boolean healed = !Float.isNaN(agreedHealth) && getHealth() != agreedHealth;
        boolean fed = agreedFood >= 0 && foodStats.getFoodLevel() != agreedFood;
        if (healed || fed) {
            JsonObject m = Bridge.tell(this, "vitals");
            if (healed) {
                m.addProperty("health", agreedHealth = getHealth());
            }
            if (fed) {
                m.addProperty("food", agreedFood = foodStats.getFoodLevel());
            }
        }
    }

    // --- the inventory: its slots have the same numbers in both ---

    private final String[] known = new String[41];
    private final String[] fromHorizon = new String[41];
    private boolean synced;

    private void applyInventory(JsonArray slots) {
        String[] incoming = new String[known.length];
        for (JsonElement e : slots) {
            int slot = e.getAsJsonArray().get(0).getAsInt();
            if (slot >= 0 && slot < incoming.length) {
                incoming[slot] = e.getAsJsonArray().get(1).getAsString();
            }
        }
        for (int i = 0; i < known.length; i++) {
            if (!synced || !Objects.equals(incoming[i], fromHorizon[i])) {
                inventory.setInventorySlotContents(i, incoming[i] == null ? ItemStack.EMPTY : Names.read(Names.parse(incoming[i])));
            }
            fromHorizon[i] = incoming[i];
            known[i] = written(i);
        }
        synced = true;
    }

    private String written(int slot) {
        ItemStack stack = inventory.getStackInSlot(slot);
        return stack.isEmpty() ? null : Names.write(stack).toString();
    }

    JsonArray inventoryChanges() {
        JsonArray changes = new JsonArray();
        for (int i = 0; i < known.length && synced; i++) {
            String now = written(i);
            if (!Objects.equals(now, known[i])) {
                JsonArray change = new JsonArray();
                change.add(i);
                change.add(now == null ? JsonNull.INSTANCE : Bridge.orNull(now));
                changes.add(change);
                known[i] = now;
            }
        }
        return changes;
    }

    // --- its tick, and other dimensions ---

    /** Whether a portal here is a window Rust takes them through: the portal's own code leaves them be. */
    private boolean windowed;

    /** The mods' blocks they stand in (a portal, thorns, a conveyor) act on them, as when Minecraft moves an entity. */
    private void touch() {
        if (timeUntilPortal > 0) {
            timeUntilPortal--;
        }
        if (isSpectator() || windowed) {
            return;
        }
        for (BlockPos pos : BlockPos.getAllInBox(new BlockPos(posX - 0.299, posY + 0.001, posZ - 0.299),
                new BlockPos(posX + 0.299, posY + height - 0.001, posZ + 0.299))) {
            net.minecraft.block.state.IBlockState state = world.getBlockState(pos);
            if (!Names.vanilla(state.getBlock().getRegistryName())) {
                try {
                    state.getBlock().onEntityCollision(world, pos, state, this);
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("standing in " + state.getBlock().getRegistryName(), e);
                }
            }
        }
    }

    void tick() {
        ticksExisted++;
        FMLCommonHandler.instance().onPlayerPreTick(this);
        getCooldownTracker().tick();
        arrive();
        try {
            net.minecraftforge.common.ForgeHooks.onLivingUpdate(this);
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("a mod's part in the player's tick", e);
        }
        touch();
        for (int i = 0; i < inventory.getSizeInventory(); i++) {
            ItemStack stack = inventory.getStackInSlot(i);
            if (!stack.isEmpty() && !Names.vanilla(stack.getItem().getRegistryName())) {
                try {
                    if (i >= 36 && i < 40) {
                        stack.getItem().onArmorTick(world, this, stack);
                    }
                    stack.updateAnimation(world, this, i, i == inventory.currentItem);
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("carrying " + stack.getItem().getRegistryName(), e);
                }
            }
        }
        if (openContainer != null) {
            openContainer.detectAndSendChanges();
            if (openContainer != inventoryContainer && !openContainer.canInteractWith(this)) {
                closeScreen();
            }
        }
        FMLCommonHandler.instance().onPlayerPostTick(this);
    }

    void moveTo(BridgeWorld to) {
        int from = dimension;
        WorldServer before = (WorldServer) world;
        if (openContainer != inventoryContainer) {
            closeScreen();
        }
        before.playerEntities.remove(this);
        dimension = to.provider.getDimension();
        setWorld(to);
        interactionManager.setWorld(to);
        to.playerEntities.add(this);
        connection.sendPacket(new SPacketRespawn(dimension, to.getDifficulty(), to.getWorldType(), interactionManager.getGameType()));
        FMLCommonHandler.instance().firePlayerChangedDimensionEvent(this, from, dimension);
    }

    // --- what the mods do to the player ---

    @Override
    public void sendStatusMessage(ITextComponent text, boolean overlay) {
        said(text, overlay ? "overlay" : "chat");
    }

    @Override
    public void sendMessage(ITextComponent text) {
        said(text, "chat");
    }

    private void said(ITextComponent text, String how) {
        Bridge.tell(this, how).add("text", Names.later(text));
    }

    @Override
    public boolean attackEntityFrom(DamageSource source, float amount) {
        if (capabilities.disableDamage && !source.canHarmInCreative() || world.isRemote) {
            return false;
        }
        JsonObject m = Bridge.tell(this, "hurt");
        m.addProperty("type", Names.damage(source));
        m.addProperty("amount", amount);
        Entity attacker = source.getTrueSource();
        if (attacker != null) {
            m.addProperty("attacker", attacker.getUniqueID().toString());
        }
        return true;
    }

    @Override
    public void addPotionEffect(PotionEffect effect) {
        JsonObject m = Bridge.tell(this, "effect");
        m.addProperty("id", effect.getPotion().getRegistryName().toString());
        m.addProperty("duration", effect.getDuration());
        m.addProperty("amplifier", effect.getAmplifier());
        m.addProperty("ambient", effect.getIsAmbient());
        m.addProperty("visible", effect.doesShowParticles());
        m.addProperty("icon", true);
        getActivePotionMap().put(effect.getPotion(), effect);
    }

    @Override
    public void removePotionEffect(Potion potion) {
        if (getActivePotionMap().remove(potion) != null) {
            JsonObject m = Bridge.tell(this, "effect");
            m.addProperty("id", potion.getRegistryName().toString());
            m.addProperty("gone", true);
        }
    }

    @Override
    public void addExperienceLevel(int levels) {
        super.addExperienceLevel(levels);
        if (!told) {
            Bridge.tell(this, "xp").addProperty("levels", levels);
        }
    }

    @Override
    public void addExperience(int points) {
        super.addExperience(points);
        Bridge.tell(this, "xp").addProperty("points", points);
    }

    /** A push the mods' code gave the player during a call that began with {@code before}. */
    void reportMotion(double x, double y, double z) {
        if (motionX != x || motionY != y || motionZ != z) {
            Bridge.tell(this, "motion").add("to", Bridge.array(motionX, motionY, motionZ));
        }
    }

    @Override
    public void setPositionAndUpdate(double x, double y, double z) {
        teleport(((BridgeWorld) world).name, x, y, z);
        setPosition(x, y, z);
    }

    private void teleport(String to, double x, double y, double z) {
        JsonObject m = Bridge.tell(this, "teleport");
        m.addProperty("dimension", to);
        m.add("at", Bridge.array(x, y, z));
        m.add("rotation", Bridge.array(rotationYaw, rotationPitch));
    }

    // --- to other dimensions ---

    /** Who builds or finds the portal at the far side, once Horizon has the player and the land there; and where that is. */
    private ITeleporter arriving;
    private double[] arrival;
    private int waited;
    private int there;

    /** Horizon takes the player there, and says so before the next call. */
    private void travel(int to, ITeleporter how) {
        if (arriving != null || !net.minecraftforge.common.ForgeHooks.onTravelToDimension(this, to)) {
            return;
        }
        BridgeWorld there = BridgeServer.world(BridgeServer.name(to));
        double scale = world.provider.getMovementFactor() / there.provider.getMovementFactor();
        arrival = new double[] {to, Math.max(-29999872, Math.min(29999872, posX * scale)), posY, Math.max(-29999872, Math.min(29999872, posZ * scale))};
        arriving = how;
        waited = 0;
        this.there = 0;
        teleport(there.name, arrival[1], arrival[2], arrival[3]);
    }

    private void arrive() {
        if (arriving == null || dimension != arrival[0] && ++waited < 200) {
            return;
        }
        if (dimension == arrival[0] && ++there < 20) {
            return; // what is written or moved in the first moments there is gone again
        }
        int x = (int) Math.floor(arrival[1]) >> 4;
        int z = (int) Math.floor(arrival[3]) >> 4;
        for (int i = 0; i < 9 && dimension == arrival[0]; i++) {
            if (!((BridgeWorld) world).loaded(x + i % 3 - 1, z + i / 3 - 1) && ++waited < 6000) {
                return;
            }
        }
        ITeleporter how = arriving;
        arriving = null;
        if (dimension != arrival[0]) {
            return; // Horizon did not take the player there
        }
        setLocationAndAngles(arrival[1], arrival[2], arrival[3], rotationYaw, rotationPitch);
        how.placeEntity(world, this, rotationYaw);
        timeUntilPortal = getPortalCooldown();
        teleport(((BridgeWorld) world).name, posX, posY, posZ);
    }

    @Override
    public Entity changeDimension(int to, ITeleporter teleporter) {
        travel(to, teleporter);
        return this;
    }

    @Override
    public BlockPos getPosition() {
        return new BlockPos(posX, posY, posZ);
    }

    /** The level of the command being run, as Horizon has it. */
    int commandLevel;

    @Override
    public boolean canUseCommand(int level, String command) {
        return level <= commandLevel || capabilities.isCreativeMode;
    }

    /** The server's end of the first player's connection: where the client's player stands is Horizon's to say. */
    static class Connection extends NetHandlerPlayServer {
        Connection(MinecraftServer server, NetworkManager manager, EntityPlayerMP player) {
            super(server, manager, player);
        }

        @Override
        public void processPlayer(CPacketPlayer packet) {
        }

        @Override
        public void setPlayerLocation(double x, double y, double z, float yaw, float pitch, java.util.Set<net.minecraft.network.play.server.SPacketPlayerPosLook.EnumFlags> relative) {
            if (player.ticksExisted > 0) {
                player.setPositionAndUpdate(x, y, z);
            }
        }

        @Override
        public void update() {
        }

        @Override
        public void processCreativeInventoryAction(net.minecraft.network.play.client.CPacketCreativeInventoryAction packet) {
        }
    }

    /** A player whose game no old client plays. shortcut: they see no old mods' menus, until there is a client for each. */
    static final class Deaf extends Connection {
        Deaf(MinecraftServer server, EntityPlayerMP player) {
            super(server, new NetworkManager(EnumPacketDirection.SERVERBOUND), player);
            netManager.channel = new io.netty.channel.embedded.EmbeddedChannel(); // Forge asks it which mods the other end has
        }

        @Override
        public void sendPacket(Packet<?> packet) {
        }
    }
}
