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
import java.util.Set;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.deser.jdk.StackTraceElementDeserializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The class loader a lookup goes through: withPrebakedCodecs() uses the bean
 * class's own loader (Blackbird's for a class of the JDK) and nothing of the
 * calling thread, so a class that the context loader sees under a codec's name
 * is not used, and that loader is not kept.
 */
public class PrebakedLookupLoaderTest
{
    public static class Bean {
        public int n;
    }

    @TempDir
    Path dir;

    private Set<String> codecNames;

    // dir: the codecs of Bean and a copy of Bean's class file. The loader
    // returned defines what dir has itself: its own Bean has its codecs in its
    // own loader; Bean of the test loader has none in its loader, but every
    // loader over dir sees classes of its codecs' names.
    private URLClassLoader bake() throws Exception {
        codecNames = Prebake.write(dir, JsonMapper.builder().build(), List.of(Bean.class))
                .classNames().keySet();
        Path file = dir.resolve(Bean.class.getName().replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        try (InputStream in = Bean.class.getResourceAsStream("PrebakedLookupLoaderTest$Bean.class")) {
            Files.write(file, in.readAllBytes());
        }
        return new Prebake.ChildFirstLoader("own-copy", PrebakedLookupLoaderTest.class.getClassLoader(),
                dir.toUri().toURL());
    }

    @Test
    public void codecsInTheBeansLoaderFound() throws Exception {
        try (URLClassLoader own = bake()) {
            Class<?> copy = own.loadClass(Bean.class.getName());
            assertNotSame(Bean.class, copy);
            assertEquals(List.of(true, true), use(BlackbirdModule.withPrebakedCodecs(), copy));
            assertEquals(List.of(false, false), use(BlackbirdModule.withPrebakedCodecs(), Bean.class));
        }
    }

    // Made and used on a thread whose context loader sees a class of the
    // codec's name (a codec of the bean's plan here, a class of another
    // deployment in the general case): not used.
    @Test
    public void classOfTheContextLoaderNotUsed() throws Exception {
        bake().close();
        try (URLClassLoader context = Prebake.loader(dir)) {
            for (String codec : codecNames) {
                assertSame(context, context.loadClass(codec).getClassLoader());
            }
            List<Boolean> found = inContext(context,
                    () -> use(BlackbirdModule.withPrebakedCodecs(), Bean.class));
            assertEquals(List.of(false, false), found);
        }
    }

    // A mapper made under one context loader and used under another finds
    // what one made and used without any does.
    @Test
    public void sameWhateverTheContextLoader() throws Exception {
        try (URLClassLoader own = bake(); URLClassLoader x = Prebake.loader(dir);
                URLClassLoader y = Prebake.loader(dir)) {
            Class<?> copy = own.loadClass(Bean.class.getName());
            ClassLoader app = getClass().getClassLoader();
            List<List<Boolean>> expected = List.of(List.of(true, true), List.of(false, false));
            for (ClassLoader made : new ClassLoader[] { null, app, x }) {
                for (ClassLoader used : new ClassLoader[] { null, app, y }) {
                    List<List<Boolean>> actual = new ArrayList<>();
                    for (Class<?> bean : List.of(copy, Bean.class)) {
                        BlackbirdModule module = inContext(made, BlackbirdModule::withPrebakedCodecs);
                        actual.add(inContext(used, () -> use(module, bean)));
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
        bake().close();
        List<WeakReference<ClassLoader>> context = new ArrayList<>();
        ObjectMapper mapper = madeAndUsedUnderAFreshContextLoader(context);
        for (int i = 0; i < 50 && context.get(0).get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(context.get(0).get(), "the context loader is kept");
        assertEquals("{\"n\":3}", mapper.writeValueAsString(mapper.readValue("{\"n\":3}", Bean.class)));
    }

    private ObjectMapper madeAndUsedUnderAFreshContextLoader(List<WeakReference<ClassLoader>> ref)
            throws Exception {
        URLClassLoader l = Prebake.loader(dir);
        ref.add(new WeakReference<>(l));
        return inContext(l, () -> {
            ObjectMapper m = JsonMapper.builder().addModule(BlackbirdModule.withPrebakedCodecs()).build();
            m.writeValueAsString(m.readValue("{\"n\":3}", Bean.class));
            return m;
        });
    }

    // Read back from a JDK stream (on a thread whose context loader sees the
    // codecs), a mapper with prebaked codecs looks in the beans' loaders, not
    // in the reading thread's.
    @Test
    public void readBackLooksInTheBeansLoader() throws Exception {
        try (URLClassLoader own = bake(); URLClassLoader context = Prebake.loader(dir)) {
            Class<?> copy = own.loadClass(Bean.class.getName());
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
                out.writeObject(JsonMapper.builder()
                        .addModule(BlackbirdModule.withPrebakedCodecs()).build());
            }
            for (Class<?> bean : List.of(copy, Bean.class)) {
                ObjectMapper mapper = inContext(context, () -> {
                    try (ObjectInputStream in = new ObjectInputStream(
                            new ByteArrayInputStream(bytes.toByteArray()))) {
                        return (ObjectMapper) in.readObject();
                    }
                });
                boolean expected = (bean == copy);
                assertEquals(List.of(expected, expected),
                        inContext(context, () -> use(mapper, bean, "{\"n\":3}")));
            }
        }
    }

    // A bean of the bootstrap loader is looked up through Blackbird's loader,
    // not through the context loader, which sees its codecs here.
    @Test
    public void bootstrapBeanNotLookedUpInTheContextLoader() throws Exception {
        Class<?> point = java.awt.Point.class;
        assertNull(point.getClassLoader());
        Prebake.write(dir, JsonMapper.builder().build(), List.of(point));
        String json = "{\"x\":1,\"y\":2}";
        try (URLClassLoader context = Prebake.loader(dir)) {
            assertEquals(List.of(false, false),
                    inContext(context, () -> use(BlackbirdModule.withPrebakedCodecs(), point, json)));
        }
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

    // Result.classNames: each codec class once (Money's, reached from two
    // roots, too), with the class whose loader withPrebakedCodecs() looks it
    // up through: the bean (also databind's reader of StackTraceElement), a
    // builder-based reader's builder, or Blackbird for a class of the
    // bootstrap (Point, StackTraceElement, Thread, ThreadGroup) or platform
    // (DriverPropertyInfo) loader. Each codec placed next to that class is
    // found (Jackson and Blackbird in a loader whose child has the
    // application's classes).
    @Test
    public void codecsNextToTheirClassNamesFound() throws Exception {
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                List.of(Order.class, Invoice.class, PrebakedLoaderTest.Built.class,
                        Point.class, DriverPropertyInfo.class, StackTraceElement.class, Thread.class),
                (t, why) -> fail(t + ": " + why));
        // Readers, then writers, by codec class name.
        String bb = PrebakedCodecs.class.getName(), test = getClass().getName() + "$";
        String built = PrebakedLoaderTest.class.getName() + "$Built";
        String adapter = StackTraceElementDeserializer.class.getName() + "$Adapter";
        assertEquals(List.of(bb, bb, adapter, built + "Builder", test + "Invoice", test + "Money",
                test + "Order", bb, bb, bb, bb, bb, built, test + "Invoice", test + "Money",
                test + "Order"), List.copyOf(r.classNames().values()), r.classNames().toString());
        List<URL> jars = List.of(location(BlackbirdModule.class), location(ObjectMapper.class),
                location(JsonParser.class), location(JsonProperty.class));
        for (Map.Entry<String, String> codec : r.classNames().entrySet()) {
            String file = codec.getKey().replace('.', '/') + ".class";
            Path to = dir.resolve(jars.contains(location(Class.forName(codec.getValue())))
                    ? "jackson" : "app").resolve(file);
            Files.createDirectories(to.getParent());
            Files.write(to, r.files().get(file));
        }
        List<URL> jackson = new ArrayList<>(jars);
        jackson.add(dir.resolve("jackson").toUri().toURL());
        URL[] app = { location(getClass()), dir.resolve("app").toUri().toURL() };
        try (URLClassLoader j = new URLClassLoader("jackson", jackson.toArray(new URL[0]),
                ClassLoader.getPlatformClassLoader());
                URLClassLoader a = new URLClassLoader("app", app, j)) {
            assertEquals(List.of("Point SERIALIZER true", "Point DESERIALIZER true",
                    "StackTraceElement SERIALIZER true", "Thread SERIALIZER true",
                    "ThreadGroup SERIALIZER true", "DriverPropertyInfo SERIALIZER true",
                    "StackTraceElementDeserializer$Adapter DESERIALIZER true",
                    "PrebakedLoaderTest$Built SERIALIZER true",
                    "PrebakedLoaderTest$BuiltBuilder DESERIALIZER true",
                    "PrebakedLookupLoaderTest$Invoice SERIALIZER true",
                    "PrebakedLookupLoaderTest$Invoice DESERIALIZER true",
                    "PrebakedLookupLoaderTest$Money SERIALIZER true",
                    "PrebakedLookupLoaderTest$Money DESERIALIZER true",
                    "PrebakedLookupLoaderTest$Order SERIALIZER true",
                    "PrebakedLookupLoaderTest$Order DESERIALIZER true"),
                    Class.forName(UseAll.class.getName(), true, a).getMethod("run").invoke(null));
        }
    }

    /**
     * Runs in the loader of the application's classes; writes every value, and
     * reads back each but a DriverPropertyInfo (no reader) and a Thread (a new
     * one has another id).
     */
    public static class UseAll {
        public static List<String> run() {
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
            ObjectMapper plain = JsonMapper.builder().build();
            for (Object value : List.of(new Order(), new Invoice(), new Point(1, 2),
                    new DriverPropertyInfo("k", "v"), new PrebakedLoaderTest.Built(),
                    new StackTraceElement("C", "m", "F", 1), new Thread("t"))) {
                String json = plain.writeValueAsString(value);
                if (!json.equals(mapper.writeValueAsString(value))
                        || (!(value instanceof DriverPropertyInfo) && !(value instanceof Thread)
                                && !json.equals(mapper.writeValueAsString(
                                        mapper.readValue(json, value.getClass()))))) {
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

    private static List<Boolean> use(BlackbirdModule module, Class<?> bean) throws Exception {
        return use(module, bean, "{\"n\":3}");
    }

    // Reads and writes a value of the bean with a mapper of the module, as
    // plain Jackson does; whether each direction found its codec.
    private static List<Boolean> use(BlackbirdModule module, Class<?> bean, String json)
            throws Exception {
        return use(JsonMapper.builder().addModule(module).build(), bean, json);
    }

    private static List<Boolean> use(ObjectMapper mapper, Class<?> bean, String json) {
        ObjectMapper plain = JsonMapper.builder().build();
        assertEquals(plain.writeValueAsString(plain.readValue(json, bean)),
                mapper.writeValueAsString(mapper.readValue(json, bean)));
        List<Lookup> lookups = ((BlackbirdModule) mapper.registeredModules().iterator().next())
                .prebakedCodecs().lookups();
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
