package net.fabricmc.loader.api;

/** A version or version range that cannot be read. */
public class VersionParsingException extends Exception {
    private static final long serialVersionUID = 1L;

    public VersionParsingException() {}

    public VersionParsingException(String message) {
        super(message);
    }

    public VersionParsingException(Throwable cause) {
        super(cause);
    }

    public VersionParsingException(String message, Throwable cause) {
        super(message, cause);
    }
}
