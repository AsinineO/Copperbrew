package cb.modlib;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.ConfigSpec;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.core.conversion.ObjectConverter;
import com.electronwill.nightconfig.toml.TomlParser;
import com.electronwill.nightconfig.toml.TomlWriter;
import java.util.*;

/**
 * Reading and writing TOML config files with night-config, the library GlitchCore, Biomes O'
 * Plenty and TerraBlender bundle and NeoForge's config system is built on: every kind of TOML
 * value (dates and times included), comments, edits, writing back, checking against a spec, and
 * converting between configs and objects through reflection. Runs the night-config bundled in
 * those mods' jars (extracted into ../cache by scripts/build_bench.py; never copied into this
 * repository).
 */
public final class NightConfigToml {
    static final String DOC = """
        # Copperbrew test config
        title = "Copper \\u00e9 brew \\t tab"   # inline comment
        literal = 'C:\\Users\\steve'
        multiline = \"""
        line one
        line two\"""
        hex = 0xDEAD_BEEF
        oct = 0o755
        bin = 0b1101
        big = 9_223_372_036_854_775_807
        neg = -17
        ratio = 6.02e23
        tiny = -1.5E-3
        inf = inf
        notanumber = nan
        yes = true
        when = 1979-05-27T07:32:00-08:00
        local = 1979-05-27T07:32:00
        day = 1979-05-27
        time = 07:32:00.999
        list = [1, 2, 3]
        nested = [[1, 2], ["a", "b"]]
        point = { x = 1, y = 2 }
        dotted.key.path = "deep"

        [server]
        # The port to listen on
        port = 25565
        motd = "A Minecraft Server"
        mods = ["waystones", "balm", "jei"]

        [server.limits]
        players = 20
        view_distance = 10

        [[biomes]]
        name = "copper_caves"
        weight = 4

        [[biomes]]
        name = "brew_marsh"
        weight = 2
        tags = ["wet", "warm"]
        """;

    /** Filled from the config by night-config's ObjectConverter, through reflection. */
    static final class Limits {
        int players;
        int view_distance;
    }

    static final class Server {
        int port;
        String motd;
        List<String> mods;
        Limits limits;
    }

    /** The text with every character outside printable ASCII written as a \\u escape. */
    static String ascii(String text) {
        if (text == null) return "null";
        StringBuilder b = new StringBuilder();
        for (char c : text.toCharArray()) {
            if (c == '\n') b.append("\\n");
            else if (c < 32 || c > 126) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.toString();
    }

    /** Values and their classes, keys sorted, nested configs and lists written out. */
    static String describe(Object value) {
        if (value instanceof UnmodifiableConfig c) {
            StringBuilder b = new StringBuilder("{");
            for (String key : new TreeSet<>(c.valueMap().keySet())) {
                if (b.length() > 1) b.append(", ");
                b.append(key).append('=').append(describe(c.valueMap().get(key)));
            }
            return b.append('}').toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder b = new StringBuilder("[");
            for (Object o : list) {
                if (b.length() > 1) b.append(", ");
                b.append(describe(o));
            }
            return b.append(']').toString();
        }
        return value == null ? "null" : ascii(String.valueOf(value)) + " (" + value.getClass().getSimpleName() + ")";
    }

    public static String run() {
        StringBuilder out = new StringBuilder();
        CommentedConfig config = new TomlParser().parse(DOC);
        out.append("parsed=").append(describe(config)).append('\n');
        out.append("port=").append((Object) config.get("server.port")).append('\n');
        out.append("players=").append((Object) config.get("server.limits.players")).append('\n');
        out.append("deep=").append((Object) config.get("dotted.key.path")).append('\n');
        out.append("missing=").append(config.getOrElse("server.nothing", "fallback")).append('\n');
        out.append("comment=").append(ascii(config.getComment("server.port"))).append('\n');
        out.append("title_comment=").append(ascii(config.getComment("title"))).append('\n');

        config.set("server.port", 25566);
        config.remove("neg");
        config.add("server.whitelist", new ArrayList<>(List.of("alex", "steve")));
        config.setComment("server.motd", " Shown in the server list");
        String written = new TomlWriter().writeToString(config);
        out.append("written=").append(ascii(written)).append('\n');
        CommentedConfig again = new TomlParser().parse(written);
        out.append("round_trip_equal=").append(describe(again).equals(describe(config))).append('\n');

        Server server = new ObjectConverter().toObject(config.get("server"), Server::new);
        out.append("object=").append(server.port).append(' ').append(server.motd).append(' ')
            .append(server.mods).append(' ').append(server.limits.players).append(' ')
            .append(server.limits.view_distance).append('\n');
        server.port = 1;
        server.limits.view_distance = 32;
        Config back = new ObjectConverter().toConfig(server, Config::inMemory);
        out.append("to_config=").append(describe(back)).append('\n');

        ConfigSpec spec = new ConfigSpec();
        spec.define("server.port", 25565);
        spec.defineInRange("server.limits.players", 20, 1, 10);
        spec.define("server.motd", "hello");
        spec.define("server.added", "new value");
        out.append("spec_correct=").append(spec.isCorrect(config)).append('\n');
        List<String> corrections = new ArrayList<>();
        int fixed = spec.correct(config, (action, path, before, after) ->
            corrections.add(action + " " + String.join(".", path) + " " + before + " -> " + after));
        Collections.sort(corrections);
        out.append("spec_fixed=").append(fixed).append(' ').append(ascii(corrections.toString())).append('\n');
        out.append("after_spec=").append(describe(config)).append('\n');

        // Many parses and writes, so the workload also measures the steady state.
        long chars = 0;
        for (int i = 0; i < 200; i++) {
            CommentedConfig c = new TomlParser().parse(DOC);
            c.set("server.port", i);
            chars += new TomlWriter().writeToString(c).length();
        }
        out.append("loop_chars=").append(chars).append('\n');
        return out.toString();
    }
}
