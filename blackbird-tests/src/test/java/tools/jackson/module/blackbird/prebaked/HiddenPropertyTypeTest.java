package tools.jackson.module.blackbird.prebaked;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.blackbird.PrebakedCodecGenerator;
import tools.jackson.module.blackbird.PrebakedCodecGenerator.Unaccelerated;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A bean that inherits a property from a class of another loader, whose type the
 * bean's loader does not see: no codec for an application with one loader, which
 * is reported and is not a failure.
 */
public class HiddenPropertyTypeTest
{
    @TempDir
    Path dir;

    @Test
    public void typeHiddenFromTheBeansLoader() throws Exception {
        Path lib = Files.createDirectory(dir.resolve("lib"));
        Path app = Files.createDirectory(dir.resolve("app"));
        compile(lib, "", "Kid", "package lib; public class Kid { public int n = 1; }");
        compile(lib, lib.toString(), "Base", "package lib; public class Base {"
                + " public Kid getKid() { return new Kid(); } }");
        compile(app, lib.toString(), "Bean", "package app; public class Bean extends lib.Base {"
                + " public int y; }");
        ClassLoader jackson = getClass().getClassLoader();
        try (URLClassLoader libs = new URLClassLoader(new URL[] { lib.toUri().toURL() }, jackson);
                URLClassLoader apps = new URLClassLoader(new URL[] { app.toUri().toURL() },
                        without("lib.Kid", libs))) {
            assertThrows(ClassNotFoundException.class, () -> apps.loadClass("lib.Kid"));
            PrebakedCodecGenerator.Result r = PrebakedCodecGenerator.generate(
                    JsonMapper.builder().build(), List.of(apps.loadClass("app.Bean")));
            assertEquals(List.of(), r.unaccelerated().stream()
                    .filter(Unaccelerated::isFailure).toList());
            assertEquals(1, r.unaccelerated().stream().filter(u -> u.propertyName() == null
                    && u.typeName().equals("app.Bean")
                    && u.reason().endsWith("(in an application with one class loader)"))
                    .count(), r.unaccelerated().toString());
            assertEquals(Set.of("app.Bean", "lib.Kid"), Set.copyOf(r.codecOwners().values()));
            // Its writer for one loader would link lib.Kid.
            assertEquals(1, r.classNames().stream()
                    .filter(n -> n.startsWith("app.BBWriter_")).count(), r.classNames().toString());
        }
    }

    private static ClassLoader without(String hidden, ClassLoader parent) {
        return new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (name.equals(hidden)) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        };
    }

    private void compile(Path out, String classPath, String name, String source) throws Exception {
        Path file = Files.writeString(dir.resolve(name + ".java"), source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none",
                "-d", out.toString(), "-cp", classPath, file.toString()));
    }
}
