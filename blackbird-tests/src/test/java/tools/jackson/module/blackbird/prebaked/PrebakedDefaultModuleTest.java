package tools.jackson.module.blackbird.prebaked;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/** new BlackbirdModule() uses a shipped codec, and generates one where none fits. */
public class PrebakedDefaultModuleTest
{
    public static class Shipped { public int a; public String b; }

    public static class NotShipped { public int c; }

    private static final List<Class<?>> TYPES = List.of(Shipped.class);

    private static Class<?> writerOf(ObjectMapper mapper, Class<?> type) {
        return mapper._serializationContext().findRootValueSerializer(type).getClass();
    }

    private static Class<?> readerOf(ObjectMapper mapper, Class<?> type) {
        return mapper._deserializationContext()
                .findRootValueDeserializer(mapper.constructType(type)).getClass();
    }

    private static void assertCodecs(boolean shipped, ObjectMapper mapper, Class<?> type) {
        for (Class<?> codec : List.of(writerOf(mapper, type), readerOf(mapper, type))) {
            assertTrue(codec.getSimpleName().startsWith("BB"), codec.getName());
            assertEquals(!shipped, codec.isHidden(), codec.getName());
        }
    }

    @Test
    public void shippedOrGenerated(@TempDir Path dir) throws Exception {
        PrebakedCodecGenerator.generate(new JsonMapper(), TYPES).writeTo(dir);
        try (URLClassLoader app = Prebake.owner(dir)) {
            ObjectMapper mapper = JsonMapper.builder().addModule(new BlackbirdModule()).build();
            assertCodecs(true, mapper, Prebake.in(app, Shipped.class));
            assertCodecs(false, mapper, Prebake.in(app, NotShipped.class));
            Object value = mapper.readValue("{\"a\":1,\"b\":\"x\"}", Prebake.in(app, Shipped.class));
            assertEquals("{\"a\":1,\"b\":\"x\"}", mapper.writeValueAsString(value));

            ObjectMapper discovered = JsonMapper.builder().findAndAddModules().build();
            assertCodecs(true, discovered, Prebake.in(app, Shipped.class));
        }
    }

    @Test
    public void anotherPlanIsGenerated(@TempDir Path dir) throws Exception {
        PrebakedCodecGenerator.generate(new JsonMapper(), TYPES).writeTo(dir);
        try (URLClassLoader app = Prebake.owner(dir)) {
            Class<?> type = Prebake.in(app, Shipped.class);
            ObjectMapper mapper = JsonMapper.builder().addMixIn(type, WithoutB.class)
                    .addModule(new BlackbirdModule()).build();
            assertCodecs(false, mapper, type);
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties("b")
    abstract static class WithoutB { }

    @com.fasterxml.jackson.annotation.JsonAutoDetect(fieldVisibility =
            com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY)
    public static class WithPrivate { public int a; private String b = "x"; }

    // The shipped codec would leave the private field stock.
    @Test
    public void memberOutOfReachIsGenerated(@TempDir Path dir) throws Exception {
        assertEquals(2, PrebakedCodecGenerator.generate(new JsonMapper(),
                List.of(WithPrivate.class)).classNames().size());
        PrebakedCodecGenerator.generate(new JsonMapper(), List.of(WithPrivate.class)).writeTo(dir);
        try (URLClassLoader app = Prebake.owner(dir)) {
            Class<?> type = Prebake.in(app, WithPrivate.class);
            assertCodecs(false, JsonMapper.builder().addModule(new BlackbirdModule()).build(), type);
            assertCodecs(true, JsonMapper.builder().addModule(BlackbirdModule.withPrebakedCodecs())
                    .build(), type);
        }
    }

    public static class Entity<T> {
        private T id;
        public T getId() { return id; }
        public void setId(T v) { id = v; }
    }

    public static class Named extends Entity<String> { public String name; }

    // The setter of id takes an Object, so a generated codec leaves id stock too.
    @Test
    public void propertyThatIsStockInBothIsShipped(@TempDir Path dir) throws Exception {
        PrebakedCodecGenerator.generate(new JsonMapper(), List.of(Named.class)).writeTo(dir);
        try (URLClassLoader app = Prebake.owner(dir)) {
            assertCodecs(true, JsonMapper.builder().addModule(new BlackbirdModule()).build(),
                    Prebake.in(app, Named.class));
        }
    }

    @Test
    public void loaderThatRefusesTheMarker(@TempDir Path dir) throws Exception {
        URL[] urls = { Prebake.testClasses() };
        try (URLClassLoader app = new URLClassLoader(urls,
                ObjectMapper.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                return name.equals(Shipped.class.getName()) ? findClass(name)
                        : super.loadClass(name, resolve);
            }

            @Override
            public URL getResource(String name) {
                throw new SecurityException(name);
            }
        }) {
            Class<?> type = app.loadClass(Shipped.class.getName());
            ObjectMapper mapper = JsonMapper.builder().addModule(new BlackbirdModule()).build();
            assertFalse(writerOf(mapper, type).getSimpleName().startsWith("Unrolled"));
            assertTrue(writerOf(mapper, type).isHidden());
        }
    }

    // The marker is what makes the module look.
    @Test
    public void noLookupWithoutTheMarker(@TempDir Path dir) throws Exception {
        PrebakedCodecGenerator.generate(new JsonMapper(), TYPES).writeTo(dir);
        Files.delete(dir.resolve("META-INF/tools.jackson.module.blackbird/codecs"));
        try (URLClassLoader app = Prebake.owner(dir)) {
            ObjectMapper mapper = JsonMapper.builder().addModule(new BlackbirdModule()).build();
            assertCodecs(false, mapper, Prebake.in(app, Shipped.class));
        }
    }
}
