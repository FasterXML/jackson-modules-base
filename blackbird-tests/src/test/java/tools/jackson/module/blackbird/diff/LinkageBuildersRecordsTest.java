package tools.jackson.module.blackbird.diff;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;

/**
 * Member linkage of construction: setters of a public builder inherited from
 * its public base or returning another type, and generic public records.
 */
public class LinkageBuildersRecordsTest extends LinkageTestBase
{
    @JsonDeserialize(builder = Built2.Builder.class)
    public static class Built2 {
        public final int x;
        public final String y;
        public final long z;

        Built2(int x, String y, long z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        public static class BaseBuilder {
            protected int x;
            // void, declared by the public superclass of the builder
            public void withX(int v) { x = v; }
        }

        @JsonPOJOBuilder
        public static class Builder extends BaseBuilder {
            protected String y;
            protected long z;

            // return types other than void or the builder: stock arms
            public Object withY(String v) { y = v; return this; }
            public BaseBuilder withZ(long v) { z = v; return this; }

            public Built2 build() { return new Built2(x, y, z); }
        }
    }

    @Test
    public void builderSettersInheritedOrReturningOtherTypes() {
        Mappers m = mappers();
        roundTrip(m, new Built2(-5, "y", 6L));
        assertSameReads(m, Built2.class, "{\"z\":1,\"y\":\"a\",\"x\":2}", "{\"x\":\"q\"}");
        assertArms(readerLayout(m, Built2.class), "x=INT", "y=STOCK", "z=STOCK");
        assertArms(writerLayout(m, Built2.class), "x=INT", "y=STRING", "z=LONG");
    }

    public record InnerRec(int v, String w) {}

    public record BoxRec<T>(T value, int n) {}

    public record HoldsBoxes(BoxRec<String> text, BoxRec<InnerRec> inner) {}

    @Test
    public void genericRecords() {
        Mappers m = mappers();
        roundTrip(m, new HoldsBoxes(new BoxRec<>("t", 1), new BoxRec<>(new InnerRec(2, "w"), 3)));
        assertSameReads(m, HoldsBoxes.class, "{\"text\":{\"value\":5},\"inner\":{\"value\":\"s\"}}",
                "{\"text\":{\"value\":{}}}");
        roundTrip(m, new BoxRec<>("raw", 4));
        assertSameReads(m, BoxRec.class, "{\"value\":{\"a\":1},\"n\":2}");
        assertArms(readerLayout(m, BoxRec.class), "n=INT", "value=STOCK");
        assertArms(writerLayout(m, BoxRec.class), "n=INT", "value=STOCK");
    }
}
