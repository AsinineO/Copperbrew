package net.fabricmc.loader.api;

/**
 * An entrypoint that could not be made, as Fabric Loader names it. Copperbrew's loader reports
 * such an entrypoint and goes on rather than throwing this; mods still catch it by name.
 */
public class EntrypointException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final String key;

    @Deprecated
    public EntrypointException(String message) {
        super(message);
        this.key = "unknown";
    }

    @Deprecated
    public EntrypointException(Throwable cause) {
        super(cause);
        this.key = "unknown";
    }

    @Deprecated
    public EntrypointException(String message, Throwable cause) {
        super(message, cause);
        this.key = "unknown";
    }

    public EntrypointException(String key, String causingMod, Throwable cause) {
        super("Exception while loading entries for entrypoint '" + key + "' provided by '" + causingMod + "'", cause);
        this.key = key;
    }

    /** The entrypoint's key, such as {@code main} or {@code client}. */
    public String getKey() {
        return key;
    }
}
