package tools.jackson.module.blackbird.testutil;

import java.lang.reflect.Type;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.TreeMap;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.module.blackbird.StaticCodecGenerator;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The production path in a test: StaticCodecGenerator.generate, its files
 * written to a directory, and BlackbirdModule.withPrebakedCodecs() on beans
 * of a loader that defines those files too (owner).
 */
public final class Prebake
{
    private Prebake() { }

    /** Generates and writes the codecs of the types; fails if one is skipped. */
    public static StaticCodecGenerator.Result write(Path dir, ObjectMapper mapper,
            Collection<? extends Type> types) throws Exception {
        Map<Type, String> skipped = new TreeMap<>((a, b) -> a.getTypeName().compareTo(b.getTypeName()));
        StaticCodecGenerator.Result r = StaticCodecGenerator.generate(mapper, types, skipped::put);
        assertEquals(Map.of(), skipped, "skipped types");
        assertEquals(r.files().size(), r.classNames().size(), "one file per class");
        for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
            Path p = dir.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.write(p, f.getValue());
        }
        return r;
    }

    /** A loader over dir, delegating to the test classes' loader: it sees the codecs, not the beans. */
    public static URLClassLoader loader(Path dir) throws Exception {
        return new URLClassLoader(new URL[] { dir.toUri().toURL() }, Prebake.class.getClassLoader());
    }

    /**
     * A loader that defines the test classes and the files in dir itself:
     * the beans it loads find their codecs, as in an application. Jackson,
     * Blackbird and JUnit come from the test classes' loader.
     */
    public static ChildFirstLoader owner(Path dir) throws Exception {
        return new ChildFirstLoader("owner", Prebake.class.getClassLoader(), testClasses(), dir.toUri().toURL());
    }

    /** The class of the same name in loader. */
    public static Class<?> in(ClassLoader loader, Class<?> c) throws ClassNotFoundException {
        return Class.forName(c.getName(), true, loader);
    }

    public static URL testClasses() {
        return Prebake.class.getProtectionDomain().getCodeSource().getLocation();
    }

    /**
     * Defines what its URLs have itself; then asks its parent, and for a
     * class the parent lacks, the classes of next (without delegation).
     */
    public static final class ChildFirstLoader extends URLClassLoader
    {
        private volatile ChildFirstLoader next;

        public ChildFirstLoader(String name, ClassLoader parent, URL... urls) {
            super(name, urls, parent);
        }

        public void next(ChildFirstLoader next) {
            this.next = next;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            Class<?> c = own(name);
            if (c != null) {
                return c;
            }
            try {
                return getParent().loadClass(name);
            } catch (ClassNotFoundException e) {
                c = (next != null) ? next.own(name) : null;
                if (c == null) {
                    throw e;
                }
                return c;
            }
        }

        private Class<?> own(String name) {
            synchronized (getClassLoadingLock(name)) {
                Class<?> c = findLoadedClass(name);
                if (c != null) {
                    return c;
                }
                try {
                    return findClass(name);
                } catch (ClassNotFoundException e) {
                    return null;
                }
            }
        }
    }
}
