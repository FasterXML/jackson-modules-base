package tools.jackson.module.blackbird.prebaked;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;
import tools.jackson.module.blackbird.internal.ValueWriter;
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

    // Defines the test classes (so the beans) and what dir has (the codecs, and
    // the copies written there) itself.
    private ChildFirstLoader beans() throws Exception {
        return Prebake.owner(dir);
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

    @Test
    public void codecsOfTheBeansLoaderUsed() throws Exception {
        bake(Bean.class);
        try (ChildFirstLoader beans = beans()) {
            assertTrue(run(beans).stream().allMatch(Lookup::found));
        }
    }

    // The bean's loader takes the codec classes from another loader, whose
    // package of that name is another package to the JVM.
    @Test
    public void codecsOfAnotherLoaderNotUsed() throws Exception {
        bake(Bean.class);
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLoaderTest.class.getClassLoader(), Prebake.testClasses());
                ChildFirstLoader codecs = new ChildFirstLoader("codecs", beans,
                        dir.toUri().toURL())) {
            beans.next(codecs);
            assertTrue(run(beans).stream().noneMatch(Lookup::found));
        }
    }

    // A jar whose manifest seals its packages admits no codec class of another
    // one: the bean stays stock.
    @Test
    public void codecsOfASealedPackageNotUsed() throws Exception {
        bake(Bean.class);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.SEALED, "true");
        Path jar = Files.createTempFile("sealed", ".jar");
        try {
            try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
                for (Class<?> c : List.of(Bean.class, Base.class)) {
                    String file = c.getName().replace('.', '/') + ".class";
                    out.putNextEntry(new JarEntry(file));
                    try (InputStream in = c.getClassLoader().getResourceAsStream(file)) {
                        in.transferTo(out);
                    }
                }
            }
            try (ChildFirstLoader beans = new ChildFirstLoader("sealed",
                    PrebakedLoaderTest.class.getClassLoader(), jar.toUri().toURL(),
                    dir.toUri().toURL())) {
                assertTrue(run(beans).stream().noneMatch(Lookup::found));
            }
        } finally {
            Files.delete(jar);
        }
    }

    // A property inherited from a class of the parent loader: left to stock,
    // in a codec that is used.
    @Test
    public void superclassOfAnotherLoader() throws Exception {
        copy(Bean.class);
        try (ChildFirstLoader build = new ChildFirstLoader("build",
                PrebakedLoaderTest.class.getClassLoader(), dir.toUri().toURL())) {
            Prebake.write(dir, JsonMapper.builder().build(), List.of(Prebake.in(build, Bean.class)));
        }
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLoaderTest.class.getClassLoader(), dir.toUri().toURL())) {
            assertSame(Base.class, Prebake.in(beans, Bean.class).getSuperclass());
            assertTrue(run(beans).stream().allMatch(Lookup::found));
        }
    }

    @Test
    public void internalClassDefinedAgainNotUsed() throws Exception {
        assertNotUsedWithCopyOf(ValueWriter.class);
    }

    // A Jackson class that only the generated code names.
    @Test
    public void jacksonClassDefinedAgainNotUsed() throws Exception {
        assertNotUsedWithCopyOf(JsonToken.class);
    }

    // At build time: a bean whose own loader has another copy of the type its
    // (inherited) getter returns. The writer leaves that property to stock, so
    // it links neither copy and is shipped.
    @Test
    public void propertyOfAnotherLoadersTypeStaysStock() throws Exception {
        copy(KidGetterBean.class);
        copy(Kid.class);
        try (ChildFirstLoader loader = new ChildFirstLoader("own-copy",
                PrebakedLoaderTest.class.getClassLoader(), dir.toUri().toURL())) {
            Class<?> bean = loader.loadClass(KidGetterBean.class.getName());
            assertNotSame(KidGetterBean.class, bean);
            List<String> reasons = new ArrayList<>();
            StaticCodecGenerator.Result r = StaticCodecGenerator.generate(
                    JsonMapper.builder().build(), List.of(bean), (t, why) -> reasons.add(why));
            assertEquals(List.of(), reasons);
            List<String> writers = r.classNames().entrySet().stream()
                    .filter(e -> e.getKey().contains(".BBWriter_")).map(Map.Entry::getValue)
                    .toList();
            assertEquals(Set.of(bean.getName(), Kid.class.getName()), Set.copyOf(writers),
                    r.classNames().toString());
            assertEquals(r.classNames().size(), r.files().size());
        }
    }

    // The bean's loader has a copy of a class that every codec links: the
    // codecs are not used, and nothing fails.
    private void assertNotUsedWithCopyOf(Class<?> copy) throws Exception {
        bake(Bean.class);
        copy(copy);
        try (ChildFirstLoader beans = beans()) {
            assertNotSame(copy, beans.loadClass(copy.getName()));
            assertTrue(run(beans).stream().noneMatch(Lookup::found));
        }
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
