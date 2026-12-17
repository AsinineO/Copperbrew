package dev.copperbrew.fabric;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import net.fabricmc.loader.api.metadata.CustomValue;

/** A {@link CustomValue} over a value read by {@link Json}. */
class Cv implements CustomValue {
    final Object value;

    private Cv(Object value) {
        this.value = value;
    }

    @SuppressWarnings("unchecked")
    static CustomValue of(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new Obj((Map<String, Object>) m);
        }
        if (value instanceof List<?> l) {
            return new Arr((List<Object>) l);
        }
        return new Cv(value);
    }

    @Override
    public CvType getType() {
        if (value instanceof String) {
            return CvType.STRING;
        }
        if (value instanceof Number) {
            return CvType.NUMBER;
        }
        if (value instanceof Boolean) {
            return CvType.BOOLEAN;
        }
        return CvType.NULL;
    }

    private ClassCastException wrong(String wanted) {
        return new ClassCastException("custom value is " + getType() + ", not " + wanted);
    }

    @Override
    public CvObject getAsObject() {
        throw wrong("OBJECT");
    }

    @Override
    public CvArray getAsArray() {
        throw wrong("ARRAY");
    }

    @Override
    public String getAsString() {
        if (value instanceof String s) {
            return s;
        }
        throw wrong("STRING");
    }

    @Override
    public Number getAsNumber() {
        if (value instanceof Number n) {
            return n;
        }
        throw wrong("NUMBER");
    }

    @Override
    public boolean getAsBoolean() {
        if (value instanceof Boolean b) {
            return b;
        }
        throw wrong("BOOLEAN");
    }

    @Override
    public String toString() {
        return String.valueOf(value);
    }

    /** A JSON object. */
    static final class Obj extends Cv implements CustomValue.CvObject {
        private final Map<String, Object> map;

        Obj(Map<String, Object> map) {
            super(map);
            this.map = map;
        }

        @Override
        public CvType getType() {
            return CvType.OBJECT;
        }

        @Override
        public CvObject getAsObject() {
            return this;
        }

        @Override
        public int size() {
            return map.size();
        }

        @Override
        public boolean containsKey(String key) {
            return map.containsKey(key);
        }

        @Override
        public CustomValue get(String key) {
            return map.containsKey(key) ? of(map.get(key)) : null;
        }

        @Override
        public Iterator<Map.Entry<String, CustomValue>> iterator() {
            List<Map.Entry<String, CustomValue>> out = new ArrayList<>();
            for (Map.Entry<String, Object> e : map.entrySet()) {
                out.add(new AbstractMap.SimpleImmutableEntry<>(e.getKey(), of(e.getValue())));
            }
            return out.iterator();
        }
    }

    /** A JSON array. */
    static final class Arr extends Cv implements CustomValue.CvArray {
        private final List<Object> list;

        Arr(List<Object> list) {
            super(list);
            this.list = list;
        }

        @Override
        public CvType getType() {
            return CvType.ARRAY;
        }

        @Override
        public CvArray getAsArray() {
            return this;
        }

        @Override
        public int size() {
            return list.size();
        }

        @Override
        public CustomValue get(int index) {
            return of(list.get(index));
        }

        @Override
        public Iterator<CustomValue> iterator() {
            List<CustomValue> out = new ArrayList<>();
            for (Object o : list) {
                out.add(of(o));
            }
            return out.iterator();
        }
    }
}
