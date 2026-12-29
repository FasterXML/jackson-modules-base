package tools.jackson.module.blackbird.prebaked;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.ref.WeakReference;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.ser.std.ToStringSerializer;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/** PrebakedCodecs records, per bean class and direction, whether a prebaked codec was found. */
@Tag("lenient")
public class PrebakedLookupsTest
{
    public static class Other {
        public int o;
    }

    abstract static class ToStringN {
        @JsonSerialize(using = ToStringSerializer.class)
        abstract int getN();
    }

    public static class Leaf {
        private int v;

        public int getV() { return v; }
        public void setV(int v) { this.v = v; }
    }

    @TempDir
    Path dir;

    // Codecs of Good, baked into dir.
    private PrebakedCodecGenerator.Result bake() throws Exception {
        return Prebake.write(dir, JsonMapper.builder().build(), List.of(GenerateModels.Good.class));
    }

    private static boolean found(PrebakedCodecs codecs, Class<?> bean, Direction d) {
        List<Boolean> found = codecs.lookups().stream()
                .filter(l -> l.beanClassName().equals(bean.getName()) && l.direction() == d)
                .map(Lookup::found).toList();
        assertEquals(1, found.size(), bean.getName() + " " + d + ": " + codecs.lookups());
        return found.get(0);
    }

    @Test
    public void foundAndNotFound() throws Exception {
        bake();
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            PrebakedCodecs codecs = module.prebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();

            Object good = mapper.readValue("{\"n\":3}", Prebake.in(owner, GenerateModels.Good.class));
            assertEquals("{\"n\":3}", mapper.writeValueAsString(good));
            mapper.writeValueAsString(mapper.readValue("{\"o\":1}", Prebake.in(owner, Other.class)));
            assertTrue(found(codecs, GenerateModels.Good.class, Direction.SERIALIZER));
            assertTrue(found(codecs, GenerateModels.Good.class, Direction.DESERIALIZER));
            assertFalse(found(codecs, Other.class, Direction.SERIALIZER));
            assertFalse(found(codecs, Other.class, Direction.DESERIALIZER));

            assertEquals("Blackbird prebaked codecs: 2 found, 2 not found"
                    + " (distinct bean class and direction lookups)", codecs.summary());
        }
    }

    public static class Deep {
        public List<List<List<List<List<List<List<List<Leaf>>>>>>>> getDeep() {
            return List.of(List.of(List.of(List.of(List.of(List.of(List.of(List.of(
                    new Leaf()))))))));
        }
    }

    // A bean inside a chain of containers is reached however long the chain.
    @Test
    public void beanInsideNestedContainersServedByShippedCodecs() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(Deep.class));
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            assertEquals("{\"deep\":[[[[[[[[{\"v\":0}]]]]]]]]}", mapper.writeValueAsString(
                    Prebake.in(owner, Deep.class).getConstructor().newInstance()));
            assertTrue(found(module.prebakedCodecs(), Leaf.class, Direction.SERIALIZER));
        }
    }

    public static class Ref {
        public Optional<Leaf> getLeaf() {
            return Optional.of(new Leaf());
        }
    }

    // A bean inside a reference type (here Optional) is reached too.
    @Test
    public void beanInsideReferenceTypeServedByShippedCodecs() throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(Ref.class));
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            assertEquals("{\"leaf\":{\"v\":0}}", mapper.writeValueAsString(
                    Prebake.in(owner, Ref.class).getConstructor().newInstance()));
            assertTrue(found(module.prebakedCodecs(), Leaf.class, Direction.SERIALIZER));
        }
    }

    @Test
    public void planDiffers() throws Exception {
        bake();
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> bean = Prebake.in(owner, GenerateModels.Good.class);
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            PrebakedCodecs codecs = module.prebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder()
                    .addMixIn(bean, ToStringN.class).addModule(module).build();
            Object good = JsonMapper.builder().build().readValue("{\"n\":5}", bean);
            assertEquals("{\"n\":\"5\"}", mapper.writeValueAsString(good));
            assertFalse(found(codecs, GenerateModels.Good.class, Direction.SERIALIZER));
        }
    }

    // A class of the bean's name defined by a loader whose parent has the
    // shipped codecs: they link the bean class their own loader resolves
    // (the test loader's), so they are not used.
    @Test
    public void classLoaderMismatch() throws Exception {
        Set<String> codecNames = bake().classNames();
        try (URLClassLoader codecLoader = Prebake.loader(dir)) {
            OwnGoodLoader foreignLoader = new OwnGoodLoader(codecLoader);
            Class<?> foreign = foreignLoader.loadClass(GenerateModels.Good.class.getName());
            assertNotSame(GenerateModels.Good.class, foreign);
            for (String codec : codecNames) {
                assertSame(codecLoader, Class.forName(codec, false, foreignLoader).getClassLoader());
            }
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            PrebakedCodecs codecs = module.prebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            Object value = mapper.readValue("{\"n\":4}", foreign);
            assertSame(foreign, value.getClass());
            assertEquals("{\"n\":4}", mapper.writeValueAsString(value));
            assertFalse(found(codecs, foreign, Direction.SERIALIZER));
            assertFalse(found(codecs, foreign, Direction.DESERIALIZER));
        }
    }

    // Module discovery, before or after the registration, does not replace a
    // prebaked module; alone, it generates codecs at run time.
    @Test
    public void prebakedModuleWithModuleDiscovery() throws Exception {
        bake();
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> good = Prebake.in(owner, GenerateModels.Good.class);
            for (boolean discoverFirst : new boolean[] { false, true }) {
                PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
                JsonMapper.Builder b = JsonMapper.builder();
                ObjectMapper mapper = (discoverFirst ? b.findAndAddModules().addModule(module)
                        : b.addModule(module).findAndAddModules()).build();
                assertEquals("{\"n\":3}", mapper.writeValueAsString(
                        mapper.readValue("{\"n\":3}", good)));
                assertSame(owner, rootWriter(mapper, good).getClass().getClassLoader(),
                        "discovery first: " + discoverFirst);
                assertTrue(found(module.prebakedCodecs(), good, Direction.SERIALIZER));
                assertTrue(found(module.prebakedCodecs(), good, Direction.DESERIALIZER));
            }
        }
        assertTrue(rootWriter(JsonMapper.builder().findAndAddModules().build(), GenerateModels.Good.class)
                .getClass().isHidden());
    }

    private static Object rootWriter(ObjectMapper mapper, Class<?> bean) {
        return mapper._serializationContext().findRootValueSerializer(mapper.constructType(bean));
    }

    // Kept alone, the report does not keep the class loader of the beans and
    // their codecs.
    @Test
    public void reportDoesNotKeepTheLoader() throws Exception {
        bake();
        List<WeakReference<ClassLoader>> loader = new ArrayList<>();
        PrebakedCodecs codecs = usedOnce(loader);
        for (int i = 0; i < 50 && loader.get(0).get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(loader.get(0).get(), "the class loader of the codecs is kept");
        assertTrue(found(codecs, GenerateModels.Good.class, Direction.SERIALIZER));
        assertTrue(found(codecs, GenerateModels.Good.class, Direction.DESERIALIZER));
    }

    // An owner of Good and its codecs, whose Good a mapper uses; only the
    // report is returned.
    private PrebakedCodecs usedOnce(List<WeakReference<ClassLoader>> loader) throws Exception {
        try (URLClassLoader owner = Prebake.owner(dir)) {
            loader.add(new WeakReference<>(owner));
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            mapper.writeValueAsString(mapper.readValue("{\"n\":3}",
                    Prebake.in(owner, GenerateModels.Good.class)));
            return module.prebakedCodecs();
        }
    }

    // strict(): a missing codec stops the use of the bean, also
    // in a module read back from a JDK stream; a type that Blackbird does not
    // support does not.
    @Test
    public void strict() throws Exception {
        bake();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(BlackbirdModule.withPrebakedCodecs().strict());
        }
        PrebakedBlackbirdModule readBack;
        try (ObjectInputStream in = new ObjectInputStream(
                new ByteArrayInputStream(bytes.toByteArray()))) {
            readBack = (PrebakedBlackbirdModule) in.readObject();
        }
        for (PrebakedBlackbirdModule module : List.of(
                BlackbirdModule.withPrebakedCodecs().strict(), readBack)) {
            try (URLClassLoader owner = Prebake.owner(dir)) {
                ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
                Object good = mapper.readValue("{\"n\":3}",
                        Prebake.in(owner, GenerateModels.Good.class));
                assertEquals("{\"n\":3}", mapper.writeValueAsString(good));
                for (Executable use : List.<Executable>of(
                        () -> mapper.writeValueAsString(new Other()),
                        () -> mapper.readValue("{\"o\":1}", Other.class))) {
                    String message = assertThrows(RuntimeException.class, use).getMessage();
                    assertTrue(message.contains("No usable prebaked ")
                            && message.contains(Other.class.getName()), message);
                }
                assertFalse(found(module.prebakedCodecs(), Other.class, Direction.SERIALIZER));
                assertEquals("{\"x\":1.0,\"y\":2.0}", mapper.writeValueAsString(
                        new java.awt.geom.Point2D.Double(1, 2)));
            }
        }
    }

    // Defines its own GenerateModels$Good; everything else from the parent.
    static final class OwnGoodLoader extends ClassLoader
    {
        OwnGoodLoader(ClassLoader parent) {
            super("own-good", parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                if (!name.equals(GenerateModels.Good.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                Class<?> c = findLoadedClass(name);
                if (c == null) {
                    try (InputStream in = PrebakedLookupsTest.class.getResourceAsStream(
                            "GenerateModels$Good.class")) {
                        byte[] b = in.readAllBytes();
                        c = defineClass(name, b, 0, b.length);
                    } catch (java.io.IOException e) {
                        throw new ClassNotFoundException(name, e);
                    }
                }
                return c;
            }
        }
    }
}
