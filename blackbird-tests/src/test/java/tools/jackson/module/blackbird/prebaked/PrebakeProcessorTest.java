package tools.jackson.module.blackbird.prebaked;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.module.blackbird.BlackbirdModule;

import static org.junit.jupiter.api.Assertions.*;

/** javac with the processor jar of Blackbird alone as processor path. */
public class PrebakeProcessorTest
{
    private static final String ORDER =
            "package app; public record Order(int id, String name) { }";

    private static String mapper(String annotation, String body) {
        return "package app; import tools.jackson.databind.ObjectMapper;"
                + " import tools.jackson.databind.json.JsonMapper;"
                + " import tools.jackson.module.blackbird.*;"
                + annotation + " class Mappers implements java.util.function.Supplier<ObjectMapper>"
                + " { public ObjectMapper get() { " + body + " } }";
    }

    private record Compiled(boolean success, List<Diagnostic<? extends JavaFileObject>> diagnostics,
            List<String> codecs) {
        boolean has(Diagnostic.Kind kind, String text) {
            return diagnostics.stream().anyMatch(d -> d.getKind() == kind
                    && d.getMessage(null).contains(text));
        }
    }

    private static Compiled compile(Path dir, String... sources) throws Exception {
        return compile(dir, List.of(), sources);
    }

    private static Compiled compile(Path dir, List<Path> more, String... sources)
            throws Exception {
        return compile(dir, more, List.of(), sources);
    }

    private static Compiled compile(Path dir, List<Path> more, List<String> moreOptions,
            String... sources) throws Exception {
        Path blackbird = Path.of(BlackbirdModule.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI());
        if (Files.isRegularFile(blackbird)) {
            blackbird = blackbird.resolveSibling(blackbird.getFileName().toString()
                    .replaceFirst("\\.jar$", "-processor.jar"));
            assertTrue(Files.exists(blackbird), blackbird.toString());
        }
        Path src = Files.createDirectories(dir.resolve("src"));
        Path out = Files.createDirectories(dir.resolve("out"));
        List<Path> files = new ArrayList<>(more);
        for (int i = 0; i < sources.length; i++) {
            String name = sources[i].contains("module app") ? "module-info"
                    : sources[i].replaceFirst("(?s).*?(?:class|record|interface) (\\w+).*", "$1");
            files.add(Files.writeString(src.resolve(name + ".java"), sources[i]));
        }
        boolean modular = files.stream().anyMatch(f -> f.endsWith("module-info.java"));
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean success;
        try (StandardJavaFileManager fm = javac.getStandardFileManager(null, null, null)) {
            List<String> options = new ArrayList<>(List.of(
                    "-processorpath", blackbird.toString(),
                    modular ? "-p" : "-cp", System.getProperty("java.class.path")
                            + java.io.File.pathSeparator + dir.resolve("lib"),
                    "-Xlint:processing", "-d", out.toString()));
            options.addAll(moreOptions);
            success = javac.getTask(null, fm, diagnostics, options, null,
                    fm.getJavaFileObjectsFromPaths(files)).call();
        }
        Path app = out.resolve("app");
        List<String> codecs = List.of();
        if (Files.exists(app)) {
            try (Stream<Path> all = Files.list(app)) {
                codecs = all.map(p -> p.getFileName().toString())
                        .filter(n -> n.startsWith("BB")).sorted().toList();
            }
        }
        return new Compiled(success, diagnostics.getDiagnostics(), codecs);
    }

    @Test
    public void writesTheCodecs(@TempDir Path dir) throws Exception {
        Compiled c = compile(dir, ORDER,
                mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();"));
        assertTrue(c.success(), c.toString());
        assertFalse(c.has(Diagnostic.Kind.WARNING, "PrebakeCodecs"), c.toString());
        assertEquals(2, c.codecs().size(), c.toString());
        assertTrue(c.codecs().get(0).startsWith("BBReader_Order_"), c.toString());
        assertTrue(Files.exists(dir.resolve("out/META-INF/tools.jackson.module.blackbird/codecs")));
    }

    @Test
    public void codecsOfAnEarlierCompilationAreReplaced(@TempDir Path dir) throws Exception {
        String mapper = mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();");
        List<String> first = compile(dir, ORDER, mapper).codecs();
        List<String> second = compile(dir, ORDER.replace("int id", "long id"), mapper).codecs();
        assertEquals(2, second.size());
        assertTrue(second.stream().noneMatch(first::contains), first + " " + second);
    }

    // A class directory, as of another module of the build.
    @Test
    public void typeWithANonAsciiName(@TempDir Path dir) throws Exception {
        Path lib = Files.createDirectories(dir.resolve("lib"));
        Path source = Files.writeString(Files.createDirectories(dir.resolve("dep"))
                .resolve("Gr\u00f6\u00dfe.java"),
                "package dep; public class Gr\u00f6\u00dfe { public int n; }");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-encoding", "UTF-8", "-d", lib.toString(), source.toString()));
        Compiled c = compile(dir, ORDER, mapper("@PrebakeCodecs({Order.class, dep.Gr\\u00f6\\u00dfe.class})",
                "return new JsonMapper();"));
        assertTrue(c.success(), c.toString());
        assertTrue(c.has(Diagnostic.Kind.NOTE, "4 prebaked codecs"), c.toString());
    }

    // The second compilation has one of the two, as an incremental build can.
    @Test
    public void codecsOfAClassThatIsNotCompiledAgainStay(@TempDir Path dir) throws Exception {
        String orders = mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();");
        String customers = orders.replace("Order.class", "Customer.class")
                .replace("class Mappers", "class Customers");
        String customer = "package app; public record Customer(int id) { }";
        List<String> all = compile(dir, ORDER, orders, customer, customers).codecs();
        assertEquals(4, all.size(), all.toString());
        assertEquals(all, compile(dir, ORDER, orders).codecs());
        Files.delete(dir.resolve("out/app/Customers.class"));
        assertEquals(2, compile(dir, ORDER, orders).codecs().size());
    }

    // It is not even initialized.
    @Test
    public void classThatNoLongerAsksIsLeftOut(@TempDir Path dir) throws Exception {
        String orders = mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();");
        String customers = orders.replace("Order.class", "Customer.class")
                .replace("class Mappers", "class Customers");
        String customer = "package app; public record Customer(int id) { }";
        assertEquals(4, compile(dir, ORDER, orders, customer, customers).codecs().size());
        assertTrue(compile(dir, "package app; public class Customers {"
                + " static final int PORT = Integer.parseInt(\"no config\"); }").success());
        Compiled c = compile(dir, ORDER, orders);
        assertTrue(c.success(), c.toString());
        assertEquals(2, c.codecs().size(), c.toString());
    }

    @Test
    public void failureOfTheMapperFailsTheCompilation(@TempDir Path dir) throws Exception {
        Compiled c = compile(dir, ORDER, mapper("@PrebakeCodecs(Order.class)",
                "throw new IllegalStateException(\"no config\");"));
        assertTrue(c.has(Diagnostic.Kind.ERROR, "no config"), c.toString());
        assertFalse(c.success(), c.toString());
        assertEquals(List.of(), c.codecs());
    }

    // A failure to resolve is a failure of the codec.
    @Test
    public void failedCodecWarnsOrFails(@TempDir Path dir) throws Exception {
        String bad = "package app; public class Bad {"
                + " @com.fasterxml.jackson.annotation.JsonProperty(\"x\") public void setA(int a) { }"
                + " @com.fasterxml.jackson.annotation.JsonProperty(\"x\") public void setB(int b) { } }";
        Compiled lenient = compile(dir.resolve("lenient"), ORDER, bad,
                mapper("@PrebakeCodecs({Order.class, Bad.class})", "return new JsonMapper();"));
        assertTrue(lenient.success(), lenient.toString());
        assertTrue(lenient.codecs().size() >= 2, lenient.toString());
        assertTrue(lenient.diagnostics().stream().anyMatch(d -> d.getMessage(null).contains("app.Bad")
                && (d.getKind() == Diagnostic.Kind.WARNING)), lenient.toString());
        Compiled strict = compile(dir.resolve("strict"), ORDER, bad, mapper(
                "@PrebakeCodecs(value = {Order.class, Bad.class}, strict = true)",
                "return new JsonMapper();"));
        assertTrue(strict.has(Diagnostic.Kind.ERROR, "app.Bad"), strict.toString());
        assertFalse(strict.success(), strict.toString());
        assertEquals(List.of(), strict.codecs());
    }

    @Test
    public void nothingAfterACompilationError(@TempDir Path dir) throws Exception {
        String order = "package app; public class Order { int x = \"\"; }";
        String mapper = mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();");
        for (List<String> sources : List.of(List.of(order, mapper), List.of(mapper, order))) {
            Compiled c = compile(dir, sources.toArray(String[]::new));
            assertFalse(c.success());
            assertEquals(1, c.diagnostics().size(), c.toString());
            assertEquals(List.of(), c.codecs());
        }
    }

    // javac finds the bean on the source path, and writes no class file for it.
    @Test
    public void beanThatJavacDoesNotWrite(@TempDir Path dir) throws Exception {
        Path path = Files.createDirectories(dir.resolve("path/app"));
        Files.writeString(path.resolve("Order.java"), ORDER);
        List<String> options = List.of("-sourcepath", path.getParent().toString(), "-implicit:none");
        Compiled lenient = compile(dir, List.of(), options,
                mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();"));
        assertTrue(lenient.success(), lenient.toString());
        assertTrue(lenient.has(Diagnostic.Kind.WARNING, "[app.Order]"), lenient.toString());
        assertEquals(List.of(), lenient.codecs());
        Compiled strict = compile(dir, List.of(), options, mapper(
                "@PrebakeCodecs(value = Order.class, strict = true)", "return new JsonMapper();"));
        assertFalse(strict.success(), strict.toString());
        assertTrue(strict.has(Diagnostic.Kind.ERROR, "[app.Order]"), strict.toString());
    }

    @Test
    public void propertiesWithoutAFixedOrderWarnOrFail(@TempDir Path dir) throws Exception {
        String bean = "package app; public class Order { public int getA() { return 1; }"
                + " public int getB() { return 2; } }";
        String body = "return JsonMapper.builderWithJackson2Defaults().build();";
        Compiled lenient = compile(dir, bean, mapper("@PrebakeCodecs(Order.class)", body));
        assertTrue(lenient.success(), lenient.toString());
        assertTrue(lenient.has(Diagnostic.Kind.WARNING, "@JsonPropertyOrder"), lenient.toString());
        Compiled strict = compile(dir, bean,
                mapper("@PrebakeCodecs(value = Order.class, strict = true)", body));
        assertFalse(strict.success(), strict.toString());
        assertTrue(strict.has(Diagnostic.Kind.ERROR, "@JsonPropertyOrder"), strict.toString());
    }

    @Test
    public void packageInfoAndNestedTypes(@TempDir Path dir) throws Exception {
        Path source = Files.writeString(Files.createDirectories(dir.resolve("src"))
                .resolve("package-info.java"), "/** Doc. */ package app;");
        Compiled c = compile(dir, List.of(source), ORDER,
                "package app; interface Outer { enum E { A { } } record R(int x) { } }",
                mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();"));
        assertTrue(c.success(), c.toString());
        assertEquals(2, c.codecs().size(), c.toString());
    }

    @Test
    public void namedModuleIsToldToRunTheGenerator(@TempDir Path dir) throws Exception {
        Compiled c = compile(dir, ORDER,
                mapper("@PrebakeCodecs(Order.class)", "return new JsonMapper();"),
                "module app { requires tools.jackson.databind;"
                        + " requires tools.jackson.module.blackbird; }");
        assertTrue(c.success(), c.toString());
        assertTrue(c.has(Diagnostic.Kind.WARNING, "PrebakedCodecGenerator"), c.toString());
        assertEquals(List.of(), c.codecs());
    }
}
