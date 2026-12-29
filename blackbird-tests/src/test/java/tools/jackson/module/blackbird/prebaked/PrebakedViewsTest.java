package tools.jackson.module.blackbird.prebaked;

import java.io.StringWriter;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonView;

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.util.JsonGeneratorDelegate;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationConfig;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.BeanPropertyWriter;
import tools.jackson.databind.ser.ValueSerializerModifier;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/** Which properties of a writer declare views: in its key, and read once per plan. */
public class PrebakedViewsTest
{
    public static class Viewed {
        public static class Public { }
        public static class Internal { }

        @JsonView(Public.class)
        public int a = 1;

        @JsonView(Internal.class)
        public int secret = 42;
    }

    // Reports no views while BeanWriterGenerator is on the stack (unstable).
    static final class Writer extends BeanPropertyWriter {
        private static final long serialVersionUID = 1L;
        final boolean unstable;

        Writer(BeanPropertyWriter base, boolean unstable) {
            super(base);
            this.unstable = unstable;
        }

        @Override
        public Class<?>[] getViews() {
            if (unstable && StackWalker.getInstance().walk(s -> s.anyMatch(
                    f -> f.getClassName().endsWith("BeanWriterGenerator")))) {
                return null;
            }
            return super.getViews();
        }
    }

    static ObjectMapper mapper(boolean unstable, BlackbirdModule bb) {
        SimpleModule mod = new SimpleModule("views-writer");
        mod.setSerializerModifier(new ValueSerializerModifier() {
            private static final long serialVersionUID = 1L;

            @Override
            public List<BeanPropertyWriter> changeProperties(SerializationConfig config,
                    BeanDescription.Supplier beanDesc, List<BeanPropertyWriter> props) {
                if (beanDesc.getBeanClass().getName().equals(Viewed.class.getName())) {
                    props.replaceAll(p -> p.getName().equals("secret") ? new Writer(p, unstable) : p);
                }
                return props;
            }
        });
        JsonMapper.Builder b = JsonMapper.builder().addModule(mod);
        if (bb != null) {
            b.addModule(bb);
        }
        return b.build();
    }

    // A generator that cannot omit properties, so an omitted one shows; the
    // view is the Public of the value's class loader.
    static String writeAsPublic(ObjectMapper m, Object value) throws Exception {
        Class<?> view = Prebake.in(value.getClass().getClassLoader(), Viewed.Public.class);
        StringWriter sw = new StringWriter();
        try (JsonGenerator g = m.createGenerator(sw)) {
            JsonGenerator d = new JsonGeneratorDelegate(g, true) {
                @Override
                public boolean canOmitProperties() {
                    return false;
                }

                @Override
                public JsonGenerator writeOmittedProperty(String name) {
                    writeName(name);
                    writeString("<omitted>");
                    return this;
                }
            };
            m.writerWithView(view).writeValue(d, value);
        }
        return sw.toString();
    }

    public static class TwoInts {
        public int a = 1;
        public int b = 2;
    }

    abstract static class InternalA {
        @JsonView(Viewed.Internal.class)
        public int a;
    }

    abstract static class InternalB {
        @JsonView(Viewed.Internal.class)
        public int b;
    }

    @TempDir
    Path dir;

    // A property writer reports no views while Blackbird emits the class (and
    // its views otherwise), so emission must not ask again.
    @Test
    public void viewsReadOncePerPlan() throws Exception {
        Prebake.write(dir, mapper(true, null), List.of(Viewed.class));
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Object viewed = Prebake.in(owner, Viewed.class).getConstructor().newInstance();
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            String prebaked = writeAsPublic(mapper(false, module), viewed);
            assertTrue(module.prebakedCodecs().lookups().stream().anyMatch(l -> l.found()
                    && l.direction() == Direction.SERIALIZER), module.prebakedCodecs().lookups().toString());
            assertEquals(writeAsPublic(mapper(false, null), viewed), prebaked);
        }
    }

    // Which properties declare views is in the key: built with the view on a,
    // run with it on b, the writer built is not found.
    @Test
    @Tag("lenient")
    public void viewedPropertiesAreInTheKey() throws Exception {
        PrebakedCodecGenerator.Result r = Prebake.write(dir,
                JsonMapper.builder().addMixIn(TwoInts.class, InternalA.class).build(),
                List.of(TwoInts.class));
        assertTrue(r.classNames().stream().anyMatch(n -> n.contains(".BBWriter_")),
                r.classNames().toString());
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> twoInts = Prebake.in(owner, TwoInts.class);
            Object value = twoInts.getConstructor().newInstance();
            JsonMapper.Builder b = JsonMapper.builder().addMixIn(twoInts, InternalB.class);
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            assertEquals(writeAsPublic(b.build(), value), writeAsPublic(b.addModule(module).build(), value));
            assertEquals(List.of(TwoInts.class.getName() + " SERIALIZER not found"),
                    module.prebakedCodecs().lookups().stream().map(Object::toString).toList());
        }
    }
}
