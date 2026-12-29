package tools.jackson.module.blackbird;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.PrebakedCodecs.Lookup;

import static org.junit.jupiter.api.Assertions.*;

/**
 * On the JVM, a module from {@link BlackbirdModule#withPrebakedCodecs()} loads
 * no ClassFile API class that plain Jackson does not.
 */
public class PrebakedClassLoadingTest
{
    /**
     * On the JVM, a mapper with a prebaked module that finds the codecs of
     * Bean (generated here, on the child's class path) and the module's
     * lookup record load no ClassFile API class that the same mapper without
     * Blackbird does not.
     */
    @Test
    public void prebakedModuleLoadsNoClassFileApiClass(@TempDir Path codecs) throws Exception {
        PrebakedCodecGenerator.generate(JsonMapper.builder().build(), List.of(Bean.class)).files().forEach((name, bytes) -> {
                    try {
                        Files.createDirectories(codecs.resolve(name).getParent());
                        Files.write(codecs.resolve(name), bytes);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
        Set<String> plain = classFileApiLoads("plain", codecs);
        Set<String> prebaked = classFileApiLoads("prebaked", codecs);
        prebaked.removeAll(plain);
        assertEquals(Set.of(), prebaked);
    }

    public static class Bean {
        public int x = 1;
        public String name = "b";
        public List<Bean> next = new ArrayList<>();
    }

    public static class Child {
        public static void main(String[] args) throws Exception {
            PrebakedBlackbirdModule module = args[0].equals("prebaked")
                    ? BlackbirdModule.withPrebakedCodecs() : null;
            ObjectMapper mapper = (module != null)
                    ? JsonMapper.builder().addModule(module).build()
                    : JsonMapper.builder().build();
            Bean bean = new Bean();
            bean.next.add(new Bean());
            Bean back = mapper.readValue(mapper.writeValueAsString(bean), Bean.class);
            if (back.next.size() != 1) {
                throw new AssertionError("round trip");
            }
            if (module != null) {
                System.out.println(module.prebakedCodecs().lookups());
            }
        }
    }

    private static Set<String> classFileApiLoads(String mode, Path codecs) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String path = codecs + File.pathSeparator + Stream.of(BlackbirdModule.class, Child.class,
                        ObjectMapper.class, JsonParser.class, JsonProperty.class)
                .map(PrebakedClassLoadingTest::codeSource)
                .collect(Collectors.joining(File.pathSeparator));
        Process p = new ProcessBuilder(java.toString(), "-Xlog:class+load=info:stdout",
                "-cp", path, Child.class.getName(), mode)
                .redirectErrorStream(true).start();
        List<String> out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes()).lines().toList();
        }
        assertEquals(0, p.waitFor(), String.join("\n", out));
        assertEquals(mode.equals("prebaked"), out.contains(Stream.of(Direction.values())
                .map(d -> new Lookup(Bean.class.getName(), d, true)).toList().toString()),
                String.join("\n", out));
        Set<String> loaded = new TreeSet<>();
        for (String line : out) {
            int at = line.indexOf("[class,load] ");
            if (at >= 0) {
                String name = line.substring(at + 13).split(" ")[0];
                if (name.startsWith("java.lang.classfile.")
                        || name.startsWith("jdk.internal.classfile.")) {
                    loaded.add(name);
                }
            }
        }
        // The check needs the log: the JDK loads ClassFile API classes for lambdas.
        assertFalse(loaded.isEmpty(), String.join("\n", out));
        return loaded;
    }

    private static String codeSource(Class<?> cls) {
        try {
            return Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}
