package cb.modlib;

import mezz.jei.modshade.org.apache.lucene.document.*;
import mezz.jei.modshade.org.apache.lucene.index.*;
import mezz.jei.modshade.org.apache.lucene.search.*;
import mezz.jei.modshade.org.apache.lucene.store.*;

/**
 * JEI's search, done the way JEI's LuceneSearchStorage does it: an in-memory index of item
 * names (StringField plus IntPoint), searched with wildcard queries. Runs the Lucene bundled in
 * the JEI jar (on the classpath at run time; never copied into this repository).
 */
public final class JeiLucene {
    static final String[] WORDS = {"stone", "oak", "copper", "iron", "gold", "brick", "glass", "wool", "slab", "stairs", "wall", "ore", "block", "deepslate", "polished", "mossy", "cut", "waxed", "oxidized", "chiseled"};

    public static String run() throws Exception {
        Directory dir = new ByteBuffersDirectory();
        IndexWriterConfig cfg = new IndexWriterConfig();
        int docs = 20_000;
        try (IndexWriter w = new IndexWriter(dir, cfg)) {
            long seed = 7;
            for (int i = 0; i < docs; i++) {
                StringBuilder name = new StringBuilder();
                int parts = 2 + (i % 3);
                for (int p = 0; p < parts; p++) {
                    seed = seed * 6364136223846793005L + 1442695040888963407L;
                    if (p > 0) name.append('_');
                    name.append(WORDS[(int) ((seed >>> 33) % WORDS.length)]);
                }
                Document d = new Document();
                d.add(new StringField("name", name.toString(), Field.Store.NO));
                d.add(new IntPoint("id", i));
                d.add(new NumericDocValuesField("id", i));
                w.addDocument(d);
            }
        }
        StringBuilder out = new StringBuilder();
        try (DirectoryReader r = DirectoryReader.open(dir)) {
            IndexSearcher s = new IndexSearcher(r);
            out.append("docs=").append(r.numDocs()).append('\n');
            for (String q : new String[] {"*copper*", "oxidized_*", "*_slab", "*o*e*", "polished_deepslate*"}) {
                out.append("q[").append(q).append("]=").append(s.count(new WildcardQuery(new Term("name", q)))).append('\n');
            }
            out.append("ids=").append(s.count(IntPoint.newSetQuery("id", 1, 5, 9999, 19_999, 25_000))).append('\n');
        }
        return out.toString();
    }
}
