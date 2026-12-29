package tools.jackson.module.blackbird.prebaked;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.PrebakedCodecGenerator.Unaccelerated;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * Classes and members that are not public (a bean, a setter parameter, a
 * field, a constructor and its parameter): a codec, in the bean's package,
 * links them, and its output is plain Jackson's.
 */
public class PrebakedNonPublicTest
{
    static class Hidden {
        int v;

        @JsonProperty
        int getV() {
            return v;
        }

        @JsonProperty
        protected void setV(int v) {
            this.v = v;
        }
    }

    @JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
    private static class PrivateField {
        private int n;
    }

    public static class BySetter {
        private Hidden h;

        public Hidden getH() {
            return h;
        }

        public void setH(Hidden h) {
            this.h = h;
        }
    }

    public static class ByField {
        public Hidden h;
        public int n;
    }

    record ByCtor(Hidden h, int n) { }

    @TempDir
    Path dir;

    @Test
    public void sameOutputAsPlain() throws Exception {
        List<Class<?>> types = List.of(BySetter.class, ByField.class, ByCtor.class,
                PrivateField.class);
        PrebakedCodecGenerator.Result r = Prebake.write(dir, JsonMapper.builder().build(), types);
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper plain = JsonMapper.builder().build();
            ObjectMapper bb = JsonMapper.builder().addModule(module).build();
            String json = "{\"h\":{\"v\":3},\"n\":4}";
            for (Class<?> bean : types) {
                String doc = (bean == BySetter.class) ? "{\"h\":{\"v\":3}}"
                        : (bean == PrivateField.class) ? "{\"n\":4}" : json;
                Class<?> type = Prebake.in(owner, bean);
                assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(doc, type))),
                        attempt(() -> bb.writeValueAsString(bb.readValue(doc, type))),
                        type.getSimpleName());
            }
            // Both codecs of every class are generated, and found.
            Set<String> generated = new TreeSet<>();
            r.classNames().forEach(codec -> generated.add(
                    codec.replaceFirst("BB(Reader|Writer)_(.*)_[0-9a-f]{32}$", "$2")
                    + (codec.contains(".BBWriter_") ? " SERIALIZER" : " DESERIALIZER")));
            Set<String> found = new TreeSet<>();
            module.prebakedCodecs().lookups().stream().filter(Lookup::found)
                    .forEach(l -> found.add(l.beanClassName() + " " + l.direction()));
            assertEquals(generated, found);
            Set<String> expected = new TreeSet<>(Set.of(Hidden.class.getName() + " SERIALIZER",
                    Hidden.class.getName() + " DESERIALIZER"));
            types.forEach(bean -> {
                expected.add(bean.getName() + " SERIALIZER");
                expected.add(bean.getName() + " DESERIALIZER");
            });
            assertEquals(expected, found);
        }
    }

    public static class ProtectedMembers {
        public String s;
        private int v = 1;

        @JsonProperty
        protected int getV() {
            return v;
        }

        @JsonProperty
        protected void setV(int v) {
            this.v = v;
        }
    }

    public static class AllPublic {
        public int v;
    }

    public static class ProtectedConstructor {
        public int v;

        protected ProtectedConstructor() { }
    }

    record NonPublicRecord(int v) { }

    @JsonDeserialize(builder = Built.Builder.class)
    public static class Built {
        private final int v;

        Built(int v) {
            this.v = v;
        }

        public int getV() {
            return v;
        }

        public static class Builder {
            private int v;

            public Builder withV(int v) {
                this.v = v;
                return this;
            }

            protected Built build() {
                return new Built(v);
            }
        }
    }

    // A codec could call these members, but databind may not: with
    // CAN_OVERRIDE_ACCESS_MODIFIERS disabled, each fails as in plain Jackson.
    @Test
    public void accessOverridesDisabled() throws Exception {
        JsonMapper plain = JsonMapper.builder()
                .disable(MapperFeature.CAN_OVERRIDE_ACCESS_MODIFIERS).build();
        List<Class<?>> types = List.of(ProtectedMembers.class, ProtectedConstructor.class,
                NonPublicRecord.class, Built.class, Hidden.class, AllPublic.class);
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(plain, types);
        assertTrue(r.unaccelerated().stream().noneMatch(Unaccelerated::isFailure));
        assertTrue(r.unaccelerated().stream().noneMatch(
                u -> u.typeName().equals(AllPublic.class.getName())), r.unaccelerated().toString());
        for (Direction direction : Direction.values()) {
            assertTrue(r.unaccelerated().stream().anyMatch(u -> u.direction() == direction
                    && u.typeName().equals(ProtectedMembers.class.getName())
                    && "v".equals(u.propertyName())), r.unaccelerated().toString());
        }
        Prebake.classFiles(r).forEach((name, bytes) -> {
            Path file = dir.resolve(name);
            try {
                Files.createDirectories(file.getParent());
                Files.write(file, bytes);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        ObjectMapper open = JsonMapper.builder().build();
        try (URLClassLoader owner = Prebake.owner(dir)) {
            PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
            ObjectMapper bb = plain.rebuild().addModule(module).build();
            int failures = 0;
            for (Class<?> bean : types) {
                Class<?> type = Prebake.in(owner, bean);
                Object value = open.readValue("{\"v\":3}", type);
                String write = outcome(() -> plain.writeValueAsString(value));
                String read = outcome(() -> open.writeValueAsString(plain.readValue("{\"v\":3}", type)));
                assertEquals(write, outcome(() -> bb.writeValueAsString(value)), bean.getSimpleName());
                assertEquals(read, outcome(() -> open.writeValueAsString(
                        bb.readValue("{\"v\":3}", type))), bean.getSimpleName());
                failures += (write.startsWith("THROWS") ? 1 : 0) + (read.startsWith("THROWS") ? 1 : 0);
            }
            assertTrue(failures > 4, "plain failures: " + failures);
            List<Lookup> lookups = module.prebakedCodecs().lookups();
            assertTrue(lookups.stream().allMatch(Lookup::found), lookups.toString());
            assertEquals(2, lookups.stream().filter(
                    l -> l.beanClassName().equals(ProtectedMembers.class.getName())).count());
        }
    }

    // Without the identity hash codes in the text of a method handle.
    private static String outcome(Callable<?> call) {
        return attempt(call).replaceAll("@[0-9a-f]+", "@");
    }
}
