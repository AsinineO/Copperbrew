package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ComponentUtils;
import net.minecraft.world.phys.Vec3;

/**
 * The commands the mods add: Horizon is told how each is written, and gives back the lines it is
 * asked to run. Minecraft's own are Horizon's.
 */
final class BridgeCommands {
    private BridgeCommands() {
    }

    /** What Horizon can read of an argument; anything else takes the rest of the line, and the mod's own parser reads it. */
    private static String kind(ArgumentType<?> type) {
        if (type instanceof StringArgumentType text) {
            return switch (text.getType()) {
                case SINGLE_WORD -> "word";
                case QUOTABLE_PHRASE -> "string";
                case GREEDY_PHRASE -> "text";
            };
        }
        return switch (type.getClass().getSimpleName()) {
            case "IntegerArgumentType" -> "integer";
            case "FloatArgumentType", "DoubleArgumentType" -> "number";
            case "BoolArgumentType" -> "boolean";
            case "BlockPosArgument" -> "block_pos";
            case "Vec3Argument" -> "vec3";
            case "DimensionArgument" -> "id"; // Horizon refuses one that is not loaded yet
            case "RotationArgument" -> "rotation";
            case "IdentifierArgument", "ResourceLocationArgument" -> "id";
            default -> "text";
        };
    }

    /** {@code "commands"}: each root's usages in Horizon's notation, and the level it asks for. */
    static void list(BridgeServer server, JsonObject done) {
        JsonArray out = new JsonArray();
        for (CommandNode<CommandSourceStack> root : server.getCommands().getDispatcher().getRoot().getChildren()) {
            if (minecrafts(root, 0) != Boolean.FALSE) {
                continue;
            }
            int level = 0;
            while (level < 4 && !allows(server, root, level)) {
                level++;
            }
            JsonArray usages = new JsonArray();
            usages(root, "", new HashSet<>(), usages, 0);
            JsonObject one = new JsonObject();
            one.addProperty("name", root.getName());
            one.addProperty("level", level);
            one.add("usages", usages);
            out.add(one);
        }
        done.add("commands", out);
    }

    /** Whether the code behind a command is Minecraft's; null for one that runs nothing. */
    private static Boolean minecrafts(CommandNode<CommandSourceStack> node, int depth) {
        if (node.getCommand() != null) {
            return node.getCommand().getClass().getName().startsWith("net.minecraft.");
        }
        if (node.getRedirect() != null && depth < 20) {
            return minecrafts(node.getRedirect(), depth + 1);
        }
        for (CommandNode<CommandSourceStack> child : node.getChildren()) {
            Boolean found = depth < 20 ? minecrafts(child, depth + 1) : null;
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static boolean allows(BridgeServer server, CommandNode<CommandSourceStack> node, int level) {
        try {
            return node.canUse(as(server.createCommandSourceStack(), level));
        } catch (RuntimeException | LinkageError e) {
            return false; // a mod's own rule that wants a player: for operators, and asked again as it runs
        }
    }

    private static CommandSourceStack as(CommandSourceStack source, int level) {
        return source.withPermission(net.minecraft.server.permissions.LevelBasedPermissionSet.forLevel(
                net.minecraft.server.permissions.PermissionLevel.byId(level)));
    }

    private static void usages(CommandNode<CommandSourceStack> node, String before, Set<String> names, JsonArray out, int depth) {
        String here;
        boolean last = false;
        if (node instanceof ArgumentCommandNode<CommandSourceStack, ?> argument) {
            String name = argument.getName().replaceAll("[^A-Za-z0-9_]", "_");
            while (!names.add(name)) {
                name += "_";
            }
            String kind = kind(argument.getType());
            last = kind.equals("text");
            here = before + "<" + name + ":" + kind + ">";
        } else {
            here = before + node.getName();
        }
        // The rest of a line, a node that runs, or one that goes on as another does.
        if (last || node.getCommand() != null) {
            out.add(here);
        }
        if (last) {
            return;
        }
        if (node.getRedirect() != null) {
            out.add(here + " <more:text>");
            return;
        }
        if (out.size() < 2000 && depth < 20) { // shortcut: a mod with more ways to write one command completes only these
            for (CommandNode<CommandSourceStack> child : node.getChildren()) {
                usages(child, here + " ", new HashSet<>(names), out, depth + 1);
            }
        }
    }

    /** {@code "command"}: runs a line as the player, or as the server at a place. */
    static void run(BridgeServer server, BridgeLevel level, BridgePlayer player, JsonObject request, JsonObject done) {
        CommandSourceStack source = as(player != null ? player.createCommandSourceStack() : server.createCommandSourceStack(),
                request.get("level").getAsInt()).withLevel(level);
        if (request.get("at") instanceof JsonArray at) {
            source = source.withPosition(new Vec3(at.get(0).getAsDouble(), at.get(1).getAsDouble(), at.get(2).getAsDouble()));
        }
        try {
            done.addProperty("result", server.getCommands().getDispatcher().execute(request.get("line").getAsString(), source));
        } catch (CommandSyntaxException e) {
            source.sendFailure(ComponentUtils.fromMessage(e.getRawMessage()));
        }
    }
}
