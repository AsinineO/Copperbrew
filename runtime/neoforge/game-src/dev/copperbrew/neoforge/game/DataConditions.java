package dev.copperbrew.neoforge.game;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import net.neoforged.neoforge.common.conditions.ICondition;

/**
 * The mods' data files that load only when a condition holds ({@code "neoforge:conditions"}),
 * answered here by NeoForge's own conditions with the mods loaded, for the conditions Horizon
 * cannot answer itself: a condition a mod registered (Horizon lets only a mod of that name answer
 * it) and {@code neoforge:mod_loaded} (Horizon knows its own mods, not the Java ones). The export
 * lists each such file with the answer; the packer puts a copy that says only yes or no in front
 * of the jar's.
 */
final class DataConditions {
    /** Conditions Horizon answers itself, as NeoForge does. */
    private static final Set<String> HORIZON_ANSWERS = Set.of("neoforge:true", "neoforge:false", "neoforge:not",
            "neoforge:and", "neoforge:or", "neoforge:feature_flags_enabled", "neoforge:item_exists",
            "neoforge:tag_empty");

    private DataConditions() {
    }

    static String addTo(Path export, List<Path> sources) throws Exception {
        JsonObject answers = new JsonObject();
        int failed = 0;
        for (Path source : sources) {
            String name = source.getFileName().toString();
            if (name.startsWith("minecraft-client-patched") || name.startsWith("neoforge-") || !name.endsWith(".jar")) {
                continue;
            }
            try (FileSystem jar = FileSystems.newFileSystem(source); Stream<Path> files = Files.walk(jar.getPath("/data"))) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    if (!file.toString().endsWith(".json")) {
                        continue;
                    }
                    String text = Files.readString(file, StandardCharsets.UTF_8);
                    if (!text.contains("neoforge:conditions")) {
                        continue;
                    }
                    JsonElement json;
                    try {
                        json = JsonParser.parseString(text);
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (!json.isJsonObject() || !json.getAsJsonObject().has("neoforge:conditions")) {
                        continue;
                    }
                    JsonElement conditions = json.getAsJsonObject().get("neoforge:conditions");
                    if (!needsJava(conditions)) {
                        continue;
                    }
                    String path = file.toString().substring(1);
                    try {
                        boolean holds = true;
                        for (ICondition condition : ICondition.LIST_CODEC.parse(JsonOps.INSTANCE, conditions).getOrThrow()) {
                            holds &= condition.test(ICondition.IContext.EMPTY);
                        }
                        answers.addProperty(path, holds);
                    } catch (RuntimeException e) {
                        // A condition that cannot be answered without the world's tags: leave it out
                        // too, as Horizon would for a condition it does not know.
                        answers.addProperty(path, false);
                        failed++;
                    }
                }
            } catch (java.nio.file.NoSuchFileException e) {
                // A jar with no data.
            }
        }
        JsonObject root = JsonParser.parseString(Files.readString(export, StandardCharsets.UTF_8)).getAsJsonObject();
        root.add("data_conditions", answers);
        Files.writeString(export, new com.google.gson.GsonBuilder().create().toJson(root), StandardCharsets.UTF_8);
        return answers.size() + " conditional data files answered" + (failed > 0 ? " (" + failed + " unanswerable)" : "");
    }

    /** Whether a condition list names a condition Horizon cannot answer. */
    private static boolean needsJava(JsonElement element) {
        if (element.isJsonArray()) {
            for (JsonElement e : element.getAsJsonArray()) {
                if (needsJava(e)) {
                    return true;
                }
            }
        } else if (element.isJsonObject()) {
            JsonObject object = element.getAsJsonObject();
            if (object.has("type") && object.get("type").isJsonPrimitive()) {
                String type = object.get("type").getAsString();
                if (!type.contains(":")) {
                    type = "minecraft:" + type;
                }
                if (!HORIZON_ANSWERS.contains(type)) {
                    return true;
                }
            }
            for (var entry : object.entrySet()) {
                if (needsJava(entry.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }
}
