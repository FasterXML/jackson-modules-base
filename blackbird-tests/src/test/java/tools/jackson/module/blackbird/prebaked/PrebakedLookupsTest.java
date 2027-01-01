package tools.jackson.module.blackbird.prebaked;

import java.awt.Point;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.ref.WeakReference;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.sql.DriverPropertyInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.DeserializationConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonPOJOBuilder;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.ValueDeserializerModifier;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.deser.jdk.StackTraceElementDeserializer;
import tools.jackson.databind.introspect.AnnotatedClass;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.ser.std.ToStringSerializer;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.PrebakedCodecs;
import tools.jackson.module.blackbird.internal.ValueWriter;
import tools.jackson.module.blackbird.prebaked.GenerateModels.Good;
import tools.jackson.module.blackbird.testutil.Prebake.ChildFirstLoader;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Which shipped codecs a mapper uses, and PrebakedCodecs' record of them. A
 * codec is used only if the bean's own class loader defines it and resolves the
 * classes it links to the classes the mapper resolved. Otherwise the bean stays
 * stock.
 */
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

    public static class Holder {
        public Leaf leaf;
    }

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

    public static class NearBase extends Base { }

    public interface HasX {
        default int getX() { return 7; }
    }

    // Inherits x from a class that its own loader does not ask for.
    public static class FarBean extends NearBase {
        public int y;
    }

    public static class LeafBase {
        private Leaf leaf;

        public Leaf getLeaf() { return leaf; }
        public void setLeaf(Leaf leaf) { this.leaf = leaf; }
    }

    // Inherits a property whose type is of the other loader too.
    public static class LeafBean extends LeafBase {
        public int y;
    }

    public static class DefaultMethodBean implements HasX {
        public int y;
        public void setX(int x) { }
    }

    public static class KidGetterBase {
        public Kid getKid() {
            return new Kid();
        }
    }

    public static class KidGetterBean extends KidGetterBase { }

    public static class PackageBase {
        @JsonProperty int x;
    }

    public static class PackageBean extends PackageBase {
        public int y;
    }

    enum PackageEnum { A }

    // Only the type of its setter is of another loader.
    public static class EnumBean {
        private PackageEnum e;

        public String getE() { return e.name(); }
        public void setE(PackageEnum e) { this.e = e; }
    }

    private static final String BEAN = "{\"y\":5,\"x\":7}";
    private static final String GOOD = "{\"n\":3}";

    // Of the reader and the writer
    private static final List<Boolean> USED = List.of(true, true);
    private static final List<Boolean> STOCK = List.of(false, false);

    @TempDir
    Path dir;

    private PrebakedCodecGenerator.Result bake(Class<?> type) throws Exception {
        return Prebake.write(dir, JsonMapper.builder().build(), List.of(type));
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
    public void foundAndNotFound() throws Exception {
        bake(Good.class);
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            PrebakedCodecs codecs = module.prebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();

            Object good = mapper.readValue("{\"n\":3}", Prebake.in(owner, Good.class));
            assertEquals("{\"n\":3}", mapper.writeValueAsString(good));
            mapper.writeValueAsString(mapper.readValue("{\"o\":1}", Prebake.in(owner, Other.class)));
            String goodName = Good.class.getName();
            String otherName = Other.class.getName();
            assertEquals(List.of(new Lookup(goodName, Direction.SERIALIZER, true),
                    new Lookup(goodName, Direction.DESERIALIZER, true),
                    new Lookup(otherName, Direction.SERIALIZER, false),
                    new Lookup(otherName, Direction.DESERIALIZER, false)), codecs.lookups());
        }
    }

    public static class Deep {
        public List<List<List<List<List<List<List<List<Leaf>>>>>>>> getDeep() {
            return List.of(List.of(List.of(List.of(List.of(List.of(List.of(List.of(
                    new Leaf()))))))));
        }
    }

    public static class Ref {
        public Optional<Leaf> getLeaf() {
            return Optional.of(new Leaf());
        }
    }

    // A bean inside a chain of containers, however long, or inside a reference
    // type is reached.
    @Test
    public void beanInsideContainersServedByShippedCodecs() throws Exception {
        for (Class<?> type : List.of(Deep.class, Ref.class)) {
            Path own = dir.resolve(type.getSimpleName());
            Prebake.write(own, JsonMapper.builder().build(), List.of(type));
            try (URLClassLoader owner = Prebake.owner(own)) {
                PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
                ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
                assertEquals(JsonMapper.builder().build()
                                .writeValueAsString(type.getConstructor().newInstance()),
                        mapper.writeValueAsString(
                                Prebake.in(owner, type).getConstructor().newInstance()));
                assertTrue(found(module.prebakedCodecs(), Leaf.class, Direction.SERIALIZER));
            }
        }
    }

    public static class Named {
        public int a = 1;
        public int b = 2;
    }

    // Leaves b out of the (de)serializer that it gets, if that is a stock one.
    private static SimpleModule withoutB() {
        return new SimpleModule("withoutB")
                .setDeserializerModifier(new ValueDeserializerModifier() {
                    private static final long serialVersionUID = 1L;
                    @Override
                    public ValueDeserializer<?> modifyDeserializer(DeserializationConfig config,
                            BeanDescription.Supplier ref, ValueDeserializer<?> d) {
                        return (d instanceof BeanDeserializerBase b)
                                ? b.withByNameInclusion(Set.of("b"), null) : d;
                    }
                });
    }

    // The generator plans what the mapper does at run time, also where
    // another module's modifier depends on the position of Blackbird.
    @Test
    public void generatorKeepsThePositionOfBlackbird() throws Exception {
        for (boolean blackbirdFirst : new boolean[] { true, false }) {
            for (BlackbirdModule registered : List.of(new BlackbirdModule(),
                    new BlackbirdModule().strict(), BlackbirdModule.withPrebakedCodecs())) {
                Path own = Files.createTempDirectory(dir, "position");
                Prebake.write(own, mapper(blackbirdFirst, registered), List.of(Named.class));
                try (URLClassLoader owner = Prebake.owner(own)) {
                    PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
                    mapper(blackbirdFirst, module).readValue("{\"a\":3}",
                            Prebake.in(owner, Named.class));
                    // Blackbird in the last position: the other modifier replaces its placeholder.
                    assertEquals(blackbirdFirst ? List.of(new Lookup(Named.class.getName(),
                            Direction.DESERIALIZER, true)) : List.of(),
                            module.prebakedCodecs().lookups(), registered.toString());
                }
            }
        }
    }

    private static ObjectMapper mapper(boolean blackbirdFirst, BlackbirdModule blackbird) {
        JsonMapper.Builder b = JsonMapper.builder();
        return (blackbirdFirst ? b.addModule(blackbird).addModule(withoutB())
                : b.addModule(withoutB()).addModule(blackbird)).build();
    }

    @Test
    public void planDiffers() throws Exception {
        bake(Good.class);
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> bean = Prebake.in(owner, Good.class);
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            PrebakedCodecs codecs = module.prebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder()
                    .addMixIn(bean, ToStringN.class).addModule(module).build();
            Object good = JsonMapper.builder().build().readValue("{\"n\":5}", bean);
            assertEquals("{\"n\":\"5\"}", mapper.writeValueAsString(good));
            assertFalse(found(codecs, Good.class, Direction.SERIALIZER));
        }
    }

    // Module discovery, before or after the registration, does not replace a
    // prebaked module; alone, it generates codecs at run time.
    @Test
    public void prebakedModuleWithModuleDiscovery() throws Exception {
        bake(Good.class);
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> good = Prebake.in(owner, Good.class);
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
        assertTrue(rootWriter(JsonMapper.builder().findAndAddModules().build(), Good.class)
                .getClass().isHidden());
    }

    // The mapper then has no Blackbird module among its modules.
    @Test
    public void setUpByAnotherModule() {
        ObjectMapper mapper = JsonMapper.builder().addModule(new SimpleModule("other") {
            private static final long serialVersionUID = 1L;
            @Override
            public void setupModule(SetupContext context) {
                super.setupModule(context);
                new BlackbirdModule().setupModule(context);
            }
        }).build();
        assertTrue(rootWriter(mapper, Good.class).getClass().isHidden());
    }

    // strict(): a missing codec stops the use of the bean, also
    // in a module read back from a JDK stream; a type that Blackbird does not
    // support does not.
    @Test
    public void strict() throws Exception {
        bake(Good.class);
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
                        Prebake.in(owner, Good.class));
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

    @Test
    public void codecsOfTheBeansLoaderUsed() throws Exception {
        bake(Bean.class);
        try (ChildFirstLoader beans = Prebake.owner(dir)) {
            assertEquals(USED, use(Prebake.in(beans, Bean.class), BEAN));
        }
    }

    // The bean's loader takes the codec classes from another loader, whose
    // package of that name is another package to the JVM.
    @Test
    public void codecsOfAnotherLoaderNotUsed() throws Exception {
        bake(Bean.class);
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLookupsTest.class.getClassLoader(), Prebake.testClasses());
                ChildFirstLoader codecs = new ChildFirstLoader("codecs", beans,
                        dir.toUri().toURL())) {
            beans.next(codecs);
            assertEquals(STOCK, use(Prebake.in(beans, Bean.class), BEAN));
        }
        // From its parent
        try (URLClassLoader codecs = Prebake.loader(dir);
                ChildFirstLoader beans = new ChildFirstLoader("beans", codecs,
                        Prebake.testClasses())) {
            assertEquals(STOCK, use(Prebake.in(beans, Bean.class), BEAN));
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
                    PrebakedLookupsTest.class.getClassLoader(), jar.toUri().toURL(),
                    dir.toUri().toURL())) {
                assertEquals(STOCK, use(Prebake.in(beans, Bean.class), BEAN));
            }
        } finally {
            Files.delete(jar);
        }
    }

    // A property inherited from a class of the parent loader.
    @Test
    public void superclassOfAnotherLoader() throws Exception {
        for (Class<?> type : List.of(Bean.class, FarBean.class, DefaultMethodBean.class)) {
            copy(type);
            try (ChildFirstLoader build = new ChildFirstLoader("build",
                    PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
                PrebakedCodecGenerator.Result r = Prebake.write(dir, JsonMapper.builder().build(),
                        List.of(Prebake.in(build, type)));
                // The same codecs serve an application with one loader.
                assertEquals(2, r.classNames().size(), r.classNames().toString());
                assertEquals(List.of(), r.unaccelerated());
            }
            try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                    PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
                assertSame(type.getSuperclass(), Prebake.in(beans, type).getSuperclass());
                assertEquals(USED, use(Prebake.in(beans, type), BEAN));
            }
            try (ChildFirstLoader beans = Prebake.owner(dir)) {
                assertEquals(USED, use(Prebake.in(beans, type), BEAN));
            }
        }
    }

    // The bean's loader has another copy of the class that declares the property,
    // which stays stock.
    @Test
    public void copyOfTheDeclaringClass() throws Exception {
        copy(FarBean.class);
        copy(Base.class);
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            Class<?> bean = Prebake.in(beans, FarBean.class);
            PrebakedCodecGenerator.Result r = Prebake.write(dir, JsonMapper.builder().build(),
                    List.of(bean));
            assertEquals(List.of("x", "x"), r.unaccelerated().stream()
                    .map(PrebakedCodecGenerator.Unaccelerated::propertyName)
                    .filter(Objects::nonNull).toList(), r.unaccelerated().toString());
            assertEquals(USED, use(bean, BEAN));
        }
    }

    @Test
    public void propertyTypeOfAnotherLoader() throws Exception {
        copy(LeafBean.class);
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            Class<?> bean = Prebake.in(beans, LeafBean.class);
            PrebakedCodecGenerator.Result r = Prebake.write(dir, JsonMapper.builder().build(),
                    List.of(bean));
            assertEquals(List.of(), r.unaccelerated());
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            String json = "{\"leaf\":{\"v\":3},\"y\":5}";
            assertEquals(json, mapper.writeValueAsString(mapper.readValue(json, bean)));
            assertEquals(List.of(true, true), module.prebakedCodecs().lookups().stream()
                    .filter(l -> l.beanClassName().equals(bean.getName())).map(Lookup::found).toList());
        }
    }

    // Generated like that, and the application has one loader for both, as a
    // packaged one can: other codecs, that link the package-private field.
    @Test
    public void superclassOfAnotherLoaderOnlyAtBuildTime() throws Exception {
        Class<?> type = PackageBean.class;
        copy(type);
        PrebakedCodecGenerator.Result r;
        try (ChildFirstLoader build = new ChildFirstLoader("build",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            r = Prebake.write(dir, JsonMapper.builder().build(),
                    List.of(Prebake.in(build, type)));
        }
        assertEquals(4, r.classNames().size(), r.classNames().toString());
        assertEquals(Set.of(type.getName()), Set.copyOf(r.codecOwners().values()));
        // Of the reader and the writer, for the loaders of the build alone.
        assertEquals(List.of("x", "x"), r.unaccelerated().stream()
                .map(PrebakedCodecGenerator.Unaccelerated::propertyName).toList(),
                r.unaccelerated().toString());
        try (ChildFirstLoader beans = Prebake.owner(dir)) {
            Class<?> bean = Prebake.in(beans, type);
            assertSame(beans, bean.getSuperclass().getClassLoader());
            assertEquals(USED, use(bean, BEAN));
        }
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            assertEquals(USED, use(Prebake.in(beans, type), BEAN));
        }
    }

    @Test
    public void setterTypeOfAnotherLoaderOnlyAtBuildTime() throws Exception {
        copy(EnumBean.class);
        try (ChildFirstLoader build = new ChildFirstLoader("build",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            Prebake.write(dir, JsonMapper.builder().build(),
                    List.of(Prebake.in(build, EnumBean.class)));
        }
        try (ChildFirstLoader beans = Prebake.owner(dir)) {
            assertEquals(USED, use(Prebake.in(beans, EnumBean.class), "{\"e\":\"A\"}"));
        }
    }

    // Generated with the superclass in the bean's own loader: another plan.
    @Test
    public void superclassOfAnotherLoaderOnlyAtRunTime() throws Exception {
        bake(PackageBean.class);
        copy(PackageBean.class);
        try (ChildFirstLoader beans = new ChildFirstLoader("beans",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            assertSame(PackageBase.class, Prebake.in(beans, PackageBean.class).getSuperclass());
            assertEquals(STOCK, use(Prebake.in(beans, PackageBean.class), BEAN));
        }
    }

    // Holder in the loader of an application and its property type in the
    // parent loader: the owners tell where to define each codec.
    @Test
    public void codecsPlacedByOwner() throws Exception {
        Path app = Files.createDirectory(dir.resolve("app"));
        Path parent = Files.createDirectory(dir.resolve("parent"));
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(Holder.class));
        assertEquals(r.classNames(), r.codecOwners().keySet());
        assertEquals(Set.of(Holder.class.getName(), Leaf.class.getName()),
                Set.copyOf(r.codecOwners().values()));
        for (Map.Entry<String, String> codec : r.codecOwners().entrySet()) {
            Path to = codec.getValue().equals(Holder.class.getName()) ? app : parent;
            String path = codec.getKey().replace('.', '/') + ".class";
            Files.createDirectories(to.resolve(path).getParent());
            Files.write(to.resolve(path), r.files().get(path));
        }
        for (Class<?> c : List.of(Holder.class, Leaf.class)) {
            copy(c);
            Path file = Path.of(c.getName().replace('.', '/') + ".class");
            Files.move(dir.resolve(file), ((c == Holder.class) ? app : parent).resolve(file));
        }
        try (ChildFirstLoader p = new ChildFirstLoader("parent",
                        PrebakedLookupsTest.class.getClassLoader(), parent.toUri().toURL());
                ChildFirstLoader a = new ChildFirstLoader("app", p, app.toUri().toURL())) {
            Class<?> holder = Prebake.in(a, Holder.class);
            assertSame(p, Prebake.in(a, Leaf.class).getClassLoader());
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            String json = "{\"leaf\":{\"v\":3}}";
            assertEquals(json, mapper.writeValueAsString(mapper.readValue(json, holder)));
            List<Lookup> lookups = module.prebakedCodecs().lookups();
            assertEquals(4, lookups.size(), lookups.toString());
            assertTrue(lookups.stream().allMatch(Lookup::found), lookups.toString());
        }
    }

    public static class BuildBase {
        protected int a;

        public Built build() {
            Built b = new Built();
            b.a = a;
            return b;
        }
    }

    @JsonPOJOBuilder(withPrefix = "with")
    public static class InheritingBuilder extends BuildBase {
        public InheritingBuilder withA(int a) {
            this.a = a;
            return this;
        }
    }

    // At build time: the builder's loader has another copy of the type that the
    // inherited build method returns. Its codec does not link that method.
    @Test
    public void buildMethodOfAnotherLoader() throws Exception {
        copy(InheritingBuilder.class);
        copy(Built.class);
        try (ChildFirstLoader loader = new ChildFirstLoader("own-copy",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            Class<?> builder = Prebake.in(loader, InheritingBuilder.class);
            assertSame(BuildBase.class, builder.getSuperclass());
            JsonMapper.Builder config = JsonMapper.builder().annotationIntrospector(new JacksonAnnotationIntrospector() {
                @Override
                public Class<?> findPOJOBuilder(MapperConfig<?> c, AnnotatedClass ac) {
                    return (ac.getRawType() == Built.class) ? builder : super.findPOJOBuilder(c, ac);
                }
            });
            PrebakedCodecGenerator.Result r = Prebake.write(dir, config.build(), List.of(Built.class));
            assertTrue(r.codecOwners().containsValue(builder.getName()), r.codecOwners().toString());
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            assertEquals("Built(3)", config.addModule(module).build()
                    .readValue("{\"a\":3}", Built.class).toString());
            assertEquals(List.of(true), module.prebakedCodecs().lookups().stream()
                    .map(Lookup::found).toList());
        }
    }

    // The codecs are for an application with one loader, which the report says.
    @Test
    public void loaderThatDoesNotSeeBlackbird() throws Exception {
        copy(Kid.class);
        ClassLoader all = PrebakedLookupsTest.class.getClassLoader();
        ClassLoader noBlackbird = new ClassLoader(all) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (name.startsWith("tools.jackson.module.blackbird.internal.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };
        try (ChildFirstLoader loader = new ChildFirstLoader("beans", noBlackbird,
                dir.toUri().toURL())) {
            PrebakedCodecGenerator.Result r = Prebake.write(dir, JsonMapper.builder().build(),
                    List.of(Prebake.in(loader, Kid.class)));
            assertEquals(2, r.classNames().size(), r.classNames().toString());
            assertEquals(List.of("its class loader does not see Blackbird",
                    "its class loader does not see Blackbird"), r.unaccelerated().stream()
                            .map(PrebakedCodecGenerator.Unaccelerated::reason).toList());
        }
    }

    @Test
    public void ownerOfABuilderBasedReader() throws Exception {
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(Built.class));
        assertEquals(Set.of(Built.class.getName(), BuiltBuilder.class.getName()),
                Set.copyOf(r.codecOwners().values()));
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
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            Class<?> bean = loader.loadClass(KidGetterBean.class.getName());
            assertNotSame(KidGetterBean.class, bean);
            List<String> reasons = new ArrayList<>();
            PrebakedCodecGenerator.Result r = Prebake.generate(
                    JsonMapper.builder().build(), List.of(bean), (t, why) -> reasons.add(why));
            assertEquals(List.of(), reasons);
            assertEquals(Set.of(bean.getName(), Kid.class.getName()),
                    Set.copyOf(Prebake.beans(r)));
            assertEquals(r.classNames().size(), Prebake.classFiles(r).size());
        }
    }

    // At build time: no codec works in the bean's loader, also none for one
    // loader. One failure for each direction, and nothing else.
    @Test
    public void codecThatNeverWorksReportedOnce() throws Exception {
        copy(Kid.class);
        copy(ValueWriter.class);
        try (ChildFirstLoader loader = new ChildFirstLoader("own-copy",
                PrebakedLookupsTest.class.getClassLoader(), dir.toUri().toURL())) {
            PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                    JsonMapper.builder().build(), List.of(Prebake.in(loader, Kid.class)));
            assertEquals(Set.of(), r.classNames());
            assertEquals(List.of(true, true), r.unaccelerated().stream()
                    .map(PrebakedCodecGenerator.Unaccelerated::isFailure).toList(),
                    r.unaccelerated().toString());
        }
    }

    // The bean's loader has a copy of a class that every codec links: the
    // codecs are not used, and nothing fails.
    private void assertNotUsedWithCopyOf(Class<?> copy) throws Exception {
        bake(Bean.class);
        copy(copy);
        try (ChildFirstLoader beans = Prebake.owner(dir)) {
            assertNotSame(copy, beans.loadClass(copy.getName()));
            assertEquals(STOCK, use(Prebake.in(beans, Bean.class), BEAN));
        }
    }

    // The bean's own loader is asked, never the thread's, also when that one sees
    // a class of the codec's name. A mapper made under one context loader and used under another finds
    // what one made and used without any does.
    @Test
    public void sameWhateverTheContextLoader() throws Exception {
        Set<String> codecs = bake(Good.class).classNames();
        try (URLClassLoader own = Prebake.owner(dir); URLClassLoader x = Prebake.loader(dir);
                URLClassLoader y = Prebake.loader(dir)) {
            Class<?> copy = Prebake.in(own, Good.class);
            for (String codec : codecs) {
                assertSame(x, x.loadClass(codec).getClassLoader());
            }
            ClassLoader app = getClass().getClassLoader();
            List<List<Boolean>> expected = List.of(USED, STOCK);
            for (ClassLoader made : new ClassLoader[] { null, app, x }) {
                for (ClassLoader used : new ClassLoader[] { null, app, y }) {
                    List<List<Boolean>> actual = new ArrayList<>();
                    for (Class<?> bean : List.of(copy, Good.class)) {
                        PrebakedBlackbirdModule module = inContext(made, BlackbirdModule::withPrebakedCodecs);
                        actual.add(inContext(used, () -> use(module, bean, GOOD)));
                    }
                    assertEquals(expected, actual, "made under " + made + ", used under " + used);
                }
            }
        }
    }

    // The context loader of the thread that made and used the mapper is
    // collected while the mapper lives on.
    @Test
    public void contextLoaderNotKept() throws Exception {
        bake(Good.class);
        List<WeakReference<ClassLoader>> context = new ArrayList<>();
        ObjectMapper mapper = madeAndUsedUnderAFreshContextLoader(context);
        assertCollected(context.get(0));
        assertEquals("{\"n\":3}", mapper.writeValueAsString(mapper.readValue("{\"n\":3}", Good.class)));
    }

    private ObjectMapper madeAndUsedUnderAFreshContextLoader(List<WeakReference<ClassLoader>> ref)
            throws Exception {
        URLClassLoader l = Prebake.loader(dir);
        ref.add(new WeakReference<>(l));
        return inContext(l, () -> {
            ObjectMapper m = JsonMapper.builder().addModule(BlackbirdModule.withPrebakedCodecs()).build();
            m.writeValueAsString(m.readValue("{\"n\":3}", Good.class));
            return m;
        });
    }

    // Read back from a JDK stream (on a thread whose context loader sees the
    // codecs), a mapper with prebaked codecs looks in the beans' loaders, not
    // in the reading thread's.
    @Test
    public void readBackLooksInTheBeansLoader() throws Exception {
        bake(Good.class);
        try (URLClassLoader own = Prebake.owner(dir); URLClassLoader context = Prebake.loader(dir)) {
            Class<?> copy = Prebake.in(own, Good.class);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                out.writeObject(JsonMapper.builder()
                        .addModule(BlackbirdModule.withPrebakedCodecs()).build());
            }
            for (Class<?> bean : List.of(copy, Good.class)) {
                ObjectMapper mapper = inContext(context, () -> {
                    try (ObjectInputStream in = new ObjectInputStream(
                            new ByteArrayInputStream(bytes.toByteArray()))) {
                        return (ObjectMapper) in.readObject();
                    }
                });
                boolean expected = (bean == copy);
                assertEquals(List.of(expected, expected),
                        inContext(context, () -> use(mapper, bean, GOOD)));
            }
        }
    }

    // Kept alone, the report does not keep the class loader of the beans and
    // their codecs.
    @Test
    public void reportDoesNotKeepTheLoader() throws Exception {
        bake(Good.class);
        List<WeakReference<ClassLoader>> loader = new ArrayList<>();
        PrebakedCodecs codecs = usedOnce(loader);
        assertCollected(loader.get(0));
        assertTrue(found(codecs, Good.class, Direction.SERIALIZER));
        assertTrue(found(codecs, Good.class, Direction.DESERIALIZER));
    }

    // An owner of Good and its codecs, whose Good a mapper uses; only the
    // report is returned.
    private PrebakedCodecs usedOnce(List<WeakReference<ClassLoader>> loader) throws Exception {
        try (URLClassLoader owner = Prebake.owner(dir)) {
            loader.add(new WeakReference<>(owner));
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            mapper.writeValueAsString(mapper.readValue("{\"n\":3}",
                    Prebake.in(owner, Good.class)));
            return module.prebakedCodecs();
        }
    }

    private static void assertCollected(WeakReference<ClassLoader> loader) throws Exception {
        for (int i = 0; i < 50 && loader.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(loader.get(), "the class loader is kept");
    }

    // No codec can be beside a class of the JDK: none is generated or looked up.
    @Test
    public void classesOfTheJdkStayStock() throws Exception {
        for (Class<?> type : List.of(Point.class, DriverPropertyInfo.class)) {
            assertEquals(Map.of(), Prebake.write(dir, JsonMapper.builder().build(),
                    List.of(type)).files());
        }
        PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
        ObjectMapper plain = JsonMapper.builder().build();
        Point point = new Point(1, 2);
        assertEquals(plain.writeValueAsString(point), mapper.writeValueAsString(point));
        assertEquals(point, mapper.readValue("{\"x\":1,\"y\":2}", Point.class));
        assertEquals(List.of(), module.prebakedCodecs().lookups());
    }

    public static class Money {
        public long amount = 5;
    }

    public static class Order {
        public Money total = new Money();
    }

    public static class Invoice {
        public Money due = new Money();
    }

    // Each codec class is generated once (Money's, reached from two roots,
    // too), in the package of its bean (also databind's reader of
    // StackTraceElement) or, for a builder-based reader, of the builder. Each
    // is found in the class loader of that package's classes (Jackson and
    // Blackbird in a loader whose child has the application's classes).
    @Test
    public void codecsFoundBesideTheirBeans() throws Exception {
        PrebakedCodecGenerator.Result r = Prebake.generate(JsonMapper.builder().build(),
                List.of(Order.class, Invoice.class, Built.class,
                        StackTraceElement.class), (t, why) -> fail(t + ": " + why));
        String here = getClass().getPackageName() + ".";
        String databind = StackTraceElementDeserializer.class.getPackageName() + ".";
        assertEquals(Set.of(databind + "BBReader_StackTraceElementDeserializer$Adapter",
                here + "BBReader_PrebakedLookupsTest$BuiltBuilder",
                here + "BBWriter_PrebakedLookupsTest$Built",
                here + "BBReader_PrebakedLookupsTest$Order",
                here + "BBWriter_PrebakedLookupsTest$Order",
                here + "BBReader_PrebakedLookupsTest$Invoice",
                here + "BBWriter_PrebakedLookupsTest$Invoice",
                here + "BBReader_PrebakedLookupsTest$Money",
                here + "BBWriter_PrebakedLookupsTest$Money"),
                r.classNames().stream().map(n -> n.substring(0, n.lastIndexOf('_')))
                        .collect(Collectors.toSet()));
        assertEquals(9, r.classNames().size());
        List<URL> jars = List.of(location(BlackbirdModule.class), location(ObjectMapper.class),
                location(JsonParser.class), location(JsonProperty.class));
        for (String codec : r.classNames()) {
            String file = codec.replace('.', '/') + ".class";
            Path to = dir.resolve(codec.startsWith(databind) ? "jackson" : "app").resolve(file);
            Files.createDirectories(to.getParent());
            Files.write(to, r.files().get(file));
        }
        List<URL> jackson = new ArrayList<>(jars);
        jackson.add(dir.resolve("jackson").toUri().toURL());
        URL[] app = { location(getClass()), dir.resolve("app").toUri().toURL() };
        try (URLClassLoader j = new URLClassLoader("jackson", jackson.toArray(new URL[0]),
                ClassLoader.getPlatformClassLoader());
                URLClassLoader a = new URLClassLoader("app", app, j)) {
            assertEquals(List.of("StackTraceElementDeserializer$Adapter DESERIALIZER true",
                    "PrebakedLookupsTest$Built SERIALIZER true",
                    "PrebakedLookupsTest$BuiltBuilder DESERIALIZER true",
                    "PrebakedLookupsTest$Invoice SERIALIZER true",
                    "PrebakedLookupsTest$Invoice DESERIALIZER true",
                    "PrebakedLookupsTest$Money SERIALIZER true",
                    "PrebakedLookupsTest$Money DESERIALIZER true",
                    "PrebakedLookupsTest$Order SERIALIZER true",
                    "PrebakedLookupsTest$Order DESERIALIZER true"),
                    Class.forName(UseAll.class.getName(), true, a).getMethod("run").invoke(null));
        }
    }

    /** Runs in the loader of the application's classes; writes and reads every value. */
    public static class UseAll {
        public static List<String> run() {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            ObjectMapper plain = JsonMapper.builder().build();
            for (Object value : List.of(new Order(), new Invoice(), new Built(),
                    new StackTraceElement("C", "m", "F", 1))) {
                String json = plain.writeValueAsString(value);
                if (!json.equals(mapper.writeValueAsString(value))
                        || !json.equals(mapper.writeValueAsString(
                                mapper.readValue(json, value.getClass())))) {
                    throw new IllegalStateException("not as plain: " + json);
                }
            }
            return module.prebakedCodecs().lookups().stream().map(l -> l.beanClassName()
                    .substring(l.beanClassName().lastIndexOf('.') + 1) + " " + l.direction()
                    + " " + l.found()).toList();
        }
    }

    private static URL location(Class<?> c) {
        CodeSource source = c.getProtectionDomain().getCodeSource();
        return (source == null) ? null : source.getLocation();
    }

    private static boolean found(PrebakedCodecs codecs, Class<?> bean, Direction d) {
        List<Boolean> found = codecs.lookups().stream()
                .filter(l -> l.beanClassName().equals(bean.getName()) && l.direction() == d)
                .map(Lookup::found).toList();
        assertEquals(1, found.size(), bean.getName() + " " + d + ": " + codecs.lookups());
        return found.get(0);
    }

    private static Object rootWriter(ObjectMapper mapper, Class<?> bean) {
        return mapper._serializationContext().findRootValueSerializer(mapper.constructType(bean));
    }

    private static List<Boolean> use(Class<?> bean, String json) {
        return use(BlackbirdModule.withPrebakedCodecs(), bean, json);
    }

    // Reads and writes a value of the bean with a mapper of the module, as
    // plain Jackson does; whether each direction found its codec.
    private static List<Boolean> use(PrebakedBlackbirdModule module, Class<?> bean, String json) {
        return use(JsonMapper.builder().addModule(module).build(), bean, json);
    }

    private static List<Boolean> use(ObjectMapper mapper, Class<?> bean, String json) {
        ObjectMapper plain = JsonMapper.builder().build();
        Object value = plain.readValue(json, bean);
        String expected = plain.writeValueAsString(value);
        assertEquals(expected, mapper.writeValueAsString(value));
        assertEquals(expected, mapper.writeValueAsString(mapper.readValue(json, bean)));
        List<Lookup> lookups = ((PrebakedBlackbirdModule) mapper.registeredModules()
                .iterator().next()).prebakedCodecs().lookups();
        assertEquals(2, lookups.size(), lookups.toString());
        return lookups.stream().map(Lookup::found).toList();
    }

    private static <T> T inContext(ClassLoader context, Callable<T> call) throws Exception {
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        t.setContextClassLoader(context);
        try {
            return call.call();
        } finally {
            t.setContextClassLoader(old);
        }
    }
}
