package tools.jackson.module.blackbird.codegen;

import java.lang.constant.ClassDesc;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

import tools.jackson.core.SerializableString;
import tools.jackson.core.io.SerializedString;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.ser.BeanPropertyWriter;
import tools.jackson.databind.ser.PropertyWriter;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.ViewStrategy;
import tools.jackson.module.blackbird.codegen.StaticLinkage.Link;
import tools.jackson.module.blackbird.internal.CodecArguments;
import tools.jackson.module.blackbird.internal.GeneratedWriterBase;
import tools.jackson.module.blackbird.internal.ValueWriter;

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
    /** See {@link ReaderCodegen.Kind}. */
    public enum WKind { STRING, INT, LONG, DOUBLE, BOOLEAN, CHILD, VALUE, STOCK }

    // handle loads the property value from the bean, erased to (Object)eV
    // (a getter call or a field read); null for STOCK. link: STATIC linkage's
    // access, in place of handle. child: the serializer of a CHILD or VALUE,
    // or null when stock finds it by the value's class. skipNull: a null value
    // writes nothing. reason: why the kind is STOCK; for a report only.
    public record GenWProp(WKind kind, PropertyWriter stock,
            SerializableString name, ValueSerializer<Object> child, MethodHandle handle,
            Link link, boolean skipNull, String reason)
    {
        // CHILD or VALUE
        boolean callsSerializer() {
            return kind == WKind.CHILD || kind == WKind.VALUE;
        }
    }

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
            StaticLinkage.Form staticForm)
    {
        // Of CodecArguments. Only a smaller form has a STOCK arm without a reason.
        String layoutAccessor() {
            return props.stream().anyMatch(p -> p.kind() == WKind.STOCK && p.reason() == null)
                    ? "layoutWithStockValues" : "layout";
        }

        // As ReaderCodegen.Plan.forms()
        List<Plan> forms() {
            if (props.stream().noneMatch(p -> p.kind() == WKind.VALUE)) {
                return List.of(this);
            }
            List<GenWProp> arms = new ArrayList<>(props);
            arms.replaceAll(p -> (p.kind() != WKind.VALUE) ? p
                    : new GenWProp(WKind.STOCK, p.stock(), null, null, null, null, false, null));
            return List.of(this, new Plan(className, arms, stockName, nameName, childName, selfName,
                    handleName, views, includeByDefault, nativePolyWrites, staticForm));
        }
    }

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
        for (int i = 0; i < props.size(); i++) {
            GenWProp p = props.get(i);
            String base = p.stock().getName();
            stockName[i] = ReaderCodegen.dataName(classData, base + "Writer");
            classData.put(stockName[i], p.stock());
            if (p.name() != null) {
                nameName[i] = ReaderCodegen.dataName(classData, base + "Name");
                classData.put(nameName[i], p.name());
            }
            if (p.child() != null) {
                childName[i] = ReaderCodegen.dataName(classData, base + "Codec");
                classData.put(childName[i], p.child());
            }
            if (p.callsSerializer()) {
                selfName[i] = ReaderCodegen.dataName(classData, base + "Value");
                classData.put(selfName[i], new ValueWriter((BeanPropertyWriter) p.stock()));
            }
            if (p.handle() != null) {
                handleName[i] = ReaderCodegen.dataName(classData, base + "Get");
                classData.put(handleName[i], p.handle());
            }
        }

        MethodHandles.Lookup definer = MethodHandles.lookup();
        // A hidden class must be named in its define context's package.
        String className = definer.lookupClass().getPackageName()
                + ".BBWriter_" + ReaderCodegen.codecName(beanClass);
        ClassFileEmitters.Emitted<Plan> emitted = ClassFileEmitters.emit(new Plan(className,
                props, stockName, nameName, childName, selfName, handleName, views,
                includeByDefault, nativePolyWrites, null));
        if (emitted == null) {
            CodegenDebug.log("writer gate: a generated method is over "
                    + ClassFileEmitters.MAX_METHOD_BYTES + " bytes");
            return null;
        }
        byte[] bytes = emitted.bytes();
        StringJoiner layout = new StringJoiner(",");
        for (GenWProp p : emitted.plan().props()) {
            layout.add(p.stock().getName() + "=" + p.kind());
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
        Map<String, String> names = new LinkedHashMap<>();
        StringJoiner layout = new StringJoiner(",");
        StringBuilder arms = new StringBuilder();
        for (int i = 0; i < n; i++) {
            GenWProp p = props.get(i);
            layout.add(p.stock().getName() + "=" + p.kind());
            stockName[i] = field(fieldNames, fieldTypes, data, "w" + i, PropertyWriter.class,
                    p.stock());
            if (p.name() instanceof SerializedString name
                    && name.getClass() == SerializedString.class) {
                // A constant of the class, as the JIT compiler folds what it
                // reads through one: the encoded name and its length.
                nameName[i] = "n" + i;
                names.put(nameName[i], name.getValue());
            } else if (p.name() != null) {
                nameName[i] = field(fieldNames, fieldTypes, data, "n" + i,
                        SerializableString.class, p.name());
            }
            if (p.child() != null) {
                childName[i] = field(fieldNames, fieldTypes, data, "c" + i,
                        ValueSerializer.class, p.child());
            }
            if (p.callsSerializer()) {
                selfName[i] = field(fieldNames, fieldTypes, data, "v" + i, ValueWriter.class,
                        new ValueWriter((BeanPropertyWriter) p.stock()));
            }
            if (p.reason() != null) {
                codecs.stockProperty(beanClass, Direction.SERIALIZER, p.stock().getName(),
                        p.reason());
            }
            arms.append('|').append(i).append(':').append(p.kind())
                    .append(p.skipNull() ? ":skipNull" : "");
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
                List.copyOf(fieldTypes), Map.copyOf(links), Set.copyOf(viewed),
                Collections.unmodifiableMap(names));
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
}
