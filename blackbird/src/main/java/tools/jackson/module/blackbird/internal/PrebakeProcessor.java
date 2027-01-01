package tools.jackson.module.blackbird.internal;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;

import javax.annotation.processing.AbstractProcessor;
import javax.annotation.processing.Filer;
import javax.annotation.processing.ProcessingEnvironment;
import javax.annotation.processing.RoundEnvironment;
import javax.lang.model.SourceVersion;
import javax.lang.model.element.Element;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.StandardLocation;

import com.sun.source.util.JavacTask;
import com.sun.source.util.TaskEvent;
import com.sun.source.util.TaskListener;

/**
 * Runs PrebakedCodecGenerator for each class with {@code @PrebakeCodecs}, when
 * the Java compiler finished: the generator needs the compiled classes. It
 * loads them, and the application's own Blackbird and Jackson, from the class
 * path of the compilation. This class is not in the main jar, but in one of its
 * own: javac before JDK 23 starts each processor that it finds on the class path.
 */
public final class PrebakeProcessor extends AbstractProcessor
{
    private static final String PACKAGE = "tools.jackson.module.blackbird.";

    private final Set<String> _requested = new HashSet<>();

    // Those whose class file this compilation wrote.
    private final List<String> _compiled = new ArrayList<>();

    // The classes that javac analyzed and did not write: those with an error,
    // and with -implicit:none those that it found on the source path.
    private final Set<String> _unwritten = new HashSet<>();

    // The classes that javac was told to compile.
    private final Set<String> _roots = new HashSet<>();

    private boolean _strict;

    @Override
    public Set<String> getSupportedAnnotationTypes() {
        return Set.of(PACKAGE + "PrebakeCodecs");
    }

    @Override
    public SourceVersion getSupportedSourceVersion() {
        return SourceVersion.latest();
    }

    @Override
    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
        for (Element root : round.getRootElements()) {
            if (root instanceof TypeElement type) {
                _roots.add(processingEnv.getElementUtils().getBinaryName(type).toString());
            }
        }
        for (TypeElement annotation : annotations) {
            for (Element e : round.getElementsAnnotatedWith(annotation)) {
                if (!processingEnv.getElementUtils().getModuleOf(e).isUnnamed()) {
                    report("WARNING", "Blackbird does not generate codecs from the compiler in a"
                            + " named module. Run " + PACKAGE + "PrebakedCodecGenerator after"
                            + " the compilation.");
                } else if (_requested.isEmpty() && !listen()) {
                    report("WARNING", "Blackbird generates codecs only from javac. Run "
                            + PACKAGE + "PrebakedCodecGenerator after the compilation.");
                    return true;
                } else {
                    _requested.add(processingEnv.getElementUtils()
                            .getBinaryName((TypeElement) e).toString());
                    _strict |= strict(e, annotation);
                }
            }
        }
        return true;
    }

    private static boolean strict(Element e, TypeElement annotation) {
        return e.getAnnotationMirrors().stream()
                .filter(a -> a.getAnnotationType().asElement().equals(annotation))
                .flatMap(a -> a.getElementValues().entrySet().stream())
                .anyMatch(v -> v.getKey().getSimpleName().contentEquals("strict")
                        && Boolean.TRUE.equals(v.getValue().getValue()));
    }

    private boolean listen() {
        try {
            JavacTask.instance(processingEnv).addTaskListener(new TaskListener() {
                @Override
                public void finished(TaskEvent event) {
                    TypeElement type = event.getTypeElement();
                    if (event.getKind() == TaskEvent.Kind.ANALYZE) {
                        // Not package-info and module-info, which can have no class file.
                        if (type != null && !type.getSimpleName().toString().endsWith("-info")) {
                            _unwritten.add(processingEnv.getElementUtils()
                                    .getBinaryName(type).toString());
                        }
                    } else if (event.getKind() == TaskEvent.Kind.GENERATE) {
                        String name = processingEnv.getElementUtils()
                                .getBinaryName(type).toString();
                        _unwritten.remove(name);
                        if (_requested.contains(name)) {
                            _compiled.add(name);
                        }
                    } else if (event.getKind() == TaskEvent.Kind.COMPILATION
                            && !_requested.isEmpty() && _compiled.size() == _requested.size()
                            && Collections.disjoint(_unwritten, _roots)) {
                        if (_unwritten.isEmpty()) {
                            generate();
                        } else {
                            report(_strict ? "ERROR" : "WARNING", "Blackbird generated no codecs,"
                                    + " because javac did not write " + new TreeSet<>(_unwritten)
                                    + ". Compile without -implicit:none, or run " + PACKAGE
                                    + "PrebakedCodecGenerator after the compilation.");
                        }
                    }
                }
            });
            return true;
        } catch (IllegalArgumentException | LinkageError e) {
            return false; // another compiler
        }
    }

    private void generate() {
        Thread thread = Thread.currentThread();
        ClassLoader context = thread.getContextClassLoader();
        Filer filer = processingEnv.getFiler();
        try {
            Path marker = Path.of(filer.getResource(StandardLocation.CLASS_OUTPUT, "", "x").toUri());
            Path classesDir = marker.getParent();
            try (CompilationLoader loader = new CompilationLoader(filer, classesDir)) {
                thread.setContextClassLoader(loader);
                Method bake = loader.loadClass(PACKAGE + "PrebakedCodecGenerator")
                        .getDeclaredMethod("bakeCompiled", Path.class, List.class,
                                BiConsumer.class);
                bake.setAccessible(true);
                Collections.sort(_compiled);
                bake.invoke(null, classesDir, _compiled,
                        (BiConsumer<String, String>) this::report);
            }
        } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError e) {
            report("ERROR", "Blackbird cannot generate prebaked codecs: "
                    + ((e instanceof InvocationTargetException) ? e.getCause() : e));
        } finally {
            thread.setContextClassLoader(context);
        }
    }

    private void report(String kind, String message) {
        processingEnv.getMessager().printMessage(Diagnostic.Kind.valueOf(kind), message);
    }

    // The class path of the compilation, which a processor can only ask for
    // one file at a time: each entry is added when a file of it is first asked for.
    private static final class CompilationLoader extends URLClassLoader
    {
        private final Filer _filer;

        private final Set<URI> _entries = new HashSet<>();

        CompilationLoader(Filer filer, Path classesDir) throws MalformedURLException {
            super(new URL[] { classesDir.toUri().toURL() }, ClassLoader.getPlatformClassLoader());
            _filer = filer;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            addEntryOf(name.replace('.', '/') + ".class");
            return super.findClass(name);
        }

        @Override
        public URL findResource(String name) {
            addEntryOf(name);
            return super.findResource(name);
        }

        @Override
        public Enumeration<URL> findResources(String name) throws IOException {
            addEntryOf(name);
            return super.findResources(name);
        }

        private synchronized void addEntryOf(String name) {
            try {
                int slash = name.lastIndexOf('/');
                URI uri = _filer.getResource(StandardLocation.CLASS_PATH,
                        (slash < 0) ? "" : name.substring(0, slash).replace('/', '.'),
                        name.substring(slash + 1)).toUri();
                URI entry;
                if (uri.getScheme().equals("jar")) {
                    String jar = uri.toString();
                    entry = URI.create(jar.substring(4, jar.lastIndexOf("!/")));
                } else {
                    Path dir = Path.of(uri);
                    for (int i = Path.of(name).getNameCount(); i > 0; i--) {
                        dir = dir.getParent();
                    }
                    entry = dir.toUri();
                }
                if (_entries.add(entry)) {
                    addURL(entry.toURL());
                }
            } catch (IOException | RuntimeException e) {
                // Not on the class path: the caller reports a class that is missing.
            }
        }
    }
}
