package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.AABB;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;

/**
 * The mods' entities: creatures, and what is not alive (a thrown spell, a machine's moving part, a
 * vehicle). Horizon has a body for each one, a copy of a vanilla mob with its own AI switched off;
 * the entity's own code runs here, on a twin of the mod's class, and decides where the body goes,
 * what it does and when it dies.
 */
public final class BridgeCreatures {
    private BridgeCreatures() {
    }

    private static final boolean DEBUG = Boolean.getBoolean("copperbrew.debug.creatures");
    private static int debugged;

    /** The twins, by UUID (the body's in Horizon), and the Horizon entity id each body has. */
    private static final Map<UUID, Entity> TWINS = new HashMap<>();
    private static final Map<UUID, Integer> BODIES = new HashMap<>();
    private static final Map<UUID, String> DIMENSION = new HashMap<>();

    /** The players of the dimension being ticked, as the twins see them. */
    private static List<BridgePlayer> players = List.of();

    static List<BridgePlayer> players() {
        return players;
    }

    /** Every twin, player and Horizon entity near them, as the mods' searches for entities see them. */
    static List<Entity> all() {
        List<Entity> out = new ArrayList<>(TWINS.values());
        out.addAll(players);
        out.addAll(BridgeNeighbours.all());
        Bridge.born().stream().filter(item -> !item.isRemoved()).forEach(out::add);
        return out;
    }

    static Entity byUuid(UUID uuid) {
        Entity twin = TWINS.get(uuid);
        if (twin != null) {
            return twin;
        }
        for (BridgePlayer p : players) {
            if (p.getUUID().equals(uuid)) {
                return p;
            }
        }
        for (Entity e : BridgeNeighbours.all()) {
            if (e.getUUID().equals(uuid)) {
                return e;
            }
        }
        return null;
    }

    static Entity byId(int id) {
        for (Entity e : all()) {
            if (e.getId() == id) {
                return e;
            }
        }
        return null;
    }

    static void forEachIn(AABB box, java.util.function.Consumer<Entity> consumer) {
        for (Entity e : all()) {
            if (e.getBoundingBox().intersects(box)) {
                consumer.accept(e);
            }
        }
    }

    /**
     * A mod's entity added by the mods' code (a boss's minions, a spell cast): it is the twin of the
     * body Horizon summons with its UUID. One of a vanilla class (a mod's boat) is Horizon's own.
     */
    static boolean adopt(Entity entity, net.minecraft.world.level.Level level) {
        if (!"minecraft".equals(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).getNamespace())
                && (entity instanceof LivingEntity || BridgeEntities.vanillaOf(entity, level) == null)) {
            if (!hasId(entity)) {
                entity.setId(entity.level().getNextEntityId());
            }
            TWINS.put(entity.getUUID(), entity);
            inWorld(entity, true);
            return true;
        }
        return false;
    }

    /**
     * Tells an entity it is in the world, or no longer, as Forge and NeoForge do: a mod asks
     * {@code isAddedToWorld()} before it adds a creature's parts again. Fabric has no such calls.
     */
    private static void inWorld(Entity entity, boolean in) {
        if (entity == null) {
            return;
        }
        for (String name : in ? new String[] {"onAddedToLevel", "onAddedToWorld"} : new String[] {"onRemovedFromLevel", "onRemovedFromWorld"}) {
            try {
                entity.getClass().getMethod(name).invoke(entity);
                return;
            } catch (NoSuchMethodException next) {
                // another version's name
            } catch (ReflectiveOperationException | LinkageError e) {
                System.err.println("Copperbrew: " + name + " of " + entity.getClass().getName() + ": " + (e.getCause() == null ? e : e.getCause()));
                return;
            }
        }
    }

    /** The mod creature whose body in Horizon has this entity id, or null. */
    static Entity twin(int body) {
        for (var e : BODIES.entrySet()) {
            if (e.getValue() == body) {
                return TWINS.get(e.getKey());
            }
        }
        return null;
    }

    /**
     * One server tick of the creatures of one dimension: {@code creatures} are the bodies Horizon
     * ticked ({@code id}, {@code uuid}, {@code type}, {@code pos}, {@code rot}, {@code fresh}),
     * {@code hurts} the hits their bodies took, {@code gone} the bodies that left the world. Each
     * twin ticks by its own code; the answer says where each body goes and how it looks.
     */
    static void tick(Bridge bridge, BridgeLevel level, JsonObject request, JsonObject done, List<BridgePlayer> inDimension) {
        players = inDimension;
        level.ticked(request);
        String dim = request.get("dim").getAsString();
        for (JsonElement g : request.getAsJsonArray("gone")) {
            UUID uuid = UUID.fromString(g.getAsString());
            inWorld(TWINS.remove(uuid), false);
            BODIES.remove(uuid);
            DIMENSION.remove(uuid);
            Mirrors.gone(uuid);
        }
        List<Entity> ticking = new ArrayList<>();
        bridge.lights.learn(request);
        for (JsonElement e : request.getAsJsonArray("creatures")) {
            JsonObject c = e.getAsJsonObject();
            UUID uuid = UUID.fromString(c.get("uuid").getAsString());
            Entity twin = TWINS.get(uuid);
            JsonArray pos = c.getAsJsonArray("pos");
            double x = pos.get(0).getAsDouble(), y = pos.get(1).getAsDouble(), z = pos.get(2).getAsDouble();
            if (twin == null) {
                var type = BuiltInRegistries.ENTITY_TYPE.getValue(net.minecraft.resources.Identifier.parse(c.get("type").getAsString()));
                boolean fresh = c.get("fresh").getAsBoolean();
                Entity made = type.create(level, fresh ? EntitySpawnReason.NATURAL : EntitySpawnReason.LOAD);
                if (made == null) {
                    bridge.problem("creature " + c.get("type").getAsString() + " could not be made");
                    continue;
                }
                twin = made;
                if ((c.has("saved") || c.has("nbt") && c.get("nbt").isJsonObject()) && !fresh) {
                    // The twin as it was saved with its body: its health, gear, goals' state.
                    try {
                        var tag = !c.has("saved") ? (net.minecraft.nbt.CompoundTag) BridgeNeighbours.tag(c.get("nbt"))
                                : net.minecraft.nbt.NbtIo.read(new java.io.DataInputStream(new java.io.ByteArrayInputStream(
                                java.util.Base64.getDecoder().decode(c.get("saved").getAsString()))));
                        twin.load(net.minecraft.world.level.storage.TagValueInput.create(
                                net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess(), tag));
                    } catch (java.io.IOException | RuntimeException ex) {
                        bridge.problem(ex);
                    }
                }
                twin.setUUID(uuid);
                // Its number is its body's: the mods' code and Horizon name it alike.
                twin.setId(c.get("id").getAsInt());
                JsonArray rot = c.getAsJsonArray("rot");
                twin.snapTo(x, y, z, rot.get(0).getAsFloat(), rot.get(1).getAsFloat());
                if (fresh && twin instanceof Mob mob) {
                    try {
                        mob.finalizeSpawn(level, level.getCurrentDifficultyAt(twin.blockPosition()), EntitySpawnReason.NATURAL, null);
                    } catch (RuntimeException ex) {
                        bridge.problem(ex);
                    }
                }
                TWINS.put(uuid, twin);
                inWorld(twin, true);
            }
            BODIES.put(uuid, c.get("id").getAsInt());
            DIMENSION.put(uuid, dim);
            ticking.add(twin);
        }
        // Who got on or off a body by Horizon's own doing (sneaking off, a command).
        for (JsonElement e : request.getAsJsonArray("rides")) {
            JsonObject ride = e.getAsJsonObject();
            Entity rider = byId(ride.get("rider").getAsInt());
            Entity vehicle = twin(ride.get("vehicle").getAsInt());
            if (rider == null || vehicle == null) {
                continue;
            }
            try {
                String what = ride.get("what").getAsString();
                if (what.equals("inventory")) {
                    if (me(vehicle) != null) {
                        me(vehicle).sendOpenInventory();
                    }
                } else if (what.equals("on")) {
                    rider.startRiding(vehicle, true, false);
                } else if (rider.getVehicle() == vehicle) {
                    rider.stopRiding();
                }
            } catch (RuntimeException | LinkageError ex) {
                bridge.problem(ex);
            }
        }
        for (JsonElement h : request.getAsJsonArray("hurts")) {
            JsonObject hit = h.getAsJsonObject();
            Entity twin = TWINS.get(UUID.fromString(hit.get("uuid").getAsString()));
            if (twin == null || dying(twin)) {
                continue;
            }
            Entity attacker = hit.has("attacker") && !hit.get("attacker").isJsonNull()
                    ? byUuid(UUID.fromString(hit.get("attacker").getAsString())) : null;
            try {
                if (hit.get("type").getAsString().equals("minecraft:generic_kill")) { // the command
                    twin.kill(level);
                    continue;
                }
                twin.hurtServer(level, damage(level, hit.get("type").getAsString(), attacker), hit.get("amount").getAsFloat());
            } catch (RuntimeException ex) {
                bridge.problem(ex);
            }
        }
        JsonArray out = new JsonArray();
        for (Entity twin : ticking) {
            if (!twin.isRemoved()) {
                try {
                    twin.setOldPosAndRot();
                    twin.tickCount++;
                    if (twin.isPassenger()) {
                        twin.rideTick();
                    } else {
                        twin.tick();
                    }
                } catch (RuntimeException | LinkageError ex) {
                    bridge.problem(ex);
                }
            }
            if (DEBUG && twin instanceof Mob mob && twin.tickCount % 100 == 0 && !players.isEmpty()) {
                BridgePlayer p = players.get(0);
                StringBuilder goals = new StringBuilder();
                bridge.problem("debug creature " + twin.getType().builtInRegistryHolder().key().identifier() + " target=" + mob.getTarget()
                        + " dist=" + twin.distanceTo(p) + " creative=" + p.isCreative() + " goals=" + goals);
            }
            Entity shown = !twin.isRemoved() && Mirrors.rider(twin) != null ? Mirrors.tick(twin) : null;
            JsonObject r = new JsonObject();
            r.addProperty("id", BODIES.get(twin.getUUID()));
            if (!twin.isRemoved() && twin.isVehicle()) {
                JsonArray riders = new JsonArray();
                twin.getPassengers().forEach(p -> riders.add(p.getId()));
                r.add("riders", riders);
                if (me(twin) != null && net.minecraft.client.Minecraft.getInstance().gameMode.isServerControlledInventory()) {
                    r.addProperty("inventory", me(twin).getId());
                }
            }
            JsonArray at = new JsonArray();
            at.add(twin.getX());
            at.add(twin.getY());
            at.add(twin.getZ());
            r.add("pos", at);
            r.addProperty("yaw", twin.getYRot());
            r.addProperty("pitch", twin.getXRot());
            r.addProperty("head", twin instanceof LivingEntity ? twin.getYHeadRot() : twin.getYRot());
            if (twin instanceof LivingEntity living) {
                r.addProperty("health", living.getHealth());
            }
            if (twin.isRemoved()) {
                BridgeModels.pose(twin, r);
            } else if (shown != null || seen(twin)) {
                BridgeModels.pose(shown != null ? shown : Mirrors.tick(twin), r);
            }
            for (String note; (note = BridgeModels.NOTES.poll()) != null; ) {
                bridge.problem(note);
            }
            // Every 100 ticks (spread over the twins), its save goes with its body.
            if ((twin.tickCount + twin.getId()) % 100 == 0 && !twin.isRemoved() && !dying(twin)) {
                String saved = save(twin, level);
                if (saved != null) {
                    r.addProperty("saved", saved);
                }
            }
            if (dying(twin)) {
                r.addProperty("dead", true);
            } else if (twin.isRemoved()) {
                r.addProperty("gone", true);
            }
            if (twin.isRemoved() || dying(twin)) {
                TWINS.remove(twin.getUUID());
                BODIES.remove(twin.getUUID());
                DIMENSION.remove(twin.getUUID());
                Mirrors.gone(twin.getUUID());
            }
            out.add(r);
        }
        done.add("creatures", out);
        if (Mirrors.turn[0] != 0 || Mirrors.turn[1] != 0) {
            JsonArray turn = new JsonArray();
            turn.add(Mirrors.turn[0]);
            turn.add(Mirrors.turn[1]);
            done.add("turn", turn);
            Mirrors.turn[0] = Mirrors.turn[1] = 0;
        }
    }

    /**
     * Where the riders of a creature sit, from its feet as it faces south: its own code places test riders. An
     * {@code EntityType}'s points alone miss what mods work out themselves.
     */
    private static JsonArray seats(EntityType<?> type) {
        HorizonExport.serverResources(); // some mods write their seats in data files
        JsonArray out = new JsonArray();
        try {
            BridgeLevel level = Allocate.instance(BridgeLevel.class);
            Entity vehicle = type.create(level, EntitySpawnReason.LOAD);
            vehicle.setPos(0, 0, 0);
            vehicle.setYRot(0);
            for (boolean more = true; more && out.size() < 8; ) {
                Entity rider = net.minecraft.world.entity.EntityTypes.ITEM.create(level, EntitySpawnReason.LOAD);
                more = rider.startRiding(vehicle, false, false);
                if (more || out.isEmpty() && rider.startRiding(vehicle, true, false)) {
                    vehicle.positionRider(rider);
                    var at = rider.position().add(rider.getVehicleAttachmentPoint(vehicle));
                    JsonArray seat = new JsonArray();
                    seat.add(at.x);
                    seat.add(at.y);
                    seat.add(at.z);
                    out.add(seat);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError needsAWorld) {
            // What its type says (vanilla's own mobs ask for a server when made).
            var at = type.getDimensions().attachments().getClamped(net.minecraft.world.entity.EntityAttachment.PASSENGER, 0, 0);
            JsonArray seat = new JsonArray();
            seat.add(at.x);
            seat.add(at.y);
            seat.add(at.z);
            out.add(seat);
        }
        return out;
    }

    /** When each twin was last drawn. */
    private static final Map<Entity, Long> SEEN = new java.util.WeakHashMap<>();

    /** Whether to draw it now: at a client's pace however fast the world ticks, less often from afar. */
    private static boolean seen(Entity twin) {
        double nearest = players.stream().mapToDouble(p -> p.distanceToSqr(twin)).min().orElse(0);
        long now = System.nanoTime();
        Long last = SEEN.get(twin);
        if (last != null && now - last < (nearest < 48 * 48 ? 40_000_000L : 140_000_000L)) {
            return false;
        }
        SEEN.put(twin, now);
        return true;
    }

    private static boolean dying(Entity twin) {
        return twin instanceof LivingEntity living && living.isDeadOrDying();
    }

    /** The players of the dimension about to tick (none between ticks). */
    static void enter(List<BridgePlayer> inDimension) {
        players = inDimension;
    }

    /** The twin's save ({@code Entity.saveWithoutId}), as base64 NBT. */
    /** Its save, as the part of its body's data where Rust keeps it: it may unload before its first tick. */
    static net.minecraft.nbt.CompoundTag kept(Entity twin, BridgeLevel level) {
        var kept = new net.minecraft.nbt.CompoundTag();
        String saved = save(twin, level);
        if (saved != null) {
            var one = new net.minecraft.nbt.CompoundTag();
            one.putString("nbt", saved);
            var ours = new net.minecraft.nbt.CompoundTag();
            ours.put("twin", one);
            kept.put("copperbrew", ours);
        }
        return kept;
    }

    private static String save(Entity twin, BridgeLevel level) {
        try {
            var out = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                    net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess());
            twin.saveWithoutId(out);
            var bytes = new java.io.ByteArrayOutputStream();
            net.minecraft.nbt.NbtIo.write(out.buildResult(), new java.io.DataOutputStream(bytes));
            return java.util.Base64.getEncoder().encodeToString(bytes.toByteArray());
        } catch (java.io.IOException | RuntimeException e) {
            return null;
        }
    }

    private static boolean hasId(Entity entity) {
        try {
            entity.getId();
            return true;
        } catch (IllegalStateException unassigned) {
            return false;
        }
    }

    /** A hit of damage type {@code type} ({@code minecraft:player_attack}) from {@code attacker}. */
    static net.minecraft.world.damagesource.DamageSource damage(BridgeLevel level, String type, Entity attacker) {
        var types = level.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.DAMAGE_TYPE);
        var key = net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.DAMAGE_TYPE,
                net.minecraft.resources.Identifier.parse(type));
        var holder = types.get(key).orElseGet(() -> types.getOrThrow(net.minecraft.world.damagesource.DamageTypes.GENERIC));
        return new net.minecraft.world.damagesource.DamageSource(holder, attacker);
    }

    /** The mods' entity types, for the export: size, category and, of the living, base attributes. */
    public static JsonArray describe(List<String> warnings) {
        JsonArray out = new JsonArray();
        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            var id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if (id.getNamespace().equals("minecraft")) {
                continue;
            }
            try {
                JsonObject d = new JsonObject();
                d.addProperty("id", id.toString());
                d.addProperty("category", type.getCategory().getName());
                d.addProperty("width", type.getWidth());
                d.addProperty("height", type.getHeight());
                d.addProperty("fire_immune", type.fireImmune());
                d.addProperty("summonable", type.canSummon());
                d.addProperty("living", DefaultAttributes.hasSupplier(type));
                d.add("seats", seats(type));
                if (!DefaultAttributes.hasSupplier(type)) {
                    out.add(d);
                    continue;
                }
                @SuppressWarnings("unchecked")
                AttributeSupplier attributes = DefaultAttributes.getSupplier((EntityType<? extends LivingEntity>) type);
                JsonObject values = new JsonObject();
                for (var attribute : List.of(Attributes.MAX_HEALTH, Attributes.MOVEMENT_SPEED, Attributes.ATTACK_DAMAGE,
                        Attributes.ARMOR, Attributes.ARMOR_TOUGHNESS, Attributes.KNOCKBACK_RESISTANCE,
                        Attributes.FOLLOW_RANGE, Attributes.FLYING_SPEED)) {
                    if (attributes.hasAttribute(attribute)) {
                        values.addProperty(attribute.unwrapKey().orElseThrow().identifier().toString(),
                                attributes.getBaseValue(attribute));
                    }
                }
                d.add("attributes", values);
                out.add(d);
            } catch (RuntimeException | LinkageError e) {
                warnings.add("creature " + id + " left out: " + e);
            }
        }
        return out;
    }

    /** The client's player, if it rides this. */
    private static net.minecraft.client.player.LocalPlayer me(Entity vehicle) {
        var me = net.minecraft.client.Minecraft.getInstance().player;
        return me != null && me.getVehicle() != null && me.getVehicle().getId() == vehicle.getId() ? me : null;
    }
}
