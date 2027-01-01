package tools.jackson.module.blackbird.prebaked;

import java.util.List;

/** Beans that refer to each other, for the resolution-order tests. */
public final class CycleModels
{
    private CycleModels() { }

    // A three-bean cycle of final property types (writers resolve their
    // child serializers eagerly).
    public static final class X {
        public int n;
        public Y y;
    }

    public static final class Y {
        public String s;
        public Z z;
    }

    public static final class Z {
        public boolean b;
        public X x;
    }

    // A pair of non-final beans, one through a list.
    public static class P {
        public int n;
        public List<R> rs;
    }

    public static class R {
        public P p;
        public long l;
    }

    // A pair of records.
    public record RA(RB b, int n) { }

    public record RB(RA a, int n) { }

    public static final List<Class<?>> TYPES = List.of(X.class, Y.class, Z.class, P.class, R.class,
            RA.class, RB.class);

    /** A document of each type. */
    public static String json(Class<?> type) {
        if (type == X.class) {
            return "{\"n\":1,\"y\":{\"s\":\"s\",\"z\":{\"b\":true,\"x\":{\"n\":2}}}}";
        } else if (type == Y.class) {
            return "{\"s\":\"t\",\"z\":{\"b\":false,\"x\":{\"n\":3,\"y\":{\"s\":\"u\"}}}}";
        } else if (type == Z.class) {
            return "{\"b\":true,\"x\":{\"n\":4,\"y\":{\"s\":\"v\",\"z\":{\"b\":false}}}}";
        } else if (type == P.class) {
            return "{\"n\":5,\"rs\":[{\"l\":6,\"p\":{\"n\":7}},null]}";
        } else if (type == R.class) {
            return "{\"l\":8,\"p\":{\"n\":9,\"rs\":[{\"l\":10}]}}";
        } else if (type == RA.class) {
            return "{\"n\":11,\"b\":{\"n\":12,\"a\":{\"n\":13}}}";
        } else {
            return "{\"n\":14,\"a\":{\"n\":15,\"b\":{\"n\":16}}}";
        }
    }

    /** Every order of the given items. */
    public static <T> List<List<T>> permutations(List<T> items) {
        if (items.size() <= 1) {
            return List.of(items);
        }
        List<List<T>> out = new java.util.ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            List<T> rest = new java.util.ArrayList<>(items);
            T first = rest.remove(i);
            for (List<T> p : permutations(rest)) {
                List<T> l = new java.util.ArrayList<>();
                l.add(first);
                l.addAll(p);
                out.add(l);
            }
        }
        return out;
    }
}
