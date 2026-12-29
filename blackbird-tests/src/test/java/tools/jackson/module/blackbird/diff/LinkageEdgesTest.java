package tools.jackson.module.blackbird.diff;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.deser.ValueInstantiator;
import tools.jackson.databind.module.SimpleModule;

/** Linked stores whose receiver or value is not of the linked class. */
public class LinkageEdgesTest extends LinkageTestBase
{
    public static class Target {
        public int a;
        private String _s;

        public String getS() { return _s; }
        public void setS(String s) { _s = s; }
    }

    public static class Foreign {
        public int a = -1;
    }

    // Creates an object of another class than the bean's.
    public static class ForeignInstantiator extends ValueInstantiator.Base {
        public ForeignInstantiator() {
            super(Target.class);
        }

        @Override
        public boolean canCreateUsingDefault() { return true; }

        @Override
        public Object createUsingDefault(DeserializationContext ctxt) {
            return new Foreign();
        }
    }

    private static Mappers instantiating() {
        return mappers(b -> b.addModule(new SimpleModule("inst")
                .addValueInstantiator(Target.class, new ForeignInstantiator())));
    }

    @Test
    public void customInstantiatorOfAnotherClass() {
        Mappers m = instantiating();
        assertSameReads(m, Target.class, "{\"s\":\"x\"}", "{\"a\":1}", "{}");
        assertArms(readerLayout(m, Target.class), "a=INT", "s=STRING");
    }

    public static class HoldsTarget {
        public Target child;
        public int n;
    }

    // The child codec returns the instantiator's object of another class,
    // which the parent's linked store then receives as a value.
    @Test
    public void childFromCustomInstantiatorOfAnotherClass() {
        Mappers m = instantiating();
        assertSameReads(m, HoldsTarget.class, "{\"child\":{},\"n\":1}", "{\"n\":2,\"child\":null}");
        assertArms(readerLayout(m, HoldsTarget.class), "child=CHILD", "n=INT");
    }

    public static class WrongTypeDeser extends tools.jackson.databind.ValueDeserializer<Object> {
        @Override
        public Object deserialize(tools.jackson.core.JsonParser p, DeserializationContext ctxt) {
            p.skipChildren();
            return Integer.valueOf(42);
        }
    }

    public record WrongTypeRec(@JsonDeserialize(using = WrongTypeDeser.class) String s, int n) { }

    // A stock record component whose deserializer returns another type.
    @Test
    public void recordComponentOfAnotherType() {
        Mappers m = mappers();
        assertSameReads(m, WrongTypeRec.class, "{\"s\":\"x\",\"n\":1}", "{\"n\":1}");
        assertArms(readerLayout(m, WrongTypeRec.class), "n=INT", "s=STOCK");
    }
}
