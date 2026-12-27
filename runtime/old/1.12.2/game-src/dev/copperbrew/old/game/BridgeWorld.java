package dev.copperbrew.old.game;

import com.google.common.base.Predicate;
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
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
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
import net.minecraft.server.management.PlayerChunkMap;
import net.minecraft.server.management.PlayerChunkMapEntry;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.util.ITickable;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IWorldEventListener;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.IChunkLoader;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.IChunkGenerator;
import net.minecraft.world.storage.ISaveHandler;
import net.minecraft.world.storage.WorldInfo;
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

    BridgeWorld(MinecraftServer server, ISaveHandler saves, WorldInfo info, int dimension, Profiler profiler) {
        super(server, saves, info, dimension, profiler);
        name = BridgeServer.name(dimension);
        init();
        playerChunkMap = new Watched(this);
        addEventListener(new Told());
    }

    /** As {@code WorldServerMulti}: every dimension shares the surface's loot tables, advancements and saved data. */
    @Override
    public net.minecraft.world.World init() {
        BridgeWorld surface = provider.getDimension() == 0 ? null : BridgeServer.world(0);
        if (surface == null) {
            return super.init();
        }
        mapStorage = surface.mapStorage;
        worldScoreboard = surface.worldScoreboard;
        lootTable = surface.lootTable;
        advancementManager = surface.advancementManager;
        String kept = net.minecraft.village.VillageCollection.fileNameForProvider(provider);
        villageCollection = (net.minecraft.village.VillageCollection) perWorldStorage.getOrLoadData(net.minecraft.village.VillageCollection.class, kept);
        if (villageCollection == null) {
            villageCollection = new net.minecraft.village.VillageCollection(this);
            perWorldStorage.setData(kept, villageCollection);
        } else {
            villageCollection.setWorldsForAll(this);
        }
        initCapabilities();
        return this;
    }

    @Override
    public IChunkProvider createChunkProvider() {
        return new Chunks(this, saveHandler.getChunkLoader(provider), provider.createChunkGenerator());
    }

    // --- blocks ---

    /** The flags of the write being made, for the chunk that passes it on. */
    int flags = 3;

    @Override
    public boolean setBlockState(BlockPos pos, IBlockState state, int flags) {
        int outer = this.flags;
        this.flags = flags;
        try {
            return super.setBlockState(pos, state, flags);
        } finally {
            this.flags = outer;
        }
    }

    /** Horizon tells the neighbours, and the players. */
    @Override
    public void markAndNotifyBlock(BlockPos pos, Chunk chunk, IBlockState old, IBlockState now, int flags) {
        updated.add(pos.toImmutable());
    }

    @Override
    public boolean checkLightFor(net.minecraft.world.EnumSkyBlock kind, BlockPos pos) {
        return true;
    }

    @Override
    public boolean isChunkLoaded(int x, int z, boolean allowEmpty) {
        return chunk(x, z).there();
    }

    /** The block as it is seen, which Horizon keeps: connections to its neighbours and the like, which this game works out each time. */
    IBlockState actual(BlockPos pos, IBlockState state) {
        try {
            IBlockState actual = state.getActualState(this, pos);
            return Names.of(actual) != null ? actual : state;
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("the look of " + state, e);
            return state;
        }
    }

    /** Whether Horizon has that chunk loaded. */
    boolean loaded(int x, int z) {
        return chunk(x, z).there();
    }

    private static final Map<Block, Boolean> VARIES = new IdentityHashMap<>();

    /** What the block looks like may have changed: Horizon keeps the new look. */
    void refresh(BlockPos pos) {
        IBlockState state = getBlockState(pos);
        if (!VARIES.computeIfAbsent(state.getBlock(), b -> !Names.vanilla(b.getRegistryName()) && Export.overrides(b, Block.class, "func_176221_a"))) {
            return;
        }
        IBlockState actual = actual(pos, state);
        String now = Names.of(actual);
        String then = Ops.get(this, pos);
        if (then != null && !then.equals(now) && Names.stored(Names.state(then)) == state) {
            Ops.set(this, pos, actual, 2 | 16);
        }
    }

    void pretend(BlockPos pos, IBlockState state) {
        chunk(pos.getX() >> 4, pos.getZ() >> 4).pretend(pos, Names.stored(state));
    }

    /** A player broke the block, which Horizon is about to take away: what it leaves is the mod's to say. */
    void broken(BlockPos pos, IBlockState state, BridgePlayer player) {
        TileEntity entity = getTileEntity(pos);
        state.getBlock().onBlockHarvested(this, pos, state, player);
        if (!player.capabilities.isCreativeMode && state.getBlock().canHarvestBlock(this, pos, player)) {
            state.getBlock().harvestBlock(this, player, pos, state, entity, player.getHeldItemMainhand());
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
            if (chunk != null && !chunk.tileEntities.isEmpty()) {
                stored.put(Chunks.key(at[0], at[1]), saved(chunk));
                for (TileEntity entity : new ArrayList<>(chunk.tileEntities.values())) {
                    entity.onChunkUnload();
                    loadedTileEntityList.remove(entity);
                    tickableTileEntities.remove(entity);
                }
            }
        }
        kept = true;
    }

    void release() {
        kept = false;
    }

    private final Map<BlockPos, int[]> lights = new HashMap<>();
    private int lit;

    int[] light(BlockPos pos) {
        if (lit != epoch) {
            lights.clear();
            lit = epoch;
        }
        return lights.computeIfAbsent(pos.toImmutable(), p -> Ops.light(this, p));
    }

    @Override
    public void scheduleUpdate(BlockPos pos, Block block, int delay) {
        updateBlockTick(pos, block, delay, 0);
    }

    @Override
    public void scheduleBlockUpdate(BlockPos pos, Block block, int delay, int priority) {
        updateBlockTick(pos, block, delay, priority);
    }

    @Override
    public void updateBlockTick(BlockPos pos, Block block, int delay, int priority) {
        Ops.schedule(this, pos, block, Math.max(1, delay));
    }

    @Override
    public boolean isBlockTickPending(BlockPos pos, Block block) {
        return false;
    }

    @Override
    public boolean isUpdateScheduled(BlockPos pos, Block block) {
        return false;
    }

    @Override
    public void markChunkDirty(BlockPos pos, TileEntity entity) {
    }

    // --- time ---

    void moved(JsonObject request) {
        if (request.has("game_time")) {
            worldInfo.setWorldTotalTime(request.get("game_time").getAsLong());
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
    private final Map<TileEntity, IBlockState> owners = new IdentityHashMap<>();
    /** The block entities of chunks not in use, by chunk. */
    private final Map<Long, NBTTagList> stored = new LinkedHashMap<>();

    /** Those whose block is being broken: its code still asks for them. */
    private final java.util.Set<TileEntity> breaking = java.util.Collections.newSetFromMap(new IdentityHashMap<>());

    /** Whether the block entity's block is still there; if not it goes, with what its block does when broken. */
    boolean check(TileEntity entity, IBlockState now) {
        IBlockState then = owners.get(entity);
        if (then == null || now.getBlock() == then.getBlock()) {
            if (now.getBlock().hasTileEntity(now)) {
                owners.put(entity, now);
                return true;
            }
            then = now;
        }
        if (!breaking.add(entity)) {
            return true;
        }
        owners.remove(entity);
        try {
            BridgeChunk chunk = chunk(entity.getPos().getX() >> 4, entity.getPos().getZ() >> 4);
            chunk.tileEntities.put(entity.getPos(), entity);
            then.getBlock().breakBlock(this, entity.getPos(), then);
        } catch (RuntimeException | LinkageError e) {
            Bridge.once("breaking " + then, e);
        } finally {
            breaking.remove(entity);
        }
        if (!entity.isInvalid()) {
            entity.invalidate();
        }
        BridgeChunk chunk = chunk(entity.getPos().getX() >> 4, entity.getPos().getZ() >> 4);
        if (chunk.tileEntities.get(entity.getPos()) == entity) {
            chunk.tileEntities.remove(entity.getPos());
        }
        loadedTileEntityList.remove(entity);
        tickableTileEntities.remove(entity);
        updated.add(entity.getPos());
        return false;
    }

    static boolean near(EntityPlayer player, int chunkX, int chunkZ) {
        return Math.abs(player.posX - (chunkX * 16 + 8)) < NEAR && Math.abs(player.posZ - (chunkZ * 16 + 8)) < NEAR;
    }

    /** The mods' block entities near the players tick. */
    void tickTiles(List<BlockPos> made, List<BridgePlayer> players) {
        for (long key : stored.keySet().stream().mapToLong(k -> k).toArray()) {
            NBTTagCompound first = stored.get(key).getCompoundTagAt(0);
            int x = first.getInteger("x") >> 4;
            int z = first.getInteger("z") >> 4;
            if (players.stream().anyMatch(p -> near(p, x, z))) {
                chunk(x, z);
            }
        }
        made.forEach(this::getTileEntity);
        for (TileEntity entity : new ArrayList<>(loadedTileEntityList)) {
            BlockPos pos = entity.getPos();
            if (entity.isInvalid()) {
                loadedTileEntityList.remove(entity);
                tickableTileEntities.remove(entity);
                owners.remove(entity);
                continue;
            }
            if (!isPlayerNear(players, pos) || !chunk(pos.getX() >> 4, pos.getZ() >> 4).there() || !check(entity, getBlockState(pos))) {
                continue;
            }
            if (entity instanceof ITickable) {
                try {
                    ((ITickable) entity).update();
                } catch (RuntimeException | LinkageError e) {
                    Bridge.once("the tick of " + entity.getClass().getName(), e);
                }
            }
        }
    }

    private static boolean isPlayerNear(List<BridgePlayer> players, BlockPos pos) {
        for (BridgePlayer player : players) {
            if (near(player, pos.getX() >> 4, pos.getZ() >> 4)) {
                return true;
            }
        }
        return false;
    }

    private static NBTTagList saved(BridgeChunk chunk) {
        NBTTagList out = new NBTTagList();
        for (TileEntity entity : chunk.tileEntities.values()) {
            try {
                if (!entity.isInvalid()) {
                    out.appendTag(entity.writeToNBT(new NBTTagCompound()));
                }
            } catch (RuntimeException | LinkageError e) {
                Bridge.problem(e);
            }
        }
        return out;
    }

    private void load(BridgeChunk chunk, NBTTagList saved) {
        for (int i = 0; i < saved.tagCount(); i++) {
            TileEntity entity = TileEntity.create(this, saved.getCompoundTagAt(i));
            if (entity != null) {
                chunk.addTileEntity(entity.getPos(), entity);
                addTileEntity(entity);
                entity.onLoad();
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
            saved(chunk).forEach(out::appendTag);
        }
        ((Chunks) chunkProvider).chunks.clear();
        loadedTileEntityList.clear();
        tickableTileEntities.clear();
        owners.clear();
        return out;
    }

    /** Whether it is a mod's dimension, asked for each block by what works out biomes. */
    private boolean own() {
        if (own == null) {
            boolean is = Dimensions.own(provider.getDimension());
            if (name == null) {
                return is; // still being made
            }
            own = is;
        }
        return own;
    }

    private Boolean own;

    /** A chunk and those around it are read again when next asked for. */
    void forget(int x, int z) {
        for (int i = 0; i < 25; i++) {
            BridgeChunk chunk = ((Chunks) chunkProvider).chunks.get(Chunks.key(x + i % 5 - 2, z + i / 5 - 2));
            if (chunk != null) {
                chunk.forget();
            }
        }
    }

    /** That of the chunk being made; at other times Horizon does not say, and plains stands in. */
    @Override
    public net.minecraft.world.biome.Biome getBiome(BlockPos pos) {
        return Generation.biome != null ? Generation.biome
                : own() ? provider.getBiomeProvider().getBiome(pos) : net.minecraft.init.Biomes.PLAINS;
    }

    @Override
    public net.minecraft.world.biome.Biome getBiomeForCoordsBody(BlockPos pos) {
        return getBiome(pos);
    }

    void readTiles(File file) throws IOException {
        if (file.exists()) {
            try (InputStream in = new FileInputStream(file)) {
                NBTTagList chunks = CompressedStreamTools.readCompressed(in).getTagList("chunks", 9);
                for (int i = 0; i < chunks.tagCount(); i++) {
                    NBTTagList one = (NBTTagList) chunks.get(i);
                    if (!one.isEmpty()) {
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
            if (!saved.isEmpty()) {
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
        written = chunks.copy();
    }

    /** A vanilla block's container as this request found it: what is in it, as Horizon has it, and as the mods see it. */
    private record Vanilla(TileEntity entity, IBlockState state, String then) {
    }

    private final Map<BlockPos, Vanilla> vanilla = new LinkedHashMap<>();
    private int vanillaRead;

    TileEntity vanilla(BlockPos pos, IBlockState state) {
        if (!state.getBlock().hasTileEntity(state)) {
            return null;
        }
        if (vanillaRead != epoch) {
            vanilla.clear();
            vanillaRead = epoch;
        }
        Vanilla known = vanilla.get(pos);
        if (known == null || known.state != state) {
            TileEntity entity = state.getBlock().createTileEntity(this, state);
            if (entity == null) {
                return null;
            }
            entity.setWorld(this);
            entity.setPos(pos.toImmutable());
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
            vanilla.put(pos.toImmutable(), known);
        }
        return known.entity;
    }

    private static String contents(TileEntity entity) {
        StringBuilder out = new StringBuilder("[");
        if (entity instanceof IInventory inventory) {
            for (int i = 0; i < inventory.getSizeInventory(); i++) {
                ItemStack stack = inventory.getStackInSlot(i);
                if (!stack.isEmpty()) {
                    NBTTagCompound item = Names.write(stack);
                    item.setByte("Slot", (byte) i);
                    out.append(out.length() > 1 ? "," : "").append(item);
                }
            }
        }
        return out.append("]").toString();
    }

    /** What the mods' code put in and took out of vanilla's containers goes to Horizon's. */
    void sendVanilla() {
        for (Map.Entry<BlockPos, Vanilla> e : vanilla.entrySet()) {
            Vanilla was = e.getValue();
            String now = contents(was.entity);
            if (!now.equals(was.then)) {
                JsonObject m = Bridge.tell(this, "block_data");
                String block = Names.of(was.state);
                m.addProperty("block", block.indexOf('[') < 0 ? block : block.substring(0, block.indexOf('[')));
                m.add("at", Ops.array(e.getKey()));
                m.addProperty("nbt", "{Items:" + now + "}");
                e.setValue(new Vanilla(was.entity, was.state, now));
            }
        }
    }

    // --- entities: the players, the mods' creatures and Horizon's own nearby ---

    private List<Entity> here() {
        List<Entity> out = new ArrayList<>(playerEntities);
        out.addAll(Creatures.all(this));
        out.addAll(Neighbours.known(this));
        return out;
    }

    @Override
    public List<Entity> getEntitiesInAABBexcluding(Entity but, AxisAlignedBB box, Predicate<? super Entity> which) {
        List<Entity> out = here();
        out.removeIf(e -> e == but || e.isDead || !e.getEntityBoundingBox().intersects(box) || which != null && !which.apply(e));
        return out;
    }

    @Override
    public <T extends Entity> List<T> getEntitiesWithinAABB(Class<? extends T> type, AxisAlignedBB box, Predicate<? super T> which) {
        List<T> out = getEntities(type, which);
        out.removeIf(e -> !e.getEntityBoundingBox().intersects(box));
        return out;
    }

    @Override
    public <T extends Entity> List<T> getEntities(Class<? extends T> type, Predicate<? super T> which) {
        List<T> out = new ArrayList<>();
        for (Entity e : here()) {
            if (type.isInstance(e) && !e.isDead && (which == null || which.apply(type.cast(e)))) {
                out.add(type.cast(e));
            }
        }
        return out;
    }

    @Override
    public Entity getEntityByID(int id) {
        return here().stream().filter(e -> e.getEntityId() == id).findFirst().orElse(null);
    }

    @Override
    public Entity getEntityFromUuid(UUID uuid) {
        return here().stream().filter(e -> e.getUniqueID().equals(uuid)).findFirst().orElse(null);
    }

    @Override
    public boolean spawnEntity(Entity entity) {
        if (entity instanceof EntityPlayer) {
            return super.spawnEntity(entity);
        }
        if (entity == null || entity.isDead || MinecraftForge.EVENT_BUS.post(new EntityJoinWorldEvent(entity, this)) && !entity.forceSpawn) {
            return false;
        }
        Neighbours.summon(this, entity);
        return true;
    }

    @Override
    public void loadEntities(Collection<Entity> entities) {
        entities.forEach(this::spawnEntity);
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

    @Override
    public void spawnParticle(EntityPlayerMP to, EnumParticleTypes type, boolean far, double x, double y, double z, int count,
            double spreadX, double spreadY, double spreadZ, double speed, int... more) {
        spawnParticle(type, far, x, y, z, count, spreadX, spreadY, spreadZ, speed, more);
    }

    @Override
    public void spawnParticle(EnumParticleTypes type, boolean far, double x, double y, double z, int count,
            double spreadX, double spreadY, double spreadZ, double speed, int... more) {
        String particle = Names.particle(type, more);
        if (particle != null) {
            JsonObject m = Bridge.tell(this, "particle");
            m.addProperty("particle", particle);
            m.add("at", Bridge.array(x, y, z));
            m.add("spread", Bridge.array(spreadX, spreadY, spreadZ));
            m.addProperty("speed", speed);
            m.addProperty("count", count);
            m.addProperty("force", far);
        }
    }

    /** What this world would tell the players' games. */
    private final class Told implements IWorldEventListener {
        @Override
        public void notifyBlockUpdate(World world, BlockPos pos, IBlockState old, IBlockState now, int flags) {
            updated.add(pos.toImmutable());
            refresh(pos);
        }

        @Override
        public void notifyLightSet(BlockPos pos) {
        }

        @Override
        public void markBlockRangeForRenderUpdate(int x0, int y0, int z0, int x1, int y1, int z1) {
        }

        @Override
        public void playSoundToAllNearExcept(EntityPlayer but, SoundEvent sound, SoundCategory category, double x, double y, double z, float volume, float pitch) {
            Ops.sound(name, sound, category, x, y, z, volume, pitch);
        }

        @Override
        public void playRecord(SoundEvent sound, BlockPos pos) {
        }

        @Override
        public void spawnParticle(int id, boolean far, double x, double y, double z, double vx, double vy, double vz, int... more) {
            BridgeWorld.this.spawnParticle(EnumParticleTypes.getParticleFromId(id), far, x, y, z, 0, vx, vy, vz, 1.0, more);
        }

        @Override
        public void spawnParticle(int id, boolean far, boolean always, double x, double y, double z, double vx, double vy, double vz, int... more) {
            spawnParticle(id, far, x, y, z, vx, vy, vz, more);
        }

        @Override
        public void onEntityAdded(Entity entity) {
        }

        @Override
        public void onEntityRemoved(Entity entity) {
        }

        @Override
        public void broadcastSound(int id, BlockPos pos, int data) {
            playEvent(null, id, pos, data);
        }

        @Override
        public void playEvent(EntityPlayer but, int id, BlockPos pos, int data) {
            if (id == 2001) { // a block broken: its number then and now differ, so its own sound
                IBlockState state = Block.getStateById(data);
                var sound = state.getBlock().getSoundType(state, BridgeWorld.this, pos, null);
                Ops.sound(name, sound.getBreakSound(), SoundCategory.BLOCKS, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
                        (sound.getVolume() + 1) / 2, sound.getPitch() * 0.8f);
                return;
            }
            JsonObject m = Bridge.tell(BridgeWorld.this, "level_event");
            m.addProperty("id", id);
            m.add("at", Ops.array(pos));
            m.addProperty("data", data);
        }

        @Override
        public void sendBlockBreakProgress(int breaker, BlockPos pos, int progress) {
        }
    }

    // --- what the players near see of the block entities ---

    /** Blocks whose block entities may have news for the players near. */
    private final Set<BlockPos> updated = new LinkedHashSet<>();

    private static final class Watched extends PlayerChunkMap {
        private final BridgeWorld bridged;

        Watched(BridgeWorld world) {
            super(world);
            bridged = world;
        }

        @Override
        public void tick() {
            List<BlockPos> all = new ArrayList<>(bridged.updated);
            bridged.updated.clear();
            for (BlockPos pos : all) {
                TileEntity entity = bridged.chunk(pos.getX() >> 4, pos.getZ() >> 4).tileEntities.get(pos);
                PlayerChunkMapEntry entry = entity == null ? null : getEntry(pos.getX() >> 4, pos.getZ() >> 4);
                Packet<?> packet = entry == null ? null : entity.getUpdatePacket();
                if (packet != null) {
                    entry.players.forEach(p -> p.connection.sendPacket(packet));
                }
            }
        }

        @Override
        public PlayerChunkMapEntry getEntry(int x, int z) {
            PlayerChunkMapEntry entry = entryMap.computeIfAbsent(getIndex(x, z), k -> new PlayerChunkMapEntry(this, x, z));
            entry.sentToPlayers = true;
            for (EntityPlayer player : bridged.playerEntities) {
                boolean near = near(player, x, z);
                if (near && !entry.players.contains(player)) {
                    entry.players.add((EntityPlayerMP) player);
                    MinecraftForge.EVENT_BUS.post(new ChunkWatchEvent.Watch(entry.getChunk(), (EntityPlayerMP) player));
                } else if (!near) {
                    entry.players.remove(player);
                }
            }
            entry.players.removeIf(p -> !bridged.playerEntities.contains(p));
            return entry.players.isEmpty() ? null : entry;
        }

        @Override
        public PlayerChunkMapEntry getOrCreateEntry(int x, int z) {
            return getEntry(x, z);
        }

        @Override
        public boolean contains(int x, int z) {
            return bridged.playerEntities.stream().anyMatch(p -> near(p, x, z));
        }

        @Override
        public boolean isPlayerWatchingChunk(EntityPlayerMP player, int x, int z) {
            return player.world == bridged && near(player, x, z);
        }

        @Override
        public void markBlockForUpdate(BlockPos pos) {
            bridged.updated.add(pos.toImmutable());
        }

        @Override
        public void addPlayer(EntityPlayerMP player) {
        }

        @Override
        public void removePlayer(EntityPlayerMP player) {
        }

        @Override
        public void updateMovingPlayer(EntityPlayerMP player) {
        }

        @Override
        public void setPlayerViewRadius(int radius) {
        }
    }

    private static final class Chunks extends ChunkProviderServer {
        private final Map<Long, BridgeChunk> chunks = new HashMap<>();
        private final BridgeWorld world;

        Chunks(BridgeWorld world, IChunkLoader loader, IChunkGenerator generator) {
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
        public Chunk getLoadedChunk(int x, int z) {
            BridgeChunk chunk = chunk(x, z);
            return chunk.there() ? chunk : null;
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
        public boolean isChunkGeneratedAt(int x, int z) {
            return chunk(x, z).there();
        }

        @Override
        public void queueUnload(Chunk chunk) {
        }

        @Override
        public boolean saveChunks(boolean all) {
            return true;
        }

        @Override
        public boolean tick() {
            return false;
        }
    }
}
