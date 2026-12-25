package dev.copperbrew.fabric.game;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.network.chat.Component;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.world.entity.player.Player;

/**
 * The player list of a {@link BridgeServer}: the stand-ins for Horizon's players the bridge has
 * met, so a mod that looks a player up or tells every player something finds them. Statistics are
 * kept in the bridge's folder; advancements belong to Horizon, so each player gets an empty record.
 *
 * <p>Allocated without a constructor, like the server.
 */
public class BridgePlayerList extends DedicatedPlayerList {
    private Bridge bridge;
    private BridgeServer server;
    private Path folder;
    private List<ServerPlayer> players;
    private Map<UUID, ServerPlayer> byUuid;
    private Map<UUID, ServerStatsCounter> stats;
    private Map<UUID, PlayerAdvancements> advancements;

    @SuppressWarnings("unused")
    private BridgePlayerList() {
        super(null, null, null);
        throw new AssertionError("allocated, never constructed");
    }

    static BridgePlayerList create(Bridge bridge, BridgeServer server, Path folder) throws ReflectiveOperationException {
        BridgePlayerList list = Allocate.instance(BridgePlayerList.class);
        list.bridge = bridge;
        list.server = server;
        // PlayerList's own field (getServer), unset as this list is never constructed.
        java.lang.reflect.Field own = net.minecraft.server.players.PlayerList.class.getDeclaredField("server");
        own.setAccessible(true);
        own.set(list, server);
        list.folder = folder;
        list.players = new CopyOnWriteArrayList<>();
        list.byUuid = new HashMap<>();
        list.stats = new HashMap<>();
        list.advancements = new HashMap<>();
        // Minecraft's own code reads its private fields: the same lists.
        var fields = Map.of("players", list.players, "playersByUUID", list.byUuid, "stats", list.stats, "advancements", list.advancements);
        for (var field : fields.entrySet()) {
            java.lang.reflect.Field f = net.minecraft.server.players.PlayerList.class.getDeclaredField(field.getKey());
            f.setAccessible(true);
            f.set(list, field.getValue());
        }
        Allocate.fill(list, folder.toFile());
        return list;
    }

    void add(ServerPlayer player) {
        if (byUuid.putIfAbsent(player.getUUID(), player) == null) {
            players.add(player);
        }
    }

    @Override
    public List<ServerPlayer> getPlayers() {
        return players;
    }

    @Override
    public Map<UUID, ServerPlayer> getPlayersByUUID() {
        return byUuid;
    }

    @Override
    public ServerPlayer getPlayer(UUID uuid) {
        return byUuid.get(uuid);
    }

    @Override
    public ServerPlayer getPlayer(String name) {
        for (ServerPlayer p : players) {
            if (p.getGameProfile().name().equalsIgnoreCase(name)) {
                return p;
            }
        }
        return null;
    }

    @Override
    public ServerStatsCounter getPlayerStats(Player player) {
        return stats.computeIfAbsent(player.getUUID(),
                u -> new ServerStatsCounter(server, folder.resolve("stats").resolve(u + ".json")));
    }

    @Override
    public PlayerAdvancements getPlayerAdvancements(ServerPlayer player) {
        return advancements.computeIfAbsent(player.getUUID(), u -> {
            try {
                // Empty: no criteria listened for, nothing earned (Horizon keeps the real ones). Its
                // collections are made empty and its player set, so mods' triggers find nothing to do.
                BridgeAdvancements record = Allocate.instance(BridgeAdvancements.class);
                record.owner = player instanceof BridgePlayer own ? own : null;
                for (java.lang.reflect.Field f : PlayerAdvancements.class.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    Class<?> type = f.getType();
                    Object value = type == Map.class ? new HashMap<>()
                            : type == java.util.Set.class ? new java.util.HashSet<>()
                            : type == java.util.List.class ? new java.util.ArrayList<>()
                            : type == ServerPlayer.class ? player
                            : type == net.minecraft.server.players.PlayerList.class ? this
                            : null;
                    if (value != null) {
                        f.setAccessible(true);
                        f.set(record, value);
                    }
                }
                return record;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Override
    public void broadcastSystemMessage(Component message, boolean overlay) {
        for (ServerPlayer p : players) {
            p.sendSystemMessage(message, overlay);
        }
    }

    @Override
    public void broadcastAll(net.minecraft.network.protocol.Packet<?> packet) {
        bridge.note("packet to every player: " + packet.type());
    }
}
