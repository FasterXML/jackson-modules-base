package tools.jackson.module.blackbird.prebaked;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonCreator;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * A prebaked codec fails as plain Jackson does: same exception classes and
 * messages, with and without WRAP_EXCEPTIONS.
 */
public class PrebakedExceptionsTest
{
    // A builder whose default creator returns null.
    public static class NullBuilder {
        @JsonCreator
        public static NullBuilder create() {
            return null;
        }

        public NullBuilder withX(int v) {
            return this;
        }

        public NullBuilt build() {
            return new NullBuilt();
        }
    }

    @JsonDeserialize(builder = NullBuilder.class)
    public static class NullBuilt {
        public int x;
    }

    @TempDir
    Path dir;

    private static JsonMapper.Builder base(boolean wrap) {
        return JsonMapper.builder().configure(DeserializationFeature.WRAP_EXCEPTIONS, wrap);
    }

    private void assertSameOutcome(Class<?> type, String json) throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), List.of(type));
        try (URLClassLoader owner = Prebake.owner(dir)) {
            Class<?> bean = Prebake.in(owner, type);
            for (boolean wrap : new boolean[] { true, false }) {
                PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
                ObjectMapper plain = base(wrap).build();
                ObjectMapper prebaked = base(wrap).addModule(module).build();
                String expected = attempt(() -> plain.readValue(json, bean));
                String actual = attempt(() -> prebaked.readValue(json, bean));
                assertTrue(expected.startsWith("THROWS"), expected);
                assertEquals(expected, actual, type.getSimpleName() + " WRAP_EXCEPTIONS=" + wrap);
                PrebakedCodecs codecs = module.prebakedCodecs();
                assertTrue(codecs.lookups().stream().anyMatch(l -> l.found()
                        && l.direction() == Direction.DESERIALIZER), codecs.lookups().toString());
            }
        }
    }

    @Test
    public void nullBuilderFromDefaultCreator() throws Exception {
        assertSameOutcome(NullBuilt.class, "{\"x\":1}");
    }
}
