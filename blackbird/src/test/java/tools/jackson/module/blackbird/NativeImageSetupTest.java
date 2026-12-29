package tools.jackson.module.blackbird;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonProperty;

import tools.jackson.core.JsonParser;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * In a native image, new BlackbirdModule() returns from setupModule before it
 * asks the setup context anything, as published. The check runs in a JVM
 * started with the property by which databind's NativeImageUtil detects a
 * native image.
 */
public class NativeImageSetupTest
{
    public static void main(String[] args) {
        JacksonModule.SetupContext context = (JacksonModule.SetupContext) Proxy.newProxyInstance(
                NativeImageSetupTest.class.getClassLoader(),
                new Class<?>[] { JacksonModule.SetupContext.class }, (proxy, method, a) -> {
                    throw new IllegalStateException("asked " + method.getName());
                });
        new BlackbirdModule().setupModule(context);
        System.out.println("asked nothing");
    }

    // As a file path: URL.getPath() keeps escapes such as %20.
    private static String codeSource(Class<?> cls) {
        try {
            return Path.of(cls.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    public void defaultModuleAsksNothingInANativeImage() throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        String path = Stream.of(BlackbirdModule.class, NativeImageSetupTest.class,
                        ObjectMapper.class, JsonParser.class, JsonProperty.class)
                .map(NativeImageSetupTest::codeSource)
                .collect(Collectors.joining(File.pathSeparator));
        Process p = new ProcessBuilder(java.toString(),
                "-Dorg.graalvm.nativeimage.imagecode=runtime", "-cp", path,
                NativeImageSetupTest.class.getName()).redirectErrorStream(true).start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes()).strip();
        }
        assertEquals(0, p.waitFor(), out);
        assertEquals("asked nothing", out);
    }
}
