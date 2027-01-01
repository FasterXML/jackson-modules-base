package tools.jackson.module.blackbird.diff;

import org.junit.jupiter.api.Test;

/**
 * Member linkage of public beans: a static field and an interface constant
 * with a property's name, final fields, setters that return a value. Each
 * scenario: same outcome as stock, codec of the execution's mode, expected
 * arm kinds.
 */
public class LinkageMembersTest extends LinkageTestBase
{
    public static class FieldBase {
        public int x = 1;
        public String s = "b";
        public long big = 2L;
    }

    // Static fields named like inherited properties (a getfield/putfield on
    // the subclass would resolve to them).
    public static class StaticSameName extends FieldBase {
        public static int x = 99;
        public static String s = "static";
    }

    public interface Constants {
        long big = 42L;
    }

    public static class ConstantSameName extends FieldBase implements Constants { }

    @Test
    public void staticFieldAndInterfaceConstantOfThePropertyName() {
        Mappers m = mappers();
        StaticSameName s = new StaticSameName();
        ((FieldBase) s).x = 7;
        ((FieldBase) s).s = "inst";
        roundTrip(m, s);
        assertSameReads(m, StaticSameName.class, "{\"x\":3,\"s\":\"q\",\"big\":4}");
        org.junit.jupiter.api.Assertions.assertEquals(99, StaticSameName.x);
        org.junit.jupiter.api.Assertions.assertEquals("static", StaticSameName.s);
        String[] arms = {"big=LONG", "s=STRING", "x=INT"};
        assertArms(writerLayout(m, StaticSameName.class), arms);
        assertArms(readerLayout(m, StaticSameName.class), arms);

        ConstantSameName c = new ConstantSameName();
        ((FieldBase) c).big = -1L;
        roundTrip(m, c);
        assertSameReads(m, ConstantSameName.class, "{\"big\":5}");
        assertArms(writerLayout(m, ConstantSameName.class), arms);
        assertArms(readerLayout(m, ConstantSameName.class), arms);
    }

    public static class Finals {
        public final int a;
        public final String b;
        public int c = 3;

        public Finals() {
            a = 1;
            b = "x";
        }
    }

    @Test
    public void finalFieldsAreReadDirectlyAndWrittenByStock() {
        Mappers m = mappers();
        roundTrip(m, new Finals());
        assertSameReads(m, Finals.class, "{\"a\":5,\"b\":\"y\",\"c\":6}", "{\"a\":\"z\"}");
        assertArms(writerLayout(m, Finals.class), "a=INT", "b=STRING", "c=INT");
        // final fields are no mutators by default (Jackson 3)
        assertArms(readerLayout(m, Finals.class), "c=INT");
        // as mutators, they stay with the stock property (reflection) in both modes
        Mappers mutators = mappers(b -> b.enable(
                tools.jackson.databind.MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS));
        roundTrip(mutators, new Finals());
        assertSameReads(mutators, Finals.class, "{\"a\":5,\"b\":\"y\",\"c\":6}", "{\"a\":\"z\"}");
        assertArms(readerLayout(mutators, Finals.class), "a=STOCK", "b=STOCK", "c=INT");
    }

    public static class ReturningSetters {
        private int i;
        private long l;
        private boolean b;
        private String s;

        public int getI() { return i; }
        public ReturningSetters setI(int v) { i = v; return this; }
        public long getL() { return l; }
        public long setL(long v) { long old = l; l = v; return old; }
        public boolean isB() { return b; }
        public boolean setB(boolean v) { b = v; return !v; }
        public String getS() { return s; }
        public Object setS(String v) { s = v; return null; }
    }

    @Test
    public void settersReturningAValue() {
        Mappers m = mappers();
        ReturningSetters r = new ReturningSetters().setI(-1);
        r.setL(Long.MAX_VALUE);
        r.setB(true);
        r.setS("\u0000\n\"\\");
        roundTrip(m, r);
        assertSameReads(m, ReturningSetters.class, "{\"l\":1,\"i\":2,\"b\":true,\"s\":\"t\"}",
                "{\"l\":\"x\"}", "{\"b\":null}");
        String[] arms = {"b=BOOLEAN", "i=INT", "l=LONG", "s=STRING"};
        assertArms(writerLayout(m, ReturningSetters.class), arms);
        assertArms(readerLayout(m, ReturningSetters.class), arms);
    }
}
