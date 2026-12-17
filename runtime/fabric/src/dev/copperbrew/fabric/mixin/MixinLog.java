package dev.copperbrew.fabric.mixin;

import java.io.PrintStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.spongepowered.asm.logging.Level;
import org.spongepowered.asm.logging.LoggerAdapterAbstract;

/**
 * Mixin's log: warnings and errors are kept for the front end's report, and every message at
 * INFO or above goes to the given stream (standard error by default).
 */
public final class MixinLog extends LoggerAdapterAbstract {
    static final List<String> PROBLEMS = new CopyOnWriteArrayList<>();
    static volatile PrintStream out = System.err;

    MixinLog(String id) {
        super(id);
    }

    /** Mixin's warnings and errors so far. */
    public static List<String> problems() {
        return PROBLEMS;
    }

    @Override
    public String getType() {
        return "Copperbrew";
    }

    @Override
    public void catching(Level level, Throwable t) {
        log(level, "Catching " + t, t);
    }

    @Override
    public void log(Level level, String message, Object... params) {
        Throwable t = params.length > 0 && params[params.length - 1] instanceof Throwable x ? x : null;
        write(level, format(message, params), t);
    }

    @Override
    public void log(Level level, String message, Throwable t) {
        write(level, message, t);
    }

    @Override
    public <T extends Throwable> T throwing(T t) {
        write(Level.WARN, "Throwing " + t, t);
        return t;
    }

    private void write(Level level, String message, Throwable t) {
        if (level.ordinal() > Level.INFO.ordinal()) {
            return;
        }
        String line = "[mixin/" + level + "] " + message + (t == null ? "" : ": " + t);
        if (level.ordinal() <= Level.WARN.ordinal()) {
            PROBLEMS.add(line);
        }
        out.println(line);
    }

    /** Replaces each {} with the next parameter, as Log4j does. */
    static String format(String message, Object[] params) {
        if (message == null || params.length == 0) {
            return String.valueOf(message);
        }
        StringBuilder sb = new StringBuilder();
        int at = 0;
        int p = 0;
        while (true) {
            int brace = message.indexOf("{}", at);
            if (brace < 0 || p >= params.length) {
                sb.append(message, at, message.length());
                return sb.toString();
            }
            sb.append(message, at, brace).append(params[p++]);
            at = brace + 2;
        }
    }
}
