package net.fabricmc.loader.api;

import java.util.Collection;

/**
 * Maps names between naming schemes. Minecraft 26.1 and later ship Mojang's own names, which are
 * also the names mods use, so for 26.x every mapping is the identity.
 */
public interface MappingResolver {
    Collection<String> getNamespaces();

    String getCurrentRuntimeNamespace();

    String mapClassName(String namespace, String className);

    String unmapClassName(String targetNamespace, String className);

    String mapFieldName(String namespace, String owner, String name, String descriptor);

    String mapMethodName(String namespace, String owner, String name, String descriptor);
}
