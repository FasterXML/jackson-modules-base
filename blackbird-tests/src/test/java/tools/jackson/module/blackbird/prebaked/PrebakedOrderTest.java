package tools.jackson.module.blackbird.prebaked;

import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.testutil.Prebake;

import static org.junit.jupiter.api.Assertions.*;
import static tools.jackson.module.blackbird.testutil.Outcomes.attempt;

/**
 * Codecs generated once are used whatever order the application first uses
 * the beans in, including beans that refer to each other.
 */
public class PrebakedOrderTest
{
    @TempDir
    Path dir;

    @Test
    public void everyFirstUseOrderOfACycleUsesTheCodecs() throws Exception {
        assertEveryOrderUses(List.of(CycleModels.X.class, CycleModels.Y.class, CycleModels.Z.class));
    }

    @Test
    public void everyFirstUseOrderOfAPairUsesTheCodecs() throws Exception {
        assertEveryOrderUses(List.of(CycleModels.P.class, CycleModels.R.class));
        assertEveryOrderUses(List.of(CycleModels.RA.class, CycleModels.RB.class));
    }

    private void assertEveryOrderUses(List<Class<?>> beans) throws Exception {
        Prebake.write(dir, JsonMapper.builder().build(), beans);
        ObjectMapper plain = JsonMapper.builder().build();
        try (URLClassLoader owner = Prebake.owner(dir)) {
            for (List<Class<?>> order : CycleModels.permutations(beans)) {
                PrebakedBlackbirdModule module = BlackbirdModule.withPrebakedCodecs();
                ObjectMapper mapper = JsonMapper.builder().addModule(module).build();
                for (Class<?> bean : order) {
                    String json = CycleModels.json(bean);
                    Class<?> type = Prebake.in(owner, bean);
                    assertEquals(attempt(() -> plain.writeValueAsString(plain.readValue(json, type))),
                            attempt(() -> mapper.writeValueAsString(mapper.readValue(json, type))),
                            type.getSimpleName());
                }
                PrebakedCodecs codecs = module.prebakedCodecs();
                List<Lookup> lookups = codecs.lookups();
                assertEquals(2 * beans.size(), lookups.size(), order + ": " + lookups);
                assertTrue(lookups.stream().allMatch(Lookup::found), order + ": " + lookups);
            }
        }
    }
}
