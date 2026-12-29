package tools.jackson.module.blackbird.prebaked;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.BiFunction;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;
import tools.jackson.module.blackbird.internal.WriteHelpers;
import tools.jackson.module.blackbird.testutil.Prebake;
import tools.jackson.module.blackbird.testutil.Prebake.ChildFirstLoader;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * A shipped codec is used only if its class loader resolves the classes it
 * links (the superclass declaring a linked field, the types in a linked
 * member's descriptor, the Jackson and Blackbird classes generated code names)
 * to the classes the mapper resolved; otherwise the bean stays stock.
 */
public class PrebakedLoaderTest
{
    public static class Base {
        public int x;
    }

    public static class Bean extends Base {
        private int y;

        public int getY() {
            return y;
        }

        public void setY(int y) {
            this.y = y;
        }
    }

    public static final class Kid {
        public int n = 1;
    }

    // Kid is only in the getter's descriptor (a child arm).
    public static class GetterBean {
        private final Kid kid = new Kid();

        public Kid getKid() {
            return kid;
        }
    }

    // Kid is only in the field's descriptor.
    public static class FieldBean {
        public Kid kid = new Kid();
    }

    // Built is only in the build method's descriptor (of the builder's codec).
    @JsonDeserialize(builder = BuiltBuilder.class)
    public static final class Built {
        public int a;

        @Override
        public String toString() {
            return "Built(" + a + ")";
        }
    }

    @JsonPOJOBuilder(withPrefix = "with")
    public static class BuiltBuilder {
        private int a;

        public BuiltBuilder withA(int a) {
            this.a = a;
            return this;
        }

        public Built build() {
            Built b = new Built();
            b.a = a;
            return b;
        }
    }

    public static class KidGetterBase {
        public Kid getKid() {
            return new Kid();
        }
    }

    public static class KidGetterBean extends KidGetterBase { }

    @TempDir
    Path dir;

    // beans defines the test classes (so the beans) itself, and takes a class
    // that neither it nor its parent has (a codec) from codecs; codecs defines
    // what dir has (the codecs, and the copies written there) itself and asks
    // beans for the rest. A bean of beans gets its codec from codecs, whose
    // loader resolves the bean to the same class and a copy to its own.
    private static ChildFirstLoader beans() {
        return new ChildFirstLoader("beans", PrebakedLoaderTest.class.getClassLoader(),
                Prebake.testClasses());
    }

    private ChildFirstLoader codecs(ChildFirstLoader beans) throws Exception {
        ChildFirstLoader codecs = new ChildFirstLoader("codecs", beans, dir.toUri().toURL());
        beans.next(codecs);
        return codecs;
    }

    private void bake(Class<?> bake) throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(bake));
    }

    private void copy(Class<?> copy) throws Exception {
        Path file = dir.resolve(copy.getName().replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        try (InputStream in = copy.getResourceAsStream(
                copy.getName().substring(copy.getName().lastIndexOf('.') + 1) + ".class")) {
            Files.write(file, in.readAllBytes());
        }
    }

    // Control: the same loaders with no copy in dir use the codecs.
    @Test
    public void sameClassesUsed() throws Exception {
        bake(Bean.class);
        try (ChildFirstLoader beans = beans(); ChildFirstLoader codecs = codecs(beans)) {
            assertTrue(run(beans).stream().allMatch(Lookup::found));
        }
    }

    @Test
    public void supertypeDefinedAgainNotUsed() throws Exception {
        bake(Bean.class);
        copy(Base.class);
        try (ChildFirstLoader beans = beans(); ChildFirstLoader codecs = codecs(beans)) {
            assertNotSame(beans.loadClass(Base.class.getName()), codecs.loadClass(Base.class.getName()));
            assertSame(beans.loadClass(Bean.class.getName()), codecs.loadClass(Bean.class.getName()));
            assertTrue(run(beans).stream().noneMatch(Lookup::found));
        }
    }

    // The codec's loader has its own copy (already loaded) of a class that
    // only a linked member's descriptor names: the codec is not used, and
    // nothing fails.
    @Test
    public void getterReturnTypeDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(GetterBean.class, Kid.class, GetterBean.class,
                (m, bean) -> () -> m.writeValueAsString(bean.getConstructor().newInstance()),
                Direction.SERIALIZER);
    }

    @Test
    public void fieldTypeDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(FieldBean.class, Kid.class, FieldBean.class,
                (m, bean) -> () -> m.writeValueAsString(bean.getConstructor().newInstance()),
                Direction.SERIALIZER);
    }

    // A writer's loader with another copy of the helpers it calls.
    @Test
    public void writeHelpersDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(Bean.class, WriteHelpers.class, Bean.class,
                (m, bean) -> () -> m.writeValueAsString(bean.getConstructor().newInstance()),
                Direction.SERIALIZER);
    }

    // A reader's loader with another copy of a Jackson class that only the
    // generated code names (it reads tokens): without the check, the first
    // read threw a LinkageError.
    @Test
    public void jacksonClassDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(Bean.class, JsonToken.class, Bean.class,
                (m, bean) -> () -> m.writeValueAsString(m.readValue("{\"y\":5,\"x\":7}", bean)),
                Direction.SERIALIZER, Direction.DESERIALIZER);
    }

    @Test
    public void buildResultTypeDefinedAgainNotUsed() throws Exception {
        assertDescriptorTypeCopyNotUsed(Built.class, Built.class, BuiltBuilder.class,
                (m, bean) -> () -> String.valueOf(m.readValue("{\"a\":3}", bean)),
                Direction.DESERIALIZER);
    }

    // At build time: a bean whose own loader has another copy of the type its
    // (inherited) getter returns. The build JVM does not use the writer, so
    // it is not shipped, and is reported.
    @Test
    public void codecNotUsedAtBuildTimeIsNotShipped() throws Exception {
        copy(KidGetterBean.class);
        copy(Kid.class);
        try (ChildFirstLoader loader = new ChildFirstLoader("own-copy",
                PrebakedLoaderTest.class.getClassLoader(), dir.toUri().toURL())) {
            Class<?> bean = loader.loadClass(KidGetterBean.class.getName());
            assertNotSame(KidGetterBean.class, bean);
            List<String> reasons = new ArrayList<>();
            StaticCodecGenerator.Result r = StaticCodecGenerator.generate(
                    JsonMapper.builder().build(), List.of(bean), (t, why) -> reasons.add(why));
            assertEquals(List.of("no SERIALIZER codec for " + bean.getName()
                    + ": its class loader resolves a class it links to another class"), reasons);
            List<String> writers = r.classNames().entrySet().stream()
                    .filter(e -> e.getKey().contains(".BBWriter_")).map(Map.Entry::getValue)
                    .toList();
            assertEquals(List.of(Kid.class.getName()), writers, r.classNames().toString());
            assertEquals(r.classNames().size(), r.files().size());
        }
    }

    // use: with a mapper, on the class of bake's name in beans. The codecs
    // are used with no copy in dir (control), and not with the copy.
    private void assertDescriptorTypeCopyNotUsed(Class<?> bake, Class<?> copy, Class<?> codecBean,
            BiFunction<ObjectMapper, Class<?>, Callable<String>> use, Direction... directions)
            throws Exception {
        bake(bake);
        try (ChildFirstLoader beans = beans(); ChildFirstLoader codecs = codecs(beans)) {
            Class<?> bean = Prebake.in(beans, bake);
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            assertEquals(attempt(use.apply(JsonMapper.builder().build(), bean)),
                    attempt(use.apply(JsonMapper.builder().addModule(module).build(), bean)));
            assertTrue(lookups(module, codecBean, directions).stream().allMatch(Lookup::found));
        }
        copy(copy);
        try (ChildFirstLoader beans = beans(); ChildFirstLoader codecs = codecs(beans)) {
            Class<?> bean = Prebake.in(beans, bake);
            assertNotSame(beans.loadClass(copy.getName()), codecs.loadClass(copy.getName()));
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper bb = JsonMapper.builder().addModule(module).build();
            String expected = attempt(use.apply(JsonMapper.builder().build(), bean));
            assertEquals(expected, attempt(use.apply(bb, bean)));
            assertEquals(expected, attempt(use.apply(bb, bean)));
            assertTrue(lookups(module, codecBean, directions).stream().noneMatch(Lookup::found));
        }
    }

    // The lookups of the bean: one in each of the directions used, no other.
    private static List<Lookup> lookups(BlackbirdModule module, Class<?> bean,
            Direction... directions) {
        List<Lookup> lookups = module.prebakedCodecs().lookups().stream()
                .filter(l -> l.beanClassName().equals(bean.getName())).toList();
        assertEquals(List.of(directions), lookups.stream().map(Lookup::direction).toList(),
                module.prebakedCodecs().lookups().toString());
        return lookups;
    }

    // Writes and reads a Bean of beans; as plain Jackson does, and the lookups.
    private static List<Lookup> run(ClassLoader beans) throws Exception {
        Class<?> bean = Prebake.in(beans, Bean.class);
        BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
        ObjectMapper plain = JsonMapper.builder().build();
        ObjectMapper bb = JsonMapper.builder().addModule(module).build();
        Object b = plain.readValue("{\"x\":1,\"y\":2}", bean);
        assertEquals(attempt(() -> plain.writeValueAsString(b)),
                attempt(() -> bb.writeValueAsString(b)));
        String json = "{\"y\":5,\"x\":7}";
        assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(json, bean))),
                attempt(() -> bb.writeValueAsString(bb.readValue(json, bean))));
        List<Lookup> lookups = module.prebakedCodecs().lookups();
        assertEquals(2, lookups.size(), lookups.toString());
        return lookups;
    }
}
