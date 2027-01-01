package tools.jackson.module.blackbird.prebaked;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonTypeInfo;

import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.introspect.Annotated;
import tools.jackson.databind.introspect.AnnotatedMember;
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.util.NameTransformer;

import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;

/** strict(): a supported bean without a codec fails, on each use. */
@Tag("lenient") // so that only strict() makes a module strict
public class StrictModeTest
{
    public static class A { public int n; public B b; }

    public static class B { public int m; public A a; }

    // Serialized through the type information of its property's declared type
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
    public static class Typed { public int n; public Holder holder; }

    public static class Holder { public Typed typed; }

    public static class Unsupported {
        @JsonTypeInfo(use = JsonTypeInfo.Id.NAME)
        public Typed any;

        public class Inner { public int x; }
    }

    private static ObjectMapper with(JacksonModule module) {
        return JsonMapper.builder().addModule(module).build();
    }

    private static void assertFailsEachTime(String bean, Callable<?> use) {
        for (int i = 0; i < 3; i++) {
            Throwable e = assertThrows(RuntimeException.class, use::call, "use " + i);
            StringBuilder messages = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                messages.append(t.getClass().getSimpleName()).append(' ').append(t.getMessage()).append('\n');
            }
            assertTrue(messages.toString().contains("StrictModeException"), messages.toString());
            assertTrue(messages.toString().contains(bean), messages.toString());
        }
    }

    private static void deleteCodecs(Path dir, String bean) throws Exception {
        try (Stream<Path> all = Files.walk(dir)) {
            for (Path p : all.filter(f -> f.getFileName().toString()
                    .matches("BB(Reader|Writer)_.*\\$" + bean + "_.*")).toList()) {
                Files.delete(p);
            }
        }
    }

    // Databind keeps the (de)serializer of the other type of the cycle.
    private void cycle(Path dir, Class<?> missing, Class<?> other, String property)
            throws Exception {
        PrebakedCodecGenerator.generate(new JsonMapper(), List.of(missing, other)).writeTo(dir);
        deleteCodecs(dir, missing.getSimpleName());
        try (URLClassLoader app = Prebake.owner(dir)) {
            Class<?> m = Prebake.in(app, missing);
            Class<?> o = Prebake.in(app, other);
            Object value = o.getConstructor().newInstance();
            o.getField(property).set(value, m.getConstructor().newInstance());
            String json = new JsonMapper().writeValueAsString(value);
            for (boolean missingFirst : new boolean[] { true, false }) {
                ObjectMapper mapper = with(BlackbirdModule.withPrebakedCodecs().strict());
                String name = missing.getSimpleName();
                if (missingFirst) {
                    assertFailsEachTime(name, () -> mapper.readValue("{}", m));
                    assertFailsEachTime(name, () -> mapper.writeValueAsString(
                            m.getConstructor().newInstance()));
                }
                assertFailsEachTime(name, () -> mapper.readValue(json, o));
                assertFailsEachTime(name, () -> mapper.writeValueAsString(value));
                assertFailsEachTime(name, () -> mapper.readerForUpdating(value).readValue(json));
            }
            // Lenient: both work, one with the stock (de)serializers.
            ObjectMapper lenient = with(BlackbirdModule.withPrebakedCodecs());
            assertEquals(json, lenient.writeValueAsString(lenient.readValue(json, o)));
        }
    }

    @Test
    public void typeOfACycleFailsEachTime(@TempDir Path dir) throws Exception {
        cycle(dir, A.class, B.class, "a");
    }

    @Test
    public void typeOfACycleWithTypeInformationFailsEachTime(@TempDir Path dir) throws Exception {
        cycle(dir, Typed.class, Holder.class, "typed");
    }

    // The run-time module generates what is missing.
    @Test
    public void missingCodecIsGenerated(@TempDir Path dir) throws Exception {
        PrebakedCodecGenerator.generate(new JsonMapper(), List.of(A.class)).writeTo(dir);
        deleteCodecs(dir, "A");
        try (URLClassLoader app = Prebake.owner(dir)) {
            ObjectMapper mapper = with(new BlackbirdModule().strict());
            assertEquals("{\"b\":null,\"n\":1}", mapper.writeValueAsString(
                    mapper.readValue("{\"n\":1}", Prebake.in(app, A.class))));
        }
    }

    // Fails in the modifier, for one type.
    private static final class Failing extends JacksonAnnotationIntrospector
    {
        private static final long serialVersionUID = 1L;

        private static void check(Annotated a) {
            if (a instanceof AnnotatedMember m && m.getDeclaringClass() == A.class
                    && StackWalker.getInstance().walk(s -> s.anyMatch(
                            f -> f.getClassName().endsWith(".BBDeserializerModifier")))) {
                throw new IllegalStateException("introspection failed");
            }
        }

        @Override
        public NameTransformer findUnwrappingNameTransformer(MapperConfig<?> config,
                AnnotatedMember member) {
            check(member);
            return super.findUnwrappingNameTransformer(config, member);
        }
    }

    @Test
    public void failureBeforePlanningFailsEachTime() {
        JsonMapper.Builder builder = JsonMapper.builder().annotationIntrospector(new Failing());
        ObjectMapper strict = builder.addModule(new BlackbirdModule().strict()).build();
        assertFailsEachTime("A", () -> strict.readValue("{}", A.class));
        assertFailsEachTime("A", () -> strict.readValue("{\"a\":{}}", B.class));
        ObjectMapper lenient = JsonMapper.builder().annotationIntrospector(new Failing())
                .addModule(new BlackbirdModule()).build();
        assertNotNull(lenient.readValue("{\"a\":{}}", B.class).a);
    }

    @Test
    public void unsupportedStaysStock() {
        for (JacksonModule module : List.of(new BlackbirdModule().strict(),
                BlackbirdModule.withPrebakedCodecs().strict())) {
            ObjectMapper mapper = with(module);
            assertEquals("{\"x\":0}", mapper.writeValueAsString(new Unsupported().new Inner()));
        }
        assertNotNull(with(new BlackbirdModule().strict()).readValue("{}", Unsupported.class));
    }

    @Test
    public void moduleDiscoveryDoesNotReplaceIt() {
        JacksonModule strict = new BlackbirdModule().strict();
        for (JsonMapper.Builder builder : List.of(
                JsonMapper.builder().addModule(strict).findAndAddModules(),
                JsonMapper.builder().findAndAddModules().addModule(strict),
                JsonMapper.builder().addModule(strict).addModule(new BlackbirdModule()))) {
            ObjectMapper mapper = builder.annotationIntrospector(new Failing()).build();
            assertFailsEachTime("A", () -> mapper.readValue("{}", A.class));
        }
    }
}
