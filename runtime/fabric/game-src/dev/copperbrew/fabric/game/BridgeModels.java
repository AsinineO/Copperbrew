package dev.copperbrew.fabric.game;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;

/**
 * The mods' creatures as their own client code draws them. Each creature type's renderer (the one
 * the mod registers) is made here, in Java, with the mod's model layers; its model is sent to
 * Horizon once (its parts, boxes and texture), and each server tick the renderer poses the model
 * for each twin by its own code ({@code extractRenderState} and {@code setupAnim}), and Horizon
 * draws the body with those poses.
 *
 * Parts are walked in the order of their names, at export and at each pose, so a pose is a plain
 * list of numbers in the model's order.
 */
public final class BridgeModels {
    private BridgeModels() {
    }

    private static Map<EntityType<?>, LivingEntityRenderer<?, ?, ?>> renderers;
    private static EntityRendererProvider.Context context;

    /**
     * The mods register their renderers as the client starts (NeoForge's
     * {@code EntityRenderersEvent.RegisterRenderers}; Fabric's registry fills vanilla's map as the
     * mods' client entrypoints run).
     */
    private static void registerRenderers() {
        try {
            Class<?> loader = Class.forName("net.neoforged.fml.ModLoader");
            var post = loader.getMethod("postEvent", Class.forName("net.neoforged.bus.api.Event"));
            // Their model layers first (NeoForge keeps them for vanilla's model set), then the renderers.
            for (String name : List.of("RegisterLayerDefinitions", "RegisterRenderers")) {
                Class<?> event = Class.forName("net.neoforged.neoforge.client.event.EntityRenderersEvent$" + name);
                post.invoke(null, event.getConstructor().newInstance());
            }
        } catch (ClassNotFoundException notNeoForge) {
            // Fabric: already registered.
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: the mods' renderers were not registered: " + e);
        }
    }

    /** A renderer context with the model layers (vanilla's and the mods'); the rest is not needed to pose a model. */
    private static EntityRendererProvider.Context context() throws ReflectiveOperationException {
        if (context == null) {
            var made = Allocate.instance(EntityRendererProvider.Context.class);
            Field models = EntityRendererProvider.Context.class.getDeclaredField("modelSet");
            models.setAccessible(true);
            models.set(made, net.minecraft.client.model.geom.EntityModelSet.vanilla());
            Field resources = EntityRendererProvider.Context.class.getDeclaredField("resourceManager");
            resources.setAccessible(true);
            resources.set(made, new BridgeResources("assets"));
            context = made;
        }
        return context;
    }

    /** The renderer of a mod creature type, or null if it has none that poses one model. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static synchronized LivingEntityRenderer<?, ?, ?> renderer(EntityType<?> type) {
        if (renderers == null) {
            renderers = new HashMap<>();
            registerRenderers();
        }
        if (renderers.containsKey(type)) {
            return renderers.get(type);
        }
        LivingEntityRenderer<?, ?, ?> made = null;
        try {
            Field field = net.minecraft.client.renderer.entity.EntityRenderers.class.getDeclaredField("PROVIDERS");
            field.setAccessible(true);
            var providers = (Map<EntityType<?>, EntityRendererProvider<?>>) field.get(null);
            EntityRendererProvider provider = providers.get(type);
            if (provider != null && provider.create(context()) instanceof LivingEntityRenderer<?, ?, ?> living) {
                made = living;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            System.err.println("Copperbrew: no renderer for " + BuiltInRegistries.ENTITY_TYPE.getKey(type) + ": " + e);
        }
        renderers.put(type, made);
        return made;
    }

    /** The model of each mod creature type that has one, for the export. */
    static JsonObject describe(List<String> warnings) {
        JsonObject out = new JsonObject();
        for (EntityType<?> type : BuiltInRegistries.ENTITY_TYPE) {
            var id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
            if ("minecraft".equals(id.getNamespace())
                    || !net.minecraft.world.entity.ai.attributes.DefaultAttributes.hasSupplier(type)) {
                continue;
            }
            LivingEntityRenderer<?, ?, ?> renderer = renderer(type);
            if (renderer == null) {
                warnings.add("creature " + id + " has no model Copperbrew can draw");
                continue;
            }
            try {
                JsonObject model = new JsonObject();
                model.add("root", part(renderer.getModel().root()));
                try {
                    model.addProperty("texture", texture(renderer, null));
                } catch (RuntimeException e) {
                    // Its texture depends on the creature (a variant): each pose names it.
                }
                out.add(id.toString(), model);
            } catch (RuntimeException | LinkageError e) {
                warnings.add("creature " + id + "'s model could not be read: " + e);
            }
        }
        return out;
    }

    /** A part as Horizon's {@code ModelPart} reads it from JSON. */
    private static JsonObject part(ModelPart part) {
        JsonObject o = new JsonObject();
        o.addProperty("x", part.x);
        o.addProperty("y", part.y);
        o.addProperty("z", part.z);
        o.addProperty("x_rot", part.xRot);
        o.addProperty("y_rot", part.yRot);
        o.addProperty("z_rot", part.zRot);
        o.addProperty("x_scale", part.xScale);
        o.addProperty("y_scale", part.yScale);
        o.addProperty("z_scale", part.zScale);
        o.addProperty("visible", part.visible);
        o.addProperty("skip_draw", part.skipDraw);
        JsonArray polygons = new JsonArray();
        for (ModelPart.Cube cube : cubes(part)) {
            for (ModelPart.Polygon polygon : cube.polygons) {
                JsonObject p = new JsonObject();
                JsonArray vertices = new JsonArray();
                for (ModelPart.Vertex v : polygon.vertices()) {
                    JsonObject vertex = new JsonObject();
                    JsonArray pos = new JsonArray();
                    pos.add(v.x());
                    pos.add(v.y());
                    pos.add(v.z());
                    vertex.add("pos", pos);
                    vertex.addProperty("u", v.u());
                    vertex.addProperty("v", v.v());
                    vertices.add(vertex);
                }
                p.add("vertices", vertices);
                JsonArray normal = new JsonArray();
                normal.add(polygon.normal().x());
                normal.add(polygon.normal().y());
                normal.add(polygon.normal().z());
                p.add("normal", normal);
                polygons.add(p);
            }
        }
        o.add("polygons", polygons);
        JsonArray children = new JsonArray();
        for (var child : children(part).entrySet()) {
            JsonArray pair = new JsonArray();
            pair.add(child.getKey());
            pair.add(part(child.getValue()));
            children.add(pair);
        }
        o.add("children", children);
        var initial = part.getInitialPose();
        JsonObject pose = new JsonObject();
        pose.addProperty("x", initial.x());
        pose.addProperty("y", initial.y());
        pose.addProperty("z", initial.z());
        pose.addProperty("x_rot", initial.xRot());
        pose.addProperty("y_rot", initial.yRot());
        pose.addProperty("z_rot", initial.zRot());
        pose.addProperty("x_scale", initial.xScale());
        pose.addProperty("y_scale", initial.yScale());
        pose.addProperty("z_scale", initial.zScale());
        o.add("initial_pose", pose);
        return o;
    }

    @SuppressWarnings("unchecked")
    private static List<ModelPart.Cube> cubes(ModelPart part) {
        try {
            Field f = ModelPart.class.getDeclaredField("cubes");
            f.setAccessible(true);
            return (List<ModelPart.Cube>) f.get(part);
        } catch (ReflectiveOperationException e) {
            return List.of();
        }
    }

    /** A part's children by name, in the order of their names (as poses walk them). */
    @SuppressWarnings("unchecked")
    private static Map<String, ModelPart> children(ModelPart part) {
        try {
            Field f = ModelPart.class.getDeclaredField("children");
            f.setAccessible(true);
            return new TreeMap<>((Map<String, ModelPart>) f.get(part));
        } catch (ReflectiveOperationException e) {
            return Map.of();
        }
    }

    /** Its texture as Horizon names a sprite ({@code mymod:entity/golem}), for {@code state}, or the default. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String texture(LivingEntityRenderer renderer, net.minecraft.client.renderer.entity.state.LivingEntityRenderState state) {
        if (state == null) {
            state = (net.minecraft.client.renderer.entity.state.LivingEntityRenderState) renderer.createRenderState();
        }
        String id = renderer.getTextureLocation(state).toString();
        int colon = id.indexOf(':');
        String ns = id.substring(0, colon);
        String path = id.substring(colon + 1);
        if (path.startsWith("textures/")) {
            path = path.substring("textures/".length());
        }
        if (path.endsWith(".png")) {
            path = path.substring(0, path.length() - 4);
        }
        return ns + ":" + path;
    }

    /**
     * The twin's model posed by its own renderer for this tick: {@code pose} holds, for each part in
     * the model's order, x, y, z, its three turns, its three scales and 1 or 0 for visible;
     * {@code texture} its texture now, {@code body} the way its body faces.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    static void pose(LivingEntity twin, JsonObject out) {
        LivingEntityRenderer renderer = renderer(twin.getType());
        if (renderer == null) {
            return;
        }
        try {
            var state = (net.minecraft.client.renderer.entity.state.LivingEntityRenderState) renderer.createRenderState(twin, 1.0f);
            var model = renderer.getModel();
            model.resetPose();
            model.setupAnim(state);
            List<Float> numbers = new ArrayList<>();
            walk(model.root(), numbers);
            JsonArray pose = new JsonArray();
            for (float f : numbers) {
                pose.add(Math.round(f * 10000f) / 10000f);
            }
            out.add("pose", pose);
            out.addProperty("texture", texture(renderer, state));
            out.addProperty("body", state.bodyRot);
        } catch (RuntimeException | LinkageError e) {
            // Its renderer needs what the bridge lacks: the body keeps its last pose.
        }
    }

    private static void walk(ModelPart part, List<Float> out) {
        out.add(part.x);
        out.add(part.y);
        out.add(part.z);
        out.add(part.xRot);
        out.add(part.yRot);
        out.add(part.zRot);
        out.add(part.xScale);
        out.add(part.yScale);
        out.add(part.zScale);
        out.add(part.visible ? 1f : 0f);
        for (ModelPart child : children(part).values()) {
            walk(child, out);
        }
    }
}
