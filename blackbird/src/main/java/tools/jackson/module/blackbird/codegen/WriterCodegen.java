package tools.jackson.module.blackbird.codegen;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

import tools.jackson.core.SerializableString;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ser.BeanPropertyWriter;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.ViewStrategy;
import tools.jackson.module.blackbird.codegen.StaticLinkage.Link;
import tools.jackson.module.blackbird.internal.CodecArguments;
import tools.jackson.module.blackbird.internal.GeneratedWriterBase;

/**
 * Defines the hidden-class serializer for one bean: assembles the class data
 * (pre-encoded names, stock writers, child writers and getter handles, as
 * named constants), has {@code BeanWriterGenerator} emit the class bytes, and
 * defines the class in this package. Property values load through constant
 * (Object)eV MethodHandles (see {@link MemberHandles}), so the generated
 * bytecode never names the bean class.
 *<p>
 * STATIC linkage ({@link #provide}): the same plan as an ordinary class whose
 * data entries are final fields, filled by position from {@link CodecArguments},
 * and whose accesses are direct ({@link StaticLinkage}); a {@link StaticCodecs}
 * supplies its class.
 */
public final class WriterCodegen
{
    public enum WKind { STRING, INT, LONG, BOOLEAN, CHILD, STOCK }

    // handle loads the property value from the bean, erased to (Object)eV
    // (a getter call or a field read); null for STOCK. link: STATIC linkage's
    // access, in place of handle. child: the generated writer of the value (in
    // STATIC, any bean serializer).
    public record GenWProp(WKind kind, PropertyWriter stock,
            SerializableString name, BeanSerializerBase child, MethodHandle handle,
            Link link) {}

    /**
     * Everything the bytecode emitter needs; the String arrays hold the
     * class-data entry name per property ({@code null} where a property has
     * no such entry). nativePolyWrites: emit a serializeWithType override
     * matching stock BeanSerializerBase's WritableTypeId flow; false (a
     * {@code @JsonTypeId} property exists, whose value feeds the type id)
     * keeps the base forwarding. staticForm: null for HIDDEN; for STATIC, the data
     * fields and member links (handleName then names links).
     */
    record Plan(String className, List<GenWProp> props, String[] stockName,
            String[] nameName, String[] childName, String[] selfName, String[] handleName,
            ViewStrategy views, boolean includeByDefault, boolean nativePolyWrites,
            StaticLinkage.Form staticForm) {}

    /**
     * The binary name of the class that holds the write helpers of the HIDDEN
     * writers, defined once in this package before the first of them (STATIC
     * writers call {@code internal.WriteHelpers}).
     */
    static final String HELPERS_CLASS = WriterCodegen.class.getPackageName() + ".WriteHelpers";

    private WriterCodegen() {}

    /**
     * Generates and defines the writer, or returns {@code null} when the
     * generated code would be too large for the JIT to compile (see
     * {@link ClassFileEmitters#MAX_METHOD_BYTES}).
     */
    @SuppressWarnings("unchecked")
    public static ValueSerializer<Object> generate(Class<?> beanClass, List<GenWProp> props,
            BeanSerializerBase fallback, ViewStrategy views, boolean includeByDefault,
            boolean nativePolyWrites)
            throws ReflectiveOperationException {
        Map<String, Object> classData = new LinkedHashMap<>();
        String[] stockName = new String[props.size()];
        String[] nameName = new String[props.size()];
        String[] childName = new String[props.size()];
        String[] selfName = new String[props.size()];
        String[] handleName = new String[props.size()];
        StringJoiner layout = new StringJoiner(",");
        for (int i = 0; i < props.size(); i++) {
            GenWProp p = props.get(i);
            String base = p.stock().getName();
            layout.add(base + "=" + p.kind());
            stockName[i] = ReaderCodegen.dataName(classData, base + "Writer");
            classData.put(stockName[i], p.stock());
            if (p.name() != null) {
                nameName[i] = ReaderCodegen.dataName(classData, base + "Name");
                classData.put(nameName[i], p.name());
            }
            if (p.child() != null) {
                childName[i] = ReaderCodegen.dataName(classData, base + "Codec");
                classData.put(childName[i], p.child());
                selfName[i] = ReaderCodegen.dataName(classData, base + "Self");
                classData.put(selfName[i], GeneratedWriterBase.selfReferenceWriter(
                        (BeanPropertyWriter) p.stock()));
            }
            if (p.handle() != null) {
                handleName[i] = ReaderCodegen.dataName(classData, base + "Get");
                classData.put(handleName[i], p.handle());
            }
        }

        HelpersHolder.ensureDefined();
        MethodHandles.Lookup definer = MethodHandles.lookup();
        // A hidden class must be named in its define context's package.
        String className = definer.lookupClass().getPackageName()
                + ".BBWriter_" + ReaderCodegen.codecName(beanClass);
        byte[] bytes = ClassFileEmitters.emit(new Plan(className, props, stockName, nameName,
                childName, selfName, handleName, views, includeByDefault, nativePolyWrites, null));
        if (bytes == null) {
            CodegenDebug.log("writer gate: a generated method is over "
                    + ClassFileEmitters.MAX_METHOD_BYTES + " bytes");
            return null;
        }
        CodegenDump.dump(beanClass, "writer", bytes);
        // Module-context defines never legitimately fail: any throw here is a
        // generator bug, surfaced through the modifier's failure handling.
        MethodHandles.Lookup hidden = definer.defineHiddenClassWithClassData(
                bytes, Map.copyOf(classData), true);
        MethodHandle ctor = hidden.findConstructor(hidden.lookupClass(),
                MethodType.methodType(void.class, BeanSerializerBase.class, String.class));
        try {
            return (ValueSerializer<Object>) ctor.invoke(fallback, layout.toString());
        } catch (RuntimeException | Error e) {
            // As they are: tryGenerate treats StackOverflowError and other
            // VirtualMachineErrors specially.
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("cannot instantiate generated writer", t);
        }
    }

    /** STATIC linkage: the codec of the plan from codecs, or null (stock). */
    @SuppressWarnings("unchecked")
    public static ValueSerializer<Object> provide(StaticCodecs codecs, Class<?> beanClass,
            List<GenWProp> props, BeanSerializerBase fallback, ViewStrategy views,
            boolean includeByDefault, boolean nativePolyWrites)
            throws ReflectiveOperationException {
        int n = props.size();
        String[] stockName = new String[n];
        String[] nameName = new String[n];
        String[] childName = new String[n];
        String[] selfName = new String[n];
        String[] handleName = new String[n];
        List<String> fieldNames = new ArrayList<>();
        List<ClassDesc> fieldTypes = new ArrayList<>();
        List<Object> data = new ArrayList<>();
        Map<String, Link> links = new LinkedHashMap<>();
        List<Class<?>> linked = new ArrayList<>(StaticCodecs.NAMED);
        linked.add(beanClass);
        Set<Integer> viewed = new HashSet<>();
        StringJoiner layout = new StringJoiner(",");
        StringBuilder arms = new StringBuilder();
        for (int i = 0; i < n; i++) {
            GenWProp p = props.get(i);
            layout.add(p.stock().getName() + "=" + p.kind());
            // Positional names: a renamed property changes data, not bytes.
            stockName[i] = field(fieldNames, fieldTypes, data, "w" + i, PropertyWriter.class,
                    p.stock());
            if (p.name() != null) {
                nameName[i] = field(fieldNames, fieldTypes, data, "n" + i,
                        SerializableString.class, p.name());
            }
            if (p.child() != null) {
                childName[i] = field(fieldNames, fieldTypes, data, "c" + i,
                        BeanSerializerBase.class, p.child());
                selfName[i] = field(fieldNames, fieldTypes, data, "s" + i,
                        BeanPropertyWriter.class,
                        GeneratedWriterBase.selfReferenceWriter((BeanPropertyWriter) p.stock()));
            }
            arms.append('|').append(i).append(':').append(p.kind());
            if (p.link() != null) {
                handleName[i] = "get" + i;
                links.put(handleName[i], p.link());
                StaticCodecs.addLinked(linked, p.link().member());
                arms.append(':').append(p.link().key());
            }
            if (views == ViewStrategy.MASK) {
                // Once: getViews() may be user code, and the bytes follow the key.
                boolean v = hasDeclaredViews(p);
                if (v) {
                    viewed.add(i);
                }
                arms.append(v ? ":viewed" : ":unviewed");
            }
        }
        StaticLinkage.Form form = new StaticLinkage.Form(List.copyOf(fieldNames),
                List.copyOf(fieldTypes), Map.copyOf(links), Set.copyOf(viewed));
        String key = StaticLinkage.KEY_START
                + "|codec=writer|linkage=STATIC|bean=" + StaticLinkage.framed(beanClass.getName())
                + "|views=" + views
                + (views == ViewStrategy.MASK ? "|includeByDefault=" + includeByDefault : "")
                + "|nativePolyWrites=" + nativePolyWrites
                + "|arms=" + n + arms
                + "|data=" + form.key();
        String className = StaticLinkage.className("BBWriter", beanClass, key);
        Plan plan = new Plan(className, props, stockName, nameName, childName, selfName,
                handleName, views, includeByDefault, nativePolyWrites, form);
        return (ValueSerializer<Object>) codecs.codec(new StaticCodecs.Plan(beanClass,
                Direction.SERIALIZER, key,
                className, plan,
                new CodecArguments(fallback, null, layout.toString(), data.toArray()),
                GeneratedWriterBase.class, linked));
    }

    static String field(List<String> names, List<ClassDesc> types, List<Object> data,
            String name, Class<?> type, Object value) {
        names.add(name);
        types.add(Descs.of(type));
        data.add(value);
        return name;
    }

    // The properties MASK emits the omitted-property path for (shared by the
    // emitter and the STATIC plan key).
    static boolean hasDeclaredViews(GenWProp prop) {
        return prop.stock() instanceof BeanPropertyWriter bpw
                && bpw.getViews() != null && bpw.getViews().length > 0;
    }

    // A normal class, not a hidden one, so that the hidden writers can name
    // it. It is defined at most once per class loader of Blackbird (a second
    // define of the same name would fail), on first use rather than in a
    // static initializer: a failed attempt (say, a throwable from deep in a
    // recursive resolution) must not leave the class unusable for every
    // later writer, so the next generation tries again.
    private static final class HelpersHolder
    {
        private static volatile Class<?> _defined;

        static void ensureDefined() throws IllegalAccessException {
            if (_defined == null) {
                define();
            }
        }

        private static synchronized void define() throws IllegalAccessException {
            if (_defined == null) {
                byte[] bytes = ClassFileEmitters.emitWriteHelpers();
                CodegenDump.dump(HELPERS_CLASS, bytes);
                try {
                    _defined = MethodHandles.lookup().defineClass(bytes);
                } catch (LinkageError e) {
                    // An earlier attempt may have defined the class and then
                    // failed before recording it: use that definition.
                    _defined = _alreadyDefined(e);
                }
            }
        }

        private static Class<?> _alreadyDefined(LinkageError defineFailure) {
            try {
                return Class.forName(HELPERS_CLASS, false, WriterCodegen.class.getClassLoader());
            } catch (ClassNotFoundException | LinkageError e) {
                defineFailure.addSuppressed(e);
                throw defineFailure;
            }
        }
    }
}
