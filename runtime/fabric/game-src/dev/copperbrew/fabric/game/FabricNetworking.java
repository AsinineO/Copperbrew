package dev.copperbrew.fabric.game;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * Fabric API's networking, reached by reflection: Fabric API is a mod like any other, so the
 * bridge does not build against it. One side's global receivers (the handlers mods register for
 * their payloads) are called directly with the payload, as Fabric calls them for a packet that
 * arrived, with a context built from the bridge's stand-ins.
 */
final class FabricNetworking {
    static final FabricNetworking CLIENT = new FabricNetworking(
            "net.fabricmc.fabric.impl.networking.client.ClientNetworkingImpl",
            "net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking");
    static final FabricNetworking SERVER = new FabricNetworking(
            "net.fabricmc.fabric.impl.networking.server.ServerNetworkingImpl",
            "net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking");

    private final String impl;
    private final String api;
    private Object registry;
    private Method getHandler;
    private Method receive;
    private Class<?> context;

    private FabricNetworking(String impl, String api) {
        this.impl = impl;
        this.api = api;
    }

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, true, FabricNetworking.class.getClassLoader());
    }

    private void resolve() throws ReflectiveOperationException {
        if (registry != null) {
            return;
        }
        registry = type(impl).getField("PLAY").get(null);
        getHandler = type("net.fabricmc.fabric.impl.networking.GlobalReceiverRegistry").getMethod("getHandler", Identifier.class);
        context = type(api + "$Context");
        receive = type(api + "$PlayPayloadHandler").getMethod("receive", CustomPacketPayload.class, context);
    }

    /** Calls the receiver registered for the payload's type; false when there is none (or no Fabric API). */
    boolean receive(CustomPacketPayload payload, Object context) {
        try {
            resolve();
            Object handler = getHandler.invoke(registry, payload.type().id());
            if (handler == null) {
                return false;
            }
            receive.invoke(handler, payload, context);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A {@code Context} whose methods answer from {@code values} by name; its default methods run as written. */
    Object context(Map<String, Object> values) {
        try {
            resolve();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return proxy(context, (proxy, method, args) -> {
            if (values.containsKey(method.getName()) && method.getParameterCount() == 0) {
                return values.get(method.getName());
            }
            return fallback(proxy, method, args);
        });
    }

    /** A {@code PacketSender}: {@code createPacket} wraps a payload, {@code sendPacket} hands the packet on. */
    static Object sender(Function<CustomPacketPayload, Packet<?>> create, Consumer<Packet<?>> send) {
        try {
            Class<?> type = type("net.fabricmc.fabric.api.networking.v1.PacketSender");
            return proxy(type, (proxy, method, args) -> switch (method.getName()) {
                case "createPacket" -> create.apply((CustomPacketPayload) args[0]);
                case "sendPacket" -> {
                    if (args.length >= 1 && args[0] instanceof Packet<?> packet) {
                        send.accept(packet);
                        yield null;
                    }
                    yield fallback(proxy, method, args);
                }
                case "disconnect" -> null;
                default -> fallback(proxy, method, args);
            });
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private static Object proxy(Class<?> type, InvocationHandler handler) {
        return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private static Object fallback(Object proxy, Method method, Object[] args) throws Throwable {
        if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
        }
        return switch (method.getName()) {
            case "toString" -> "Copperbrew " + method.getDeclaringClass().getSimpleName();
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == args[0];
            default -> throw new UnsupportedOperationException(method.toString());
        };
    }
}
