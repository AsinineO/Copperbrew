package cb.bench;

/** A service interface found through META-INF/services, as Lucene finds its codecs. */
public interface Greeter {
    String greet(String who);
}
