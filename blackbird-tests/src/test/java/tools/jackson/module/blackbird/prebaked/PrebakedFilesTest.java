package tools.jackson.module.blackbird.prebaked;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import tools.jackson.module.blackbird.PrebakeCodecs;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;

import static org.junit.jupiter.api.Assertions.*;

/** What Result.writeTo and PrebakedCodecGenerator.main leave in a directory. */
public class PrebakedFilesTest
{
    public static class One { public int a; }

    public static class Two { public int b; }

    @PrebakeCodecs(One.class)
    static class OneMapper implements Supplier<ObjectMapper> {
        @Override
        public ObjectMapper get() { return new JsonMapper(); }
    }

    @PrebakeCodecs(value = Two.class, strict = true)
    static class TwoMapper extends OneMapper { }

    @PrebakeCodecs(One.class)
    static class NoSupplier { }

    private static final String MARKER = "META-INF/tools.jackson.module.blackbird/codecs";

    private static Set<String> files(Path dir) throws IOException {
        try (Stream<Path> all = Files.walk(dir)) {
            return all.filter(Files::isRegularFile)
                    .map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static PrebakedCodecGenerator.Result generate(Class<?>... types) {
        return PrebakedCodecGenerator.generate(new JsonMapper(), List.of(types));
    }

    @Test
    public void metadataNamesEachCodec() throws Exception {
        PrebakedCodecGenerator.Result r = generate(One.class);
        String path = r.files().keySet().stream()
                .filter(f -> f.endsWith("/reachability-metadata.json")).findFirst().orElseThrow();
        assertTrue(path.startsWith("META-INF/native-image/"), path);
        JsonNode metadata = new JsonMapper().readTree(r.files().get(path));
        Set<String> types = new TreeSet<>();
        for (JsonNode type : metadata.get("reflection")) {
            types.add(type.get("type").stringValue());
            assertEquals("<init>", type.get("methods").get(0).get("name").stringValue());
        }
        assertEquals(r.classNames(), types);
        assertEquals(MARKER, metadata.get("resources").get(0).get("glob").stringValue());
    }

    @Test
    public void nothingToShipWithoutCodecs() {
        assertEquals(Set.of(), generate(Integer.class).files().keySet());
    }

    @Test
    public void writeReplacesTheEarlierFiles(@TempDir Path dir) throws Exception {
        generate(One.class).writeTo(dir);
        Path other = Files.writeString(dir.resolve("BBReader_mine.txt"), "x");
        PrebakedCodecGenerator.Result two = generate(Two.class);
        two.writeTo(dir);
        Set<String> expected = new TreeSet<>(two.files().keySet());
        expected.add(other.getFileName().toString());
        assertEquals(expected, files(dir));

        generate(Integer.class).writeTo(dir);
        assertEquals(Set.of(other.getFileName().toString()), files(dir));
    }

    @Test
    public void mainReplacesInTheCurrentDirectory(@TempDir Path dir) throws Exception {
        generate(Two.class).writeTo(dir);
        String classPath = Stream.of(System.getProperty("java.class.path").split(File.pathSeparator))
                .map(p -> Path.of(p).toAbsolutePath().toString())
                .collect(Collectors.joining(File.pathSeparator));
        Process main = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", classPath,
                PrebakedCodecGenerator.class.getName(), ".", OneMapper.class.getName())
                .directory(dir.toFile()).redirectErrorStream(true).start();
        String out;
        try (InputStream in = main.getInputStream()) {
            out = new String(in.readAllBytes());
        }
        assertEquals(0, main.waitFor(), out);
        assertEquals(generate(One.class).files().keySet(), files(dir), out);
    }

    // The marker is a file that anything can change.
    @Test
    public void writeDeletesOnlyItsOwnFiles(@TempDir Path dir) throws Exception {
        Path classes = Files.createDirectory(dir.resolve("classes"));
        Files.writeString(dir.resolve("BBReader_X.class"), "x");
        Files.writeString(classes.resolve("Mine.class"), "x");
        Files.createDirectories(classes.resolve(MARKER).getParent());
        Files.writeString(classes.resolve(MARKER),
                "Mine.class\n../BBReader_X.class\n/BBReader_X.class\n" + MARKER + "\n");
        generate(Integer.class).writeTo(classes);
        assertEquals(Set.of("BBReader_X.class", "classes/Mine.class"), files(dir));
    }

    @Test
    public void mainWritesTheCodecsOfAllClasses(@TempDir Path dir) throws Exception {
        PrebakedCodecGenerator.main(new String[] { dir.toString(), OneMapper.class.getName(),
                TwoMapper.class.getName() });
        assertEquals(generate(One.class, Two.class).files().keySet(), files(dir));
    }

    @Test
    public void mainLeavesOutAClassThatIsNotGiven(@TempDir Path dir) throws Exception {
        String name = TwoMapper.class.getName();
        Path cls = dir.resolve(name.replace('.', '/') + ".class");
        Files.createDirectories(cls.getParent());
        try (InputStream in = TwoMapper.class.getResourceAsStream("PrebakedFilesTest$TwoMapper.class")) {
            Files.copy(in, cls);
        }
        PrebakedCodecGenerator.main(new String[] { dir.toString(), OneMapper.class.getName(), name });
        PrebakedCodecGenerator.main(new String[] { dir.toString(), OneMapper.class.getName() });
        Files.delete(cls);
        assertEquals(generate(One.class).files().keySet(), files(dir));
    }

    @Test
    public void mainFailsAndWritesNothing(@TempDir Path dir) throws Exception {
        assertThrows(IllegalStateException.class, () -> PrebakedCodecGenerator.main(new String[] {
                dir.toString(), OneMapper.class.getName(), NoSupplier.class.getName() }));
        assertThrows(IllegalStateException.class, () -> PrebakedCodecGenerator.main(new String[] {
                dir.toString(), "no.such.Class" }));
        assertThrows(IllegalArgumentException.class,
                () -> PrebakedCodecGenerator.main(new String[] { dir.toString() }));
        assertEquals(Set.of(), files(dir));
    }
}
