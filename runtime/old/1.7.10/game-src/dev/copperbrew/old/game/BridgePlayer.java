package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.util.Objects;
import net.minecraft.entity.Entity;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.IChatComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.DamageSource;
import net.minecraft.world.WorldServer;
import cpw.mods.fml.common.FMLCommonHandler;

/** One of Horizon's players, as the mods' server side has them: what Horizon says of them comes before each call, what the mods change goes back after it. */
final class BridgePlayer extends EntityPlayerMP {
    /** What Horizon keeps itself, so the saved data here must not bring back. */
    private static final String[] HORIZONS = {"Inventory", "EnderItems", "Pos", "Motion", "Rotation", "Health", "foodLevel", "foodSaturationLevel",
        "foodExhaustionLevel", "foodTickTimer", "XpLevel", "XpP", "XpTotal", "Score", "ActiveEffects", "Dimension", "SelectedItemSlot",
        "playerGameType", "abilities"};

    BridgePlayer(MinecraftServer server, WorldServer world, GameProfile profile) {
        super(server, world, profile, new net.minecraft.server.management.ItemInWorldManager(world));
    }

    @Override
    public void readEntityFromNBT(NBTTagCompound tag) {
        NBTTagCompound mods = (NBTTagCompound) tag.copy();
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
    /** Horizon's number for them. */
    int horizon = -1;

    void told(JsonObject o) {
        told = true;
        horizon = o.has("id") ? o.get("id").getAsInt() : horizon;
        if (o.get("pos") instanceof JsonArray) {
            JsonArray at = o.getAsJsonArray("pos");
            JsonArray look = o.get("look") instanceof JsonArray l ? l : null;
            setPositionAndRotation(at.get(0).getAsDouble(), at.get(1).getAsDouble(), at.get(2).getAsDouble(), look == null ? rotationYaw : look.get(0).getAsFloat(), look == null ? rotationPitch : look.get(1).getAsFloat());
            rotationYawHead = rotationYaw;
            renderYawOffset = o.has("body") && !o.get("body").isJsonNull() ? o.get("body").getAsFloat() : rotationYaw;
            onGround = true;
        }
        setSneaking(o.has("sneaking") && o.get("sneaking").getAsBoolean());
        windowed = o.has("windowed") && o.get("windowed").getAsBoolean();
        boolean creative = o.has("creative") && o.get("creative").getAsBoolean();
        if (creative != capabilities.isCreativeMode) {
            theItemInWorldManager.setGameType(creative ? net.minecraft.world.WorldSettings.GameType.CREATIVE : net.minecraft.world.WorldSettings.GameType.SURVIVAL);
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
            getEntityAttribute(SharedMonsterAttributes.maxHealth).setBaseValue(o.get("max_health").getAsDouble());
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
            activePotionsMap.clear();
            for (JsonElement e : effects) {
                JsonArray a = e.getAsJsonArray();
                int potion = Names.effect(a.get(0).getAsString());
                if (potion != 0) {
                    activePotionsMap.put(potion, new PotionEffect(potion, a.get(1).getAsInt(), a.get(2).getAsInt(), a.get(3).getAsBoolean()));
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

    private final String[] known = new String[40];
    private final String[] fromHorizon = new String[40];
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
                inventory.setInventorySlotContents(i, incoming[i] == null ? null : Names.read(Names.parse(incoming[i])));
            }
            fromHorizon[i] = incoming[i];
            known[i] = written(i);
        }
        synced = true;
    }

    private String written(int slot) {
        ItemStack stack = inventory.getStackInSlot(slot);
        return Names.empty(stack) ? null : Snbt.write(Names.write(stack));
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
        if (windowed) {
            return;
        }
        for (int x = (int) Math.floor(posX - 0.299); x <= Math.floor(posX + 0.299); x++) {
            for (int y = (int) Math.floor(posY + 0.001); y <= Math.floor(posY + 1.799); y++) {
                for (int z = (int) Math.floor(posZ - 0.299); z <= Math.floor(posZ + 0.299); z++) {
                    net.minecraft.block.Block block = worldObj.getBlock(x, y, z);
                    String name = net.minecraft.block.Block.blockRegistry.getNameForObject(block);
                    if (name != null && !name.startsWith("minecraft:")) {
                        try {
                            block.onEntityCollidedWithBlock(worldObj, x, y, z, this);
                        } catch (RuntimeException | LinkageError e) {
                            Bridge.once("standing in " + name, e);
                        }
                    }
                }
            }
        }
    }

    void tick() {
        ticksExisted++;
        FMLCommonHandler.instance().onPlayerPreTick(this);
        arrive();
        try {
            net.minecraftforge.common.ForgeHooks.onLivingUpdate(this);
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("a mod's part in the player's tick", e);
        }
        touch();
        for (int i = 0; i < inventory.getSizeInventory(); i++) {
            ItemStack stack = inventory.getStackInSlot(i);
            if (!Names.empty(stack) && !Names.vanilla(stack.getItem())) {
                try {
                    if (i >= 36 && i < 40) {
                        stack.getItem().onArmorTick(worldObj, this, stack);
                    }
                    stack.updateAnimation(worldObj, this, i, i == inventory.currentItem);
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("carrying " + Names.name(stack.getItem()), e);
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
        WorldServer before = (WorldServer) worldObj;
        if (openContainer != inventoryContainer) {
            closeScreen();
        }
        before.playerEntities.remove(this);
        dimension = to.provider.dimensionId;
        setWorld(to);
        theItemInWorldManager.setWorld(to);
        to.playerEntities.add(this);
        playerNetServerHandler.sendPacket(new net.minecraft.network.play.server.S07PacketRespawn(dimension, to.difficultySetting, to.getWorldInfo().getTerrainType(), theItemInWorldManager.getGameType()));
        FMLCommonHandler.instance().firePlayerChangedDimensionEvent(this, from, dimension);
    }

    // --- what the mods do to the player ---

    @Override
    public void addChatComponentMessage(IChatComponent text) {
        said(text);
    }

    @Override
    public void addChatMessage(IChatComponent text) {
        said(text);
    }

    private void said(IChatComponent text) {
        Bridge.tell(this, "chat").add("text", Names.later(text));
    }

    @Override
    public boolean attackEntityFrom(DamageSource source, float amount) {
        if (capabilities.disableDamage && !source.canHarmInCreative() || worldObj.isRemote) {
            return false;
        }
        JsonObject m = Bridge.tell(this, "hurt");
        m.addProperty("type", Names.damage(source));
        m.addProperty("amount", amount);
        Entity attacker = source.getEntity();
        if (attacker != null) {
            m.addProperty("attacker", attacker.getUniqueID().toString());
        }
        return true;
    }

    @Override
    public void addPotionEffect(PotionEffect effect) {
        String id = Names.effect(effect.getPotionID());
        if (id != null) {
            JsonObject m = Bridge.tell(this, "effect");
            m.addProperty("id", id);
            m.addProperty("duration", effect.getDuration());
            m.addProperty("amplifier", effect.getAmplifier());
            m.addProperty("ambient", effect.getIsAmbient());
            m.addProperty("visible", true);
            m.addProperty("icon", true);
        }
        activePotionsMap.put(effect.getPotionID(), effect);
    }

    @Override
    public void removePotionEffect(int potion) {
        if (activePotionsMap.remove(potion) != null && Names.effect(potion) != null) {
            JsonObject m = Bridge.tell(this, "effect");
            m.addProperty("id", Names.effect(potion));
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
        teleport(((BridgeWorld) worldObj).name, x, y, z);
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
    private net.minecraft.world.Teleporter arriving;
    private double[] arrival;
    private int waited;
    private int there;

    /** Horizon takes the player there, and says so before the next call. */
    void travel(int to, net.minecraft.world.Teleporter how) {
        if (arriving != null) {
            return;
        }
        BridgeWorld there = BridgeServer.world(BridgeServer.name(to));
        double scale = worldObj.provider.getMovementFactor() / there.provider.getMovementFactor();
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
            if (!((BridgeWorld) worldObj).loaded(x + i % 3 - 1, z + i / 3 - 1) && ++waited < 6000) {
                return;
            }
        }
        net.minecraft.world.Teleporter how = arriving;
        arriving = null;
        if (dimension != arrival[0]) {
            return; // Horizon did not take the player there
        }
        setLocationAndAngles(arrival[1], arrival[2], arrival[3], rotationYaw, rotationPitch);
        how.placeInPortal(this, posX, posY, posZ, rotationYaw);
        timeUntilPortal = getPortalCooldown();
        teleport(((BridgeWorld) worldObj).name, posX, posY, posZ);
    }

    @Override
    public void travelToDimension(int to) {
        travel(to, BridgeServer.world(BridgeServer.name(to)).getDefaultTeleporter());
    }

    /** The level of the command being run, as Horizon has it. */
    int commandLevel;

    @Override
    public boolean canCommandSenderUseCommand(int level, String command) {
        return level <= commandLevel || capabilities.isCreativeMode;
    }

    /** The server's end of the first player's connection: where the client's player stands is Horizon's to say. */
    static class Connection extends NetHandlerPlayServer {
        Connection(MinecraftServer server, NetworkManager manager, EntityPlayerMP player) {
            super(server, manager, player);
        }

        @Override
        public void processPlayer(net.minecraft.network.play.client.C03PacketPlayer packet) {
        }

        @Override
        public void setPlayerLocation(double x, double y, double z, float yaw, float pitch) {
            if (playerEntity.ticksExisted > 0) {
                playerEntity.setPositionAndUpdate(x, y, z);
            }
        }

        @Override
        public void onNetworkTick() {
        }
    }

    /** A player whose game no old client plays. shortcut: they see no old mods' menus, until there is a client for each. */
    static final class Deaf extends Connection {
        Deaf(MinecraftServer server, EntityPlayerMP player) {
            super(server, new NetworkManager(false), player);
            netManager.channel = new io.netty.channel.embedded.EmbeddedChannel(); // Forge asks it which mods the other end has
        }

        @Override
        public void sendPacket(Packet packet) {
        }
    }
}
