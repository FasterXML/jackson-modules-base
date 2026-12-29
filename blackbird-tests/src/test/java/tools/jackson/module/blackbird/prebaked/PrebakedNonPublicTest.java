package tools.jackson.module.blackbird.prebaked;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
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
}
