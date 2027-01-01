package tools.jackson.module.blackbird.prebaked;

/** Beans for {@link GenerateAnyTypeTest}, one per category. */
public final class GenerateModels
{
    private GenerateModels() { }

    public static class Good {
        private int n;
        public int getN() { return n; }
        public void setN(int n) { this.n = n; }
    }

    @kotlin.Metadata
    public static class KotlinLike {
        private int k;
        public int getK() { return k; }
        public void setK(int k) { this.k = k; }
    }

    /** Only reached through {@link HasMissing}; hidden by the test's class loader. */
    public static class Missing {
        public int getM() { return 1; }
    }

    public static class HasMissing {
        private Missing missing;
        public Missing getMissing() { return missing; }
        public void setMissing(Missing m) { missing = m; }
        public int getX() { return 1; }
    }

    /** Reached only as the element type of an array root. */
    public static class ArrayOnly {
        public int e;
    }

    /** Each level adds a List around the type argument. */
    public static class Grow<T> {
        public T value;
        public Grow<java.util.List<T>> next;
    }

    /** As Grow, on the writer side only. */
    public static class GrowGetterOnly<T> {
        public T value;

        public GrowGetterOnly<java.util.List<T>> getNext() {
            return null;
        }
    }

    /** Each getter wraps the type argument in another container: a walk that grows in breadth. */
    public static class Wide<T> {
        public Wide<java.util.List<T>> getA() { return null; }
        public Wide<java.util.Set<T>> getB() { return null; }
        public Wide<java.util.Optional<T>> getC() { return null; }
        public Wide<java.util.Map<String, T>> getD() { return null; }
        public Wide<java.util.Deque<T>> getE() { return null; }
        public Wide<java.util.Queue<T>> getF() { return null; }
        public Wide<java.util.Collection<T>> getG() { return null; }
        public Wide<java.util.SortedSet<T>> getH() { return null; }
    }

    /** A property type a TypeModifier turns into a container of itself (written, not read). */
    public static class Marker { }

    public static class HasMarker {
        @com.fasterxml.jackson.annotation.JsonProperty(
                access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
        public Marker m;
        public int a;
    }
}
