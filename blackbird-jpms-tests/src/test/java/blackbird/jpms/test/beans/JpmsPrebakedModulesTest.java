package blackbird.jpms.test.beans;

import java.io.IOException;
import java.io.StringWriter;
import java.lang.module.ModuleFinder;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedBlackbirdModule;
import tools.jackson.module.blackbird.BlackbirdModule;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Two named modules of one application that each ship the codecs of their own
 * beans. Codecs in one package of Blackbird's choice would be a package in
 * two modules, which no module layer accepts. The beans' packages are open to
 * databind only, and the beans are not public.
 */
public class JpmsPrebakedModulesTest
{
    private static String module(String name, String requires) {
        return "module " + name + " { requires tools.jackson.databind;" + requires
                + " opens " + name + ".beans to tools.jackson.databind; }";
    }

    private static String bean(String module) {
        return "package " + module + ".beans; record Item(int n, String s, Double d,"
                + " java.util.List<String> tags) { }";
    }

    private static final String BLACKBIRD = " requires tools.jackson.module.blackbird;";

    private static final String JSON = "{\"n\":3,\"s\":\"x\",\"d\":0.5,\"tags\":[\"a\"]}";

    private static JavaFileObject source(String path, String text) {
        return new SimpleJavaFileObject(URI.create("string:///" + path),
                JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return text;
            }
        };
    }

    private static void compile(Path out, String name, String requires) throws IOException {
        Files.createDirectories(out);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        StringWriter messages = new StringWriter();
        assertTrue(javac.getTask(messages, null, null, List.of("-d", out.toString(),
                "--module-path", System.getProperty("jdk.module.path")), null,
                List.of(source("module-info.java", module(name, requires)),
                        source(name + "/beans/Item.java", bean(name)))).call(),
                messages::toString);
    }

    private static ModuleLayer layer(Path modules, String... roots) {
        ModuleLayer boot = JpmsPrebakedModulesTest.class.getModule().getLayer();
        return boot.defineModulesWithOneLoader(boot.configuration().resolve(
                ModuleFinder.of(modules.resolve(roots[0]), modules.resolve(roots[1])),
                ModuleFinder.of(), Set.of(roots)), ClassLoader.getPlatformClassLoader());
    }

    private static Class<?> item(ModuleLayer layer, String module) throws Exception {
        Class<?> c = layer.findLoader(module).loadClass(module + ".beans.Item");
        assertEquals(module, c.getModule().getName());
        return c;
    }

    // Generates each module's codecs into its directory, then loads the
    // modules again, now with the codecs.
    private static List<Lookup> run(Path dir, String requires) throws Exception {
        String[] names = { "app.one", "app.two" };
        for (String name : names) {
            compile(dir.resolve(name), name, requires);
        }
        ModuleLayer build = layer(dir, names);
        for (String name : names) {
            PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                    JsonMapper.builder().build(), List.of(item(build, name)));
            assertEquals(2, r.files().size(), r.files().keySet().toString());
            for (Map.Entry<String, byte[]> f : r.files().entrySet()) {
                assertTrue(f.getKey().startsWith(name.replace('.', '/') + "/beans/"), f.getKey());
                Files.write(dir.resolve(name).resolve(f.getKey()), f.getValue());
            }
        }
        ModuleLayer app = layer(dir, names);
        PrebakedBlackbirdModule blackbird = BlackbirdModule.withPrebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder().addModule(blackbird).build();
        for (String name : names) {
            Object value = mapper.readValue(JSON, item(app, name));
            assertEquals("Item[n=3, s=x, d=0.5, tags=[a]]", value.toString());
            assertEquals(JSON, mapper.writeValueAsString(value));
        }
        return blackbird.prebakedCodecs().lookups();
    }

    @Test
    public void eachModuleShipsItsCodecs(@TempDir Path dir) throws Exception {
        List<Lookup> lookups = run(dir, BLACKBIRD);
        assertEquals(4, lookups.size(), lookups.toString());
        assertTrue(lookups.stream().allMatch(Lookup::found), lookups.toString());
    }

    // A codec extends a class of Blackbird, which its module must read.
    @Test
    public void moduleThatDoesNotRequireBlackbirdStaysStock(@TempDir Path dir) throws Exception {
        List<Lookup> lookups = run(dir, "");
        assertEquals(4, lookups.size(), lookups.toString());
        assertTrue(lookups.stream().noneMatch(Lookup::found), lookups.toString());
    }
}
