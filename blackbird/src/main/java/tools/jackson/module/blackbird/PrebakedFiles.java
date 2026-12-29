package tools.jackson.module.blackbird;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import tools.jackson.core.io.JsonStringEncoder;
import tools.jackson.module.blackbird.codegen.StaticLinkage;
import tools.jackson.module.blackbird.internal.CodecArguments;

/**
 * The files that ship with prebaked codecs: a marker, which tells the run time
 * that there are codecs and lists the files of one output directory and the
 * classes with {@code @PrebakeCodecs} that asked for them, and the
 * reachability metadata of a native image.
 */
final class PrebakedFiles
{
    static final String MARKER = "META-INF/tools.jackson.module.blackbird/codecs";

    private static final String METADATA_DIR =
            "META-INF/native-image/tools.jackson.module/blackbird-codecs-";

    private static final String REQUESTER = "@";

    // The only files that write() deletes: those that complete() names.
    private static final Pattern OWN = Pattern.compile(
            "(?:[^/]+/)*BB(?:Reader|Writer)_[^/]+\\.class|"
                    + Pattern.quote(METADATA_DIR) + "[0-9a-f]+/reachability-metadata\\.json");

    private PrebakedFiles() { }

    static boolean shippedWith(ClassLoader loader) {
        return loader.getResource(MARKER) != null;
    }

    /** The class files, by path, with the files that ship with them. */
    static Map<String, byte[]> complete(Map<String, byte[]> classFiles,
            Collection<String> classNames, Collection<String> requesters) {
        Map<String, byte[]> files = new TreeMap<>(classFiles);
        if (!classFiles.isEmpty()) {
            // Named after its content: jars merged into one keep them all.
            files.put(METADATA_DIR + StaticLinkage.digest(String.join(" ", classNames))
                    + "/reachability-metadata.json", utf8(metadata(classNames)));
            StringBuilder marker = new StringBuilder();
            files.keySet().forEach(path -> marker.append(path).append('\n'));
            requesters.forEach(name -> marker.append(REQUESTER).append(name).append('\n'));
            files.put(MARKER, utf8(marker.toString()));
        }
        return files;
    }

    private static String metadata(Collection<String> classNames) {
        return classNames.stream().map(name -> "    { \"type\": \""
                + new String(JsonStringEncoder.getInstance().quoteAsCharArray(name))
                + "\", \"methods\": [ { \"name\": \"<init>\", \"parameterTypes\": [ \""
                + CodecArguments.class.getName() + "\" ] } ] }")
                .collect(Collectors.joining(",\n", "{\n  \"reflection\": [\n",
                        "\n  ],\n  \"resources\": [ { \"glob\": \"" + MARKER + "\" } ]\n}\n"));
    }

    private static List<String> marker(Path dir) throws IOException {
        Path marker = dir.resolve(MARKER);
        return Files.exists(marker) ? Files.readAllLines(marker, StandardCharsets.UTF_8)
                : List.of();
    }

    /** The classes that asked for the codecs in the directory and are still there. */
    static List<String> requesters(Path dir) throws IOException {
        return marker(dir).stream().filter(line -> line.startsWith(REQUESTER))
                .map(line -> line.substring(REQUESTER.length()))
                .filter(name -> Files.exists(dir.resolve(name.replace('.', '/') + ".class")))
                .toList();
    }

    /** Replaces the files of an earlier call in the directory. */
    static void write(Path classesDir, Map<String, byte[]> files) throws IOException {
        Path dir = classesDir.toAbsolutePath().normalize();
        for (String path : marker(dir)) {
            if (!files.containsKey(path) && OWN.matcher(path).matches()) {
                Path file = dir.resolve(path).normalize();
                if (file.startsWith(dir)) {
                    Files.deleteIfExists(file);
                }
            }
        }
        Files.deleteIfExists(dir.resolve(MARKER));
        for (Map.Entry<String, byte[]> file : files.entrySet()) {
            Path path = dir.resolve(file.getKey());
            Files.createDirectories(path.getParent());
            Files.write(path, file.getValue());
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
