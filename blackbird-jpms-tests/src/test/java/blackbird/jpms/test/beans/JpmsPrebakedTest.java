package blackbird.jpms.test.beans;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.StaticCodecGenerator;

import blackbird.jpms.test.closed.Closed;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Blackbird as a named module: prebaked codecs in the unnamed module of a class
 * loader, with the beans they serve, use Blackbird's internal package, which is
 * exported to that loader's unnamed module at lookup. A bean of a package that
 * this module only opens to databind gets codecs that link none of its members.
 */
public class JpmsPrebakedTest
{
    public static class Open {
        public int n = 1;
    }

    private static final String INTERNAL = "tools.jackson.module.blackbird.internal";

    private static final Module BLACKBIRD = BlackbirdModule.class.getModule();

    // Defines what its URL has itself (in its unnamed module); then asks its parent.
    static final class ChildFirstLoader extends URLClassLoader
    {
        ChildFirstLoader(URL url, ClassLoader parent) {
            super("beans-and-codecs", new URL[] { url }, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c != null) {
                    return c;
                }
                try {
                    return findClass(name);
                } catch (ClassNotFoundException e) {
                    return getParent().loadClass(name);
                }
            }
        }
    }

    private static void bake(Path dir, List<Class<?>> beans) throws Exception {
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                beans, (type, why) -> fail(type + ": " + why));
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            Path p = dir.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, f.getValue());
        }
    }

    private static boolean exported(ClassLoader loader) {
        return BLACKBIRD.isExported(INTERNAL, loader.getUnnamedModule());
    }

    private static void assertSameAsPlain(BlackbirdModule module, List<Class<?>> beans) {
        ObjectMapper prebaked = JsonMapper.builder().addModule(module).build();
        ObjectMapper plain = JsonMapper.builder().build();
        for (Class<?> bean : beans) {
            assertEquals(plain.writeValueAsString(plain.readValue("{\"n\":2}", bean)),
                    prebaked.writeValueAsString(prebaked.readValue("{\"n\":2}", bean)));
        }
    }

    // loader defines a copy of Open and its codecs (generated from that copy).
    // The internal package is exported to the loader a lookup goes through,
    // when it goes through it: not when the module is made, not to its parent.
    @Test
    public void prebakedCodecsOnTheModulePath(@TempDir Path dir) throws Exception {
        assertTrue(BLACKBIRD.isNamed());
        Path file = dir.resolve(Open.class.getName().replace('.', '/') + ".class");
        Files.createDirectories(file.getParent());
        try (InputStream in = Open.class.getResourceAsStream("JpmsPrebakedTest$Open.class")) {
            Files.write(file, in.readAllBytes());
        }
        try (URLClassLoader parent = new URLClassLoader(new URL[0], getClass().getClassLoader());
                URLClassLoader loader = new ChildFirstLoader(dir.toUri().toURL(), parent)) {
            Class<?> copy = loader.loadClass(Open.class.getName());
            assertSame(loader.getUnnamedModule(), copy.getModule());
            List<Class<?>> beans = List.of(copy);
            bake(dir, beans);
            BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            assertFalse(exported(loader));
            assertFalse(exported(parent));
            assertSameAsPlain(module, beans);
            assertTrue(exported(loader));
            assertFalse(exported(parent));
            String open = Open.class.getName();
            assertEquals(List.of(new Lookup(open, Direction.SERIALIZER, true),
                    new Lookup(open, Direction.DESERIALIZER, true)),
                    module.prebakedCodecs().lookups().stream()
                            .filter(l -> l.beanClassName().equals(open)).toList());
        }
    }

    // A public bean of a package this module opens to databind only: the
    // generator links none of its members (every property stays stock), so
    // its codecs name no class of that package (Open's, the control, name
    // Open); the lookup through its loader, the boot layer's, finds none of
    // them, and it reads and writes as plain.
    @Test
    public void beanOfAPackageOpenedOnlyToDatabind() throws Exception {
        assertTrue(Closed.class.getModule().isNamed());
        assertFalse(Closed.class.getModule().isExported(Closed.class.getPackageName()));
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(JsonMapper.builder().build(),
                List.of(Closed.class, Open.class), (type, why) -> fail(type + ": " + why));
        assertEquals(4, r.files().size(), r.classNames().toString());
        for (Map.Entry<String, String> c : r.classNames().entrySet()) {
            String bytes = new String(r.files().get(c.getKey().replace('.', '/') + ".class"),
                    StandardCharsets.ISO_8859_1);
            assertFalse(bytes.contains("blackbird/jpms/test/closed/"), c.getKey());
            assertEquals(c.getValue().equals(Open.class.getName()),
                    bytes.contains(Open.class.getName().replace('.', '/')), c.getKey());
        }
        BlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
        assertSameAsPlain(module, List.of(Closed.class));
        String closed = Closed.class.getName();
        assertEquals(List.of(new Lookup(closed, Direction.SERIALIZER, false),
                new Lookup(closed, Direction.DESERIALIZER, false)), module.prebakedCodecs().lookups());
    }

    // Reading a module back from a JDK stream exports nothing, to the
    // reading thread's context loader or any other, and takes no loader from
    // the thread: the codecs that only that loader sees are not used.
    @Test
    public void readBackExportsNothing(@TempDir Path dir) throws Exception {
        List<Class<?>> beans = List.of(Open.class);
        bake(dir, beans);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(BlackbirdModule.withPrebakedCodecs());
        }
        Thread t = Thread.currentThread();
        ClassLoader old = t.getContextClassLoader();
        try (URLClassLoader parent = new URLClassLoader(new URL[0], getClass().getClassLoader());
                URLClassLoader context = new URLClassLoader(new URL[] { dir.toUri().toURL() }, parent)) {
            t.setContextClassLoader(context);
            BlackbirdModule module;
            try (ObjectInputStream in = new ObjectInputStream(new ByteArrayInputStream(bytes.toByteArray()))) {
                module = (BlackbirdModule) in.readObject();
            }
            assertFalse(exported(context));
            assertFalse(exported(parent));
            assertSameAsPlain(module, beans);
            assertFalse(exported(context));
            assertFalse(exported(parent));
            assertTrue(module.prebakedCodecs().lookups().stream().noneMatch(Lookup::found));
        } finally {
            t.setContextClassLoader(old);
        }
    }
}
