package blackbird.jpms.test.beans;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.lang.module.ModuleFinder;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.MapperFeature;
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
@Tag("lenient")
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
        compile(out, source("module-info.java", module(name, requires)),
                source(name + "/beans/Item.java", bean(name)));
    }

    // The module path includes the modules compiled before, beside out.
    private static void compile(Path out, JavaFileObject... sources) throws IOException {
        Files.createDirectories(out);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        StringWriter messages = new StringWriter();
        assertTrue(javac.getTask(messages, null, null, List.of("-d", out.toString(),
                "--module-path", System.getProperty("jdk.module.path") + File.pathSeparator
                        + out.getParent()), null, List.of(sources)).call(),
                messages::toString);
    }

    private static ModuleLayer layer(Path modules, String... roots) {
        ModuleLayer boot = JpmsPrebakedModulesTest.class.getModule().getLayer();
        return boot.defineModulesWithOneLoader(boot.configuration().resolve(
                ModuleFinder.of(Stream.of(roots).map(modules::resolve).toArray(Path[]::new)),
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
            assertEquals(2, r.classNames().size(), r.classNames().toString());
            assertTrue(r.classNames().stream().allMatch(c -> c.startsWith(name + ".beans.")),
                    r.classNames().toString());
            r.writeTo(dir.resolve(name));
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

    // The command writes no codec, and so no package, of another module.
    @Test
    public void commandWritesTheCodecsOfOneModule(@TempDir Path dir) throws Exception {
        String[] names = { "app.customers", "app.orders" };
        String[] fields = { "public int n = 1;", "public app.customers.beans.Item customer"
                + " = new app.customers.beans.Item();" };
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            compile(dir.resolve(name), source("module-info.java", "module " + name
                    + " { requires tools.jackson.databind;" + BLACKBIRD
                    + ((i == 0) ? "" : " requires app.customers;") + " exports " + name + ".beans;"
                    + " opens " + name + ".beans to tools.jackson.databind;"
                    + " opens " + name + ".boot to tools.jackson.module.blackbird; }"),
                    source(name + "/beans/Item.java", "package " + name + ".beans;"
                            + " public class Item { " + fields[i] + " }"),
                    source(name + "/boot/Mapper.java", "package " + name + ".boot;"
                            + " @tools.jackson.module.blackbird.PrebakeCodecs(value = "
                            + name + ".beans.Item.class, strict = true)"
                            + " class Mapper implements java.util.function.Supplier<"
                            + "tools.jackson.databind.ObjectMapper> {"
                            + " public tools.jackson.databind.ObjectMapper get() {"
                            + " return new tools.jackson.databind.json.JsonMapper(); } }"));
        }
        Thread thread = Thread.currentThread();
        ClassLoader context = thread.getContextClassLoader();
        thread.setContextClassLoader(layer(dir, names).findLoader("app.orders"));
        try {
            for (String name : names) {
                PrebakedCodecGenerator.main(new String[] { dir.resolve(name).toString(),
                        name + ".boot.Mapper" });
            }
        } finally {
            thread.setContextClassLoader(context);
        }
        Class<?> order = item(layer(dir, names), "app.orders");
        PrebakedBlackbirdModule blackbird = BlackbirdModule.withPrebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder().addModule(blackbird).build();
        String json = "{\"customer\":{\"n\":1}}";
        assertEquals(json, mapper.writeValueAsString(mapper.readValue(json, order)));
        List<Lookup> lookups = blackbird.prebakedCodecs().lookups();
        assertEquals(4, lookups.size(), lookups.toString());
        assertTrue(lookups.stream().allMatch(Lookup::found), lookups.toString());
    }

    // app.leaf inherits members from a class of app.base, which it does not
    // read: reflection can call them, but an instruction in app.leaf cannot.
    @Test
    public void memberOfAModuleThatTheBeanDoesNotRead(@TempDir Path dir) throws Exception {
        compile(dir.resolve("app.base"),
                source("module-info.java", "module app.base { exports app.base.api; }"),
                source("app/base/api/Base.java", "package app.base.api; public class Base {"
                        + " private int n; public int getN() { return n; }"
                        + " public void setN(int n) { this.n = n; } }"));
        compile(dir.resolve("app.mid"),
                source("module-info.java",
                        "module app.mid { requires app.base; exports app.mid.api; }"),
                source("app/mid/api/Mid.java",
                        "package app.mid.api; public class Mid extends app.base.api.Base { }"));
        compile(dir.resolve("app.leaf"),
                source("module-info.java", module("app.leaf", BLACKBIRD + " requires app.mid;")),
                source("app/leaf/beans/Item.java", "package app.leaf.beans;"
                        + " public class Item extends app.mid.api.Mid { public String s; }"));
        String[] names = { "app.base", "app.mid", "app.leaf" };
        PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                JsonMapper.builder().build(), List.of(item(layer(dir, names), "app.leaf")));
        assertEquals(2, r.classNames().size(), r.unaccelerated().toString());
        r.writeTo(dir.resolve("app.leaf"));
        Class<?> item = item(layer(dir, names), "app.leaf");
        assertFalse(item.getModule().canRead(
                item.getSuperclass().getSuperclass().getModule()));
        PrebakedBlackbirdModule blackbird = BlackbirdModule.withPrebakedCodecs();
        ObjectMapper mapper = JsonMapper.builder().addModule(blackbird).build();
        String json = "{\"n\":3,\"s\":\"x\"}";
        assertEquals(mapper.readTree(json), mapper.readTree(
                mapper.writeValueAsString(mapper.readValue(json, item))));
        List<Lookup> lookups = blackbird.prebakedCodecs().lookups();
        assertEquals(2, lookups.size(), lookups.toString());
        assertTrue(lookups.stream().allMatch(Lookup::found), lookups.toString());
    }

    // With access overrides disabled, databind reaches only what its own
    // module can: a codec does not reach more.
    @Test
    public void packageExportedWithOverridesDisabled(@TempDir Path dir) throws Exception {
        for (String to : new String[] { "", " to tools.jackson.databind" }) {
            Path modules = Files.createDirectory(dir.resolve(to.isEmpty() ? "all" : "databind"));
            compile(modules.resolve("app.leaf"),
                    source("module-info.java", "module app.leaf { requires tools.jackson.databind;"
                            + BLACKBIRD + " exports app.leaf.beans" + to + "; }"),
                    source("app/leaf/beans/Item.java", "package app.leaf.beans;"
                            + " public class Item { public int n; private String s;"
                            + " private java.util.List<String> l = java.util.List.of(\"a\");"
                            + " public java.util.List<String> getL() { return l; }"
                            + " public void setL(java.util.List<String> l) { this.l = l; }"
                            + " public String getS() { return s; }"
                            + " public void setS(String s) { this.s = s; } }"));
            ObjectMapper plain = JsonMapper.builder()
                    .disable(MapperFeature.CAN_OVERRIDE_ACCESS_MODIFIERS).build();
            PrebakedCodecGenerator.generate(plain,
                    List.of(item(layer(modules, "app.leaf"), "app.leaf")))
                    .writeTo(modules.resolve("app.leaf"));
            Class<?> item = item(layer(modules, "app.leaf"), "app.leaf");
            Object value = JsonMapper.builder().build().readValue("{}", item);
            for (BlackbirdModule module : List.of(BlackbirdModule.withPrebakedCodecs(),
                    new BlackbirdModule())) {
                ObjectMapper bb = plain.rebuild().addModule(module).build();
                for (String json : new String[] { "{}", "{\"n\":3}", "{\"s\":\"x\"}",
                        "{\"l\":[\"b\"]}" }) {
                    assertEquals(outcome(() -> plain.readValue(json, item).getClass()),
                            outcome(() -> bb.readValue(json, item).getClass()), to + json);
                }
                assertEquals(outcome(() -> plain.writeValueAsString(value)),
                        outcome(() -> bb.writeValueAsString(value)), to);
            }
        }
    }

    private static String outcome(Callable<?> call) {
        try {
            return "OK " + call.call();
        } catch (Exception e) {
            return e.getClass().getName() + ": " + e.getMessage().replaceAll("@[0-9a-f]+", "@");
        }
    }
}
