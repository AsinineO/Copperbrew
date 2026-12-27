package dev.copperbrew.old.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.command.IEntitySelector;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.Packet;
import net.minecraft.profiler.Profiler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.PlayerManager;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.IProgressUpdate;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.IWorldAccess;
import net.minecraft.world.WorldServer;
import net.minecraft.world.WorldSettings;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.IChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.storage.ISaveHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.EntityJoinWorldEvent;
import net.minecraftforge.event.world.ChunkWatchEvent;

/** A server world whose blocks are Horizon's: the mods' block entities live in its chunks, which copy their blocks from there. */
final class BridgeWorld extends WorldServer {
    /** Which request is being served, by number, and whether it is a server tick. */
    static int epoch;
    static boolean kept;
    /** How near a player a block entity ticks and is seen. */
    private static final int NEAR = 160;

    /** Horizon's name for the dimension. */
    final String name;

    BridgeWorld(MinecraftServer server, ISaveHandler saves, WorldSettings settings, int dimension, Profiler profiler) {
        super(server, saves, "bridge", dimension, settings, profiler);
        name = BridgeServer.name(dimension);
        difficultySetting = net.minecraft.world.EnumDifficulty.NORMAL; // until Horizon says
        thePlayerManager = new Watched(this);
        addWorldAccess(new Told());
    }

    @Override
    public void initialize(WorldSettings settings) {
        worldInfo.setServerInitialized(true); // Horizon knows where players start
    }

    @Override
    public IChunkProvider createChunkProvider() {
        theChunkProviderServer = new Chunks(this, saveHandler.getChunkLoader(provider), provider.createChunkGenerator());
        return theChunkProviderServer;
    }

    // --- blocks ---

    /** The flags of the write being made, for the chunk that passes it on. */
    int flags = 3;

    @Override
    public boolean setBlock(int x, int y, int z, Block block, int meta, int flags) {
        int outer = this.flags;
        this.flags = flags;
        try {
            return super.setBlock(x, y, z, block, meta, flags);
        } finally {
            this.flags = outer;
        }
    }

    @Override
    public boolean setBlockMetadataWithNotify(int x, int y, int z, int meta, int flags) {
        int outer = this.flags;
        this.flags = flags;
        try {
            boolean changed = chunk(x >> 4, z >> 4).setBlockMetadata(x & 15, y, z & 15, meta);
            if (changed) {
                updated.add(new At(x, y, z));
            }
            return changed;
        } finally {
            this.flags = outer;
        }
    }

    State state(At pos) {
        return chunk(pos.x() >> 4, pos.z() >> 4).state(pos.x() & 15, pos.y(), pos.z() & 15);
    }

    /** Horizon tells the neighbours, and the players. */
    @Override
    public void markAndNotifyBlock(int x, int y, int z, Chunk chunk, Block old, Block now, int flags) {
        updated.add(new At(x, y, z));
    }

    @Override
    public boolean updateAllLightTypes(int x, int y, int z) {
        return true;
    }

    @Override
    public boolean updateLightByType(EnumSkyBlock kind, int x, int y, int z) {
        return true;
    }

    @Override
    public boolean chunkExists(int x, int z) {
        return chunk(x, z).there();
    }

    void pretend(At pos, State state) {
        chunk(pos.x() >> 4, pos.z() >> 4).pretend(pos, state);
    }

    /** A player broke the block, which Horizon is about to take away: what it leaves is the mod's to say. */
    void broken(At pos, State state, BridgePlayer player) {
        state.block.onBlockHarvested(this, pos.x(), pos.y(), pos.z(), state.meta, player);
        if (!player.capabilities.isCreativeMode && state.block.canHarvestBlock(player, state.meta)) {
            state.block.harvestBlock(this, player, pos.x(), pos.y(), pos.z(), state.meta);
        }
    }

    BridgeChunk chunk(int x, int z) {
        return ((Chunks) chunkProvider).chunk(x, z);
    }

    private static int[] ints(JsonElement e) {
        JsonArray a = e.getAsJsonArray();
        int[] out = new int[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsInt();
        }
        return out;
    }

    private void forgetTile(TileEntity entity) {
        loadedTileEntityList.remove(entity);
        addedTileEntityList.remove(entity);
    }

    /** A server tick begins: chunks stay as they were in the last, but for what Horizon says changed. */
    void keep(JsonArray changed, JsonArray unloaded) {
        for (JsonElement e : changed) {
            int[] at = ints(e);
            BridgeChunk chunk = ((Chunks) chunkProvider).chunks.get(Chunks.key(at[0], at[2]));
            if (chunk != null) {
                chunk.changed(at[1]);
            }
        }
        for (JsonElement e : unloaded) {
            int[] at = ints(e);
            BridgeChunk chunk = ((Chunks) chunkProvider).chunks.remove(Chunks.key(at[0], at[1]));
            if (chunk != null && !chunk.tiles().isEmpty()) {
                stored.put(Chunks.key(at[0], at[1]), saved(chunk));
                for (TileEntity entity : new ArrayList<>(chunk.tiles())) {
                    entity.onChunkUnload();
                    forgetTile(entity);
                }
            }
        }
        kept = true;
    }

    void release() {
        kept = false;
    }

    private final Map<At, int[]> lights = new HashMap<>();
    private int lit;

    int[] light(At pos) {
        if (lit != epoch) {
            lights.clear();
            lit = epoch;
        }
        return lights.computeIfAbsent(pos, p -> Ops.light(this, p));
    }

    @Override
    public void scheduleBlockUpdate(int x, int y, int z, Block block, int delay) {
        scheduleBlockUpdateWithPriority(x, y, z, block, delay, 0);
    }

    @Override
    public void scheduleBlockUpdateWithPriority(int x, int y, int z, Block block, int delay, int priority) {
        Ops.schedule(this, new At(x, y, z), block, Math.max(1, delay));
    }

    @Override
    public void func_147446_b(int x, int y, int z, Block block, int delay, int priority) {
        scheduleBlockUpdateWithPriority(x, y, z, block, delay, priority);
    }

    @Override
    public boolean isBlockTickScheduledThisTick(int x, int y, int z, Block block) {
        return false;
    }

    @Override
    public void markTileEntityChunkModified(int x, int y, int z, TileEntity entity) {
    }

    // --- time ---

    void moved(JsonObject request) {
        if (request.has("game_time")) {
            func_82738_a(request.get("game_time").getAsLong());
        }
        if (request.has("day_time")) {
            worldInfo.setWorldTime(request.get("day_time").getAsLong());
        }
        if (request.get("weather") instanceof JsonArray weather) {
            rainingStrength = prevRainingStrength = weather.get(0).getAsFloat();
            thunderingStrength = prevThunderingStrength = weather.get(1).getAsFloat();
        }
        if (request.has("world_seed")) {
            worldInfo.randomSeed = request.get("world_seed").getAsLong();
        }
        skylightSubtracted = calculateSkylightSubtracted(1);
    }

    // --- block entities ---

    /** The block each block entity belongs to: one Horizon took away is broken by its own code. */
    private final Map<TileEntity, State> owners = new IdentityHashMap<>();
    /** The block entities of chunks not in use, by chunk. */
    private final Map<Long, NBTTagList> stored = new LinkedHashMap<>();

    private static At at(TileEntity entity) {
        return new At(entity.xCoord, entity.yCoord, entity.zCoord);
    }

    /** Those whose block is being broken: its code still asks for them. */
    private final java.util.Set<TileEntity> breaking = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    /** Whether the block entity's block is still there; if not it goes, with what its block does when broken. */
    boolean check(TileEntity entity, State now) {
        State then = owners.get(entity);
        if (then == null || now.block == then.block) {
            if (now.block.hasTileEntity(now.meta)) {
                owners.put(entity, now);
                if (then != null && then != now) {
                    entity.updateContainingBlockInfo();
                }
                return true;
            }
            then = now;
        }
        if (!breaking.add(entity)) {
            return true;
        }
        owners.remove(entity);
        At pos = at(entity);
        BridgeChunk chunk = chunk(pos.x() >> 4, pos.z() >> 4);
        try {
            then.block.breakBlock(this, pos.x(), pos.y(), pos.z(), then.block, then.meta);
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("breaking " + then, e);
        } finally {
            breaking.remove(entity);
        }
        if (!entity.isInvalid()) {
            entity.invalidate();
        }
        chunk.tiles().remove(entity);
        forgetTile(entity);
        updated.add(pos);
        return false;
    }

    static boolean near(EntityPlayer player, int chunkX, int chunkZ) {
        return Math.abs(player.posX - (chunkX * 16 + 8)) < NEAR && Math.abs(player.posZ - (chunkZ * 16 + 8)) < NEAR;
    }

    /** The mods' block entities in the chunks around a player. */
    List<TileEntity> tilesNear(EntityPlayer player) {
        List<TileEntity> out = new ArrayList<>();
        for (BridgeChunk chunk : ((Chunks) chunkProvider).chunks.values()) {
            if (near(player, chunk.xPosition, chunk.zPosition)) {
                out.addAll(chunk.tiles());
            }
        }
        return out;
    }

    /** The mods' block entities near the players tick. */
    void tickTiles(List<At> made, List<BridgePlayer> players) {
        for (long key : stored.keySet().stream().mapToLong(k -> k).toArray()) {
            NBTTagCompound first = stored.get(key).getCompoundTagAt(0);
            int x = first.getInteger("x") >> 4;
            int z = first.getInteger("z") >> 4;
            if (players.stream().anyMatch(p -> near(p, x, z))) {
                chunk(x, z);
            }
        }
        made.forEach(pos -> getTileEntity(pos.x(), pos.y(), pos.z()));
        for (BridgeChunk chunk : new ArrayList<>(((Chunks) chunkProvider).chunks.values())) {
            if (chunk.tiles().isEmpty() || players.stream().noneMatch(p -> near(p, chunk.xPosition, chunk.zPosition)) || !chunk.there()) {
                continue;
            }
            for (TileEntity entity : new ArrayList<>(chunk.tiles())) {
                if (entity.isInvalid()) {
                    chunk.tiles().remove(entity);
                    forgetTile(entity);
                    owners.remove(entity);
                } else if (check(entity, state(at(entity))) && entity.canUpdate()) {
                    try {
                        entity.updateEntity();
                    } catch (RuntimeException | LinkageError e) {
                        Bridge.once("the tick of " + entity.getClass().getName(), e);
                    }
                }
            }
        }
    }

    private static NBTTagList saved(BridgeChunk chunk) {
        NBTTagList out = new NBTTagList();
        for (TileEntity entity : chunk.tiles()) {
            try {
                if (!entity.isInvalid()) {
                    NBTTagCompound one = new NBTTagCompound();
                    entity.writeToNBT(one);
                    out.appendTag(one);
                }
            } catch (RuntimeException | LinkageError e) {
                Bridge.problem(e);
            }
        }
        return out;
    }

    private void load(BridgeChunk chunk, NBTTagList saved) {
        for (int i = 0; i < saved.tagCount(); i++) {
            TileEntity entity = TileEntity.createAndLoadEntity(saved.getCompoundTagAt(i));
            if (entity != null) {
                chunk.addTileEntity(entity);
            } else {
                Bridge.note("a saved block entity was not read: " + saved.getCompoundTagAt(i).getString("id"));
            }
        }
    }

    /** Block entities a helper made: kept until their chunk is asked for. */
    void adopt(NBTTagList tiles) {
        for (int i = 0; i < tiles.tagCount(); i++) {
            NBTTagCompound one = tiles.getCompoundTagAt(i);
            long key = Chunks.key(one.getInteger("x") >> 4, one.getInteger("z") >> 4);
            NBTTagList first = new NBTTagList();
            first.appendTag(one);
            BridgeChunk chunk = ((Chunks) chunkProvider).chunks.get(key);
            if (chunk != null) {
                load(chunk, first);
            } else if (stored.putIfAbsent(key, first) != null) {
                stored.get(key).appendTag(one);
            }
        }
    }

    /** Every block entity here, which are no longer kept: what a helper answers. */
    NBTTagList taken() {
        NBTTagList out = new NBTTagList();
        for (BridgeChunk chunk : ((Chunks) chunkProvider).chunks.values()) {
            NBTTagList saved = saved(chunk);
            for (int i = 0; i < saved.tagCount(); i++) {
                out.appendTag(saved.getCompoundTagAt(i));
            }
        }
        ((Chunks) chunkProvider).chunks.clear();
        loadedTileEntityList.clear();
        addedTileEntityList.clear();
        owners.clear();
        return out;
    }

    /** A chunk and those around it are read again when next asked for. */
    /** Whether Horizon has that chunk loaded. */
    boolean loaded(int x, int z) {
        return chunk(x, z).there();
    }

    /** Whether it is a mod's dimension, asked for each block by what works out biomes. */
    private boolean own() {
        if (own == null) {
            boolean is = Dimensions.own(provider.dimensionId);
            if (name == null) {
                return is; // still being made
            }
            own = is;
        }
        return own;
    }

    private Boolean own;

    void forget(int x, int z) {
        for (int i = 0; i < 25; i++) {
            BridgeChunk chunk = ((Chunks) chunkProvider).chunks.get(Chunks.key(x + i % 5 - 2, z + i / 5 - 2));
            if (chunk != null) {
                chunk.forget();
            }
        }
    }

    /** That of the chunk being made; at other times Horizon does not say, and plains stands in. */
    static BiomeGenBase biome() {
        return Generation.biome != null ? Generation.biome : BiomeGenBase.plains;
    }

    /** A mod's dimension knows its own. */
    BiomeGenBase biome(int x, int z) {
        return Generation.biome == null && own() ? provider.worldChunkMgr.getBiomeGenAt(x, z) : biome();
    }

    @Override
    public BiomeGenBase getBiomeGenForCoords(int x, int z) {
        return biome(x, z);
    }

    @Override
    public BiomeGenBase getBiomeGenForCoordsBody(int x, int z) {
        return biome(x, z);
    }

    void readTiles(File file) throws IOException {
        if (file.exists()) {
            try (InputStream in = new FileInputStream(file)) {
                NBTTagList chunks = CompressedStreamTools.readCompressed(in).getTagList("chunks", 9);
                for (int i = 0; i < chunks.tagCount(); i++) {
                    NBTTagList one = (NBTTagList) chunks.tagList.get(i);
                    if (one.tagCount() > 0) {
                        stored.put(Chunks.key(one.getCompoundTagAt(0).getInteger("x") >> 4, one.getCompoundTagAt(0).getInteger("z") >> 4), one);
                    }
                }
            }
        }
    }

    private NBTTagList written = new NBTTagList();

    void writeTiles(File file) throws IOException {
        NBTTagList chunks = new NBTTagList();
        stored.values().forEach(chunks::appendTag);
        for (BridgeChunk chunk : ((Chunks) chunkProvider).chunks.values()) {
            NBTTagList saved = saved(chunk);
            if (saved.tagCount() > 0) {
                chunks.appendTag(saved);
            }
        }
        if (chunks.equals(written)) {
            return;
        }
        NBTTagCompound all = new NBTTagCompound();
        all.setTag("chunks", chunks);
        file.getParentFile().mkdirs();
        File temporary = new File(file.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(temporary)) {
            CompressedStreamTools.writeCompressed(all, out);
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        written = (NBTTagList) chunks.copy();
    }

    /** A vanilla block's container as this request found it: what is in it, as Horizon has it, and as the mods see it. */
    private record Vanilla(TileEntity entity, State state, String then) {
    }

    private final Map<At, Vanilla> vanilla = new LinkedHashMap<>();
    private int vanillaRead;

    TileEntity vanilla(At pos, State state) {
        if (!state.block.hasTileEntity(state.meta)) {
            return null;
        }
        if (vanillaRead != epoch) {
            vanilla.clear();
            vanillaRead = epoch;
        }
        Vanilla known = vanilla.get(pos);
        if (known == null || known.state != state) {
            TileEntity entity = state.block.createTileEntity(this, state.meta);
            if (entity == null) {
                return null;
            }
            entity.setWorldObj(this);
            entity.xCoord = pos.x();
            entity.yCoord = pos.y();
            entity.zCoord = pos.z();
            if (entity instanceof IInventory inventory) {
                NBTTagCompound told = Ops.blockEntity(this, pos);
                NBTTagList items = told == null ? new NBTTagList() : told.getTagList("Items", 10);
                for (int i = 0; i < items.tagCount(); i++) {
                    NBTTagCompound item = items.getCompoundTagAt(i);
                    int slot = item.getByte("Slot") & 255;
                    if (slot < inventory.getSizeInventory()) {
                        inventory.setInventorySlotContents(slot, Names.read(item));
                    }
                }
            }
            known = new Vanilla(entity, state, contents(entity));
            vanilla.put(pos, known);
        }
        return known.entity;
    }

    private static String contents(TileEntity entity) {
        StringBuilder out = new StringBuilder("[");
        if (entity instanceof IInventory inventory) {
            for (int i = 0; i < inventory.getSizeInventory(); i++) {
                ItemStack stack = inventory.getStackInSlot(i);
                if (!Names.empty(stack)) {
                    NBTTagCompound item = Names.write(stack);
                    item.setByte("Slot", (byte) i);
                    out.append(out.length() > 1 ? "," : "").append(Snbt.write(item));
                }
            }
        }
        return out.append("]").toString();
    }

    /** What the mods' code put in and took out of vanilla's containers goes to Horizon's. */
    void sendVanilla() {
        for (Map.Entry<At, Vanilla> e : vanilla.entrySet()) {
            Vanilla was = e.getValue();
            String now = contents(was.entity);
            if (!now.equals(was.then)) {
                JsonObject m = Bridge.tell(this, "block_data");
                String block = Names.of(was.state);
                m.addProperty("block", block.indexOf('[') < 0 ? block : block.substring(0, block.indexOf('[')));
                m.add("at", e.getKey().json());
                m.addProperty("nbt", "{Items:" + now + "}");
                e.setValue(new Vanilla(was.entity, was.state, now));
            }
        }
    }

    // --- entities: the players, the mods' creatures and Horizon's own nearby ---

    @SuppressWarnings("unchecked")
    private List<Entity> here() {
        List<Entity> out = new ArrayList<>(playerEntities);
        out.addAll(Creatures.all(this));
        out.addAll(Neighbours.known(this));
        return out;
    }

    @Override
    public List getEntitiesWithinAABBExcludingEntity(Entity but, AxisAlignedBB box, IEntitySelector which) {
        List<Entity> out = here();
        out.removeIf(e -> e == but || e.isDead || !e.boundingBox.intersectsWith(box) || which != null && !which.isEntityApplicable(e));
        return out;
    }

    @Override
    public List selectEntitiesWithinAABB(Class type, AxisAlignedBB box, IEntitySelector which) {
        List<Entity> out = here();
        out.removeIf(e -> !type.isInstance(e) || e.isDead || !e.boundingBox.intersectsWith(box) || which != null && !which.isEntityApplicable(e));
        return out;
    }

    @Override
    public int countEntities(Class type) {
        return (int) here().stream().filter(type::isInstance).count();
    }

    @Override
    public Entity getEntityByID(int id) {
        return here().stream().filter(e -> e.getEntityId() == id).findFirst().orElse(null);
    }

    Entity find(java.util.UUID uuid) {
        return here().stream().filter(e -> e.getUniqueID().equals(uuid)).findFirst().orElse(null);
    }

    @Override
    public boolean spawnEntityInWorld(Entity entity) {
        if (entity instanceof EntityPlayer) {
            return super.spawnEntityInWorld(entity);
        }
        if (entity == null || entity.isDead || MinecraftForge.EVENT_BUS.post(new EntityJoinWorldEvent(entity, this)) && !entity.forceSpawn) {
            return false;
        }
        Neighbours.summon(this, entity);
        return true;
    }

    @Override
    public void addLoadedEntities(List entities) {
        entities.forEach(e -> spawnEntityInWorld((Entity) e));
    }

    @Override
    public void removeEntity(Entity entity) {
        if (entity instanceof EntityPlayer) {
            super.removeEntity(entity);
        } else {
            entity.setDead();
        }
    }

    @Override
    public void setEntityState(Entity entity, byte state) {
        JsonObject m = Bridge.tell(this, "entity_event");
        m.addProperty("uuid", entity.getUniqueID().toString());
        m.addProperty("id", state);
    }

    // --- what the mods show and play ---

    /** The server's own way to show particles. */
    @Override
    public void func_147487_a(String type, double x, double y, double z, int count, double spreadX, double spreadY, double spreadZ, double speed) {
        String particle = Names.particle(type);
        if (particle != null) {
            JsonObject m = Bridge.tell(this, "particle");
            m.addProperty("particle", particle);
            m.add("at", Bridge.array(x, y, z));
            m.add("spread", Bridge.array(spreadX, spreadY, spreadZ));
            m.addProperty("speed", speed);
            m.addProperty("count", count);
            m.addProperty("force", false);
        }
    }

    /** What this world would tell the players' games. */
    private final class Told implements IWorldAccess {
        @Override
        public void markBlockForUpdate(int x, int y, int z) {
            updated.add(new At(x, y, z));
        }

        @Override
        public void markBlockForRenderUpdate(int x, int y, int z) {
        }

        @Override
        public void markBlockRangeForRenderUpdate(int x0, int y0, int z0, int x1, int y1, int z1) {
        }

        @Override
        public void playSound(String sound, double x, double y, double z, float volume, float pitch) {
            Bridge.sound(name, Names.sound(sound), "block", x, y, z, volume, pitch);
        }

        @Override
        public void playSoundToNearExcept(EntityPlayer but, String sound, double x, double y, double z, float volume, float pitch) {
            playSound(sound, x, y, z, volume, pitch);
        }

        @Override
        public void playRecord(String sound, int x, int y, int z) {
        }

        @Override
        public void spawnParticle(String type, double x, double y, double z, double vx, double vy, double vz) {
            func_147487_a(type, x, y, z, 0, vx, vy, vz, 1.0);
        }

        @Override
        public void onEntityCreate(Entity entity) {
        }

        @Override
        public void onEntityDestroy(Entity entity) {
        }

        @Override
        public void broadcastSound(int id, int x, int y, int z, int data) {
            playAuxSFX(null, id, x, y, z, data);
        }

        @Override
        public void playAuxSFX(EntityPlayer but, int id, int x, int y, int z, int data) {
            if (id == 2001) { // a block broken: its number then and now differ, so its own sound
                Block.SoundType sound = Block.getBlockById(data & 4095).stepSound;
                Bridge.sound(name, Names.sound(sound.getDigResourcePath()), "block", x + 0.5, y + 0.5, z + 0.5, (sound.getVolume() + 1) / 2, sound.getFrequency() * 0.8f);
                return;
            }
            if (id == 1003) { // a door, which plays its own sounds now
                Bridge.sound(name, "minecraft:block.wooden_door.open", "block", x + 0.5, y + 0.5, z + 0.5, 1, 1);
                return;
            }
            JsonObject m = Bridge.tell(BridgeWorld.this, "level_event");
            m.addProperty("id", id == 1004 ? 1009 : id);
            m.add("at", Bridge.array(x, y, z));
            m.addProperty("data", data);
        }

        @Override
        public void destroyBlockPartially(int breaker, int x, int y, int z, int progress) {
        }

        @Override
        public void onStaticEntitiesChanged() {
        }
    }

    // --- what the players near see of the block entities ---

    /** Blocks whose block entities may have news for the players near. */
    private final Set<At> updated = new LinkedHashSet<>();

    private static final class Watched extends PlayerManager {
        private final BridgeWorld bridged;
        private final Map<Long, PlayerInstance> all = new HashMap<>();

        Watched(BridgeWorld world) {
            super(world);
            bridged = world;
        }

        @Override
        public void updatePlayerInstances() {
            List<At> news = new ArrayList<>(bridged.updated);
            bridged.updated.clear();
            for (At pos : news) {
                TileEntity entity = bridged.chunk(pos.x() >> 4, pos.z() >> 4).tile(pos);
                PlayerInstance watching = entity == null ? null : getPlayerInstance(pos.x() >> 4, pos.z() >> 4, false);
                Packet packet = watching == null ? null : entity.getDescriptionPacket();
                if (packet != null) {
                    watching.playersWatchingChunk.forEach(p -> ((EntityPlayerMP) p).playerNetServerHandler.sendPacket(packet));
                }
            }
        }

        @Override
        @SuppressWarnings("unchecked")
        public PlayerInstance getPlayerInstance(int x, int z, boolean create) {
            PlayerInstance watching = all.computeIfAbsent(Chunks.key(x, z), k -> new PlayerInstance(x, z));
            for (Object one : bridged.playerEntities) {
                EntityPlayerMP player = (EntityPlayerMP) one;
                boolean near = near(player, x, z);
                if (near && !watching.playersWatchingChunk.contains(player)) {
                    watching.playersWatchingChunk.add(player);
                    MinecraftForge.EVENT_BUS.post(new ChunkWatchEvent.Watch(new ChunkCoordIntPair(x, z), player));
                } else if (!near) {
                    watching.playersWatchingChunk.remove(player);
                }
            }
            watching.playersWatchingChunk.removeIf(p -> !bridged.playerEntities.contains(p));
            return create || !watching.playersWatchingChunk.isEmpty() ? watching : null;
        }

        @Override
        public boolean func_152621_a(int x, int z) {
            return bridged.playerEntities.stream().anyMatch(p -> near((EntityPlayer) p, x, z));
        }

        @Override
        public boolean isPlayerWatchingChunk(EntityPlayerMP player, int x, int z) {
            return player.worldObj == bridged && near(player, x, z);
        }

        @Override
        public void markBlockForUpdate(int x, int y, int z) {
            bridged.updated.add(new At(x, y, z));
        }

        @Override
        public void addPlayer(EntityPlayerMP player) {
        }

        @Override
        public void removePlayer(EntityPlayerMP player) {
        }

        @Override
        public void updateMountedMovingPlayer(EntityPlayerMP player) {
        }

        @Override
        public void func_152622_a(int radius) {
        }
    }

    private static final class Chunks extends ChunkProviderServer {
        private final Map<Long, BridgeChunk> chunks = new HashMap<>();
        private final BridgeWorld world;

        Chunks(BridgeWorld world, IChunkLoader loader, IChunkProvider generator) {
            super(world, loader, generator);
            this.world = world;
        }

        static long key(int x, int z) {
            // Mixed: a boxed Long's own hash (x ^ z) collides on diagonals.
            return (x * 0x9E3779B97F4A7C15L) ^ (z & 0xFFFFFFFFL);
        }

        BridgeChunk chunk(int x, int z) {
            BridgeChunk chunk = chunks.get(key(x, z));
            if (chunk == null) {
                chunk = new BridgeChunk(world, x, z);
                chunks.put(key(x, z), chunk);
                NBTTagList saved = world.stored == null ? null : world.stored.remove(key(x, z));
                if (saved != null) {
                    world.load(chunk, saved);
                }
                MinecraftForge.EVENT_BUS.post(new net.minecraftforge.event.world.ChunkEvent.Load(chunk));
            }
            return chunk;
        }

        @Override
        public Chunk loadChunk(int x, int z) {
            return chunk(x, z);
        }

        @Override
        public Chunk loadChunk(int x, int z, Runnable after) {
            if (after != null) {
                after.run();
            }
            return chunk(x, z);
        }

        @Override
        public Chunk provideChunk(int x, int z) {
            return chunk(x, z);
        }

        @Override
        public boolean chunkExists(int x, int z) {
            return chunk(x, z).there();
        }

        @Override
        public void dropChunk(int x, int z) {
        }

        @Override
        public void populate(IChunkProvider from, int x, int z) {
        }

        @Override
        public boolean saveChunks(boolean all, IProgressUpdate progress) {
            return true;
        }

        @Override
        public boolean unloadQueuedChunks() {
            return false;
        }
    }
}
