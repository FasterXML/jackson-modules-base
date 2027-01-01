package tools.jackson.module.blackbird.codegen;

import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.databind.BeanDescription;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.cfg.MapperConfig;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.deser.bean.BeanPropertyMap;
import tools.jackson.databind.introspect.AnnotatedConstructor;
import tools.jackson.databind.ser.bean.BeanSerializerBase;
import tools.jackson.databind.util.NativeImageUtil;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.Construction;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.GenProp;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.ViewStrategy;
import tools.jackson.module.blackbird.codegen.WriterCodegen.GenWProp;
import tools.jackson.module.blackbird.internal.ClassDataBootstrap;
import tools.jackson.module.blackbird.internal.CodecArguments;
import tools.jackson.module.blackbird.internal.GeneratedBuilderBase;
import tools.jackson.module.blackbird.internal.GeneratedReaderBase;
import tools.jackson.module.blackbird.internal.GeneratedWriterBase;
import tools.jackson.module.blackbird.internal.ValueWriter;
import tools.jackson.module.blackbird.internal.WriteHelpers;

/**
 * Where a module in STATIC linkage gets its codecs. A codec is HIDDEN, a
 * hidden class defined at run time that reaches the bean's members through
 * method handles and other values in its class data; or STATIC, an ordinary
 * class in the bean's package that links its members by name and takes its other
 * values from CodecArguments, so that it can be emitted at build time and
 * shipped. STATIC codecs are the classes shipped with the application at run
 * time, or classes emitted and defined on demand at build time and in tests.
 * Not API.
 */
@FunctionalInterface
public interface StaticCodecs
{
    /** The codec of the plan (an instance of its class), or null: the bean stays stock. */
    Object codec(Plan plan) throws ReflectiveOperationException;

    /** Told of each bean before its codec is planned. */
    default void planning(MapperConfig<?> config, BeanDescription.Supplier bean,
            Direction direction) { }

    // What stays stock, and why.

    // The reasons that hold only, or mostly, for STATIC linkage.
    String NO_SETTER = "no accessible setter or field";
    String NO_GETTER = "no accessible getter or field";
    String OTHER_LOADER = "inherited from a class of another class loader";

    /** Told of a failure that left the bean stock. */
    default void failed(Class<?> beanClass, Direction direction, Throwable failure) { }

    /** Told that the stack overflowed: an implementation must need almost no stack. */
    default void stackOverflowed() { }

    /** Told of a bean that gets no codec. */
    default void gated(Class<?> beanClass, Direction direction, String reason) { }

    /** Told of a property of a planned codec that is left to the stock one. */
    default void stockProperty(Class<?> beanClass, Direction direction, String property,
            String reason) { }

    /**
     * Strict mode: a bean that Blackbird supports fails, on each use, when it
     * gets no codec.
     */
    default boolean strict() {
        return CodegenFallbacks.FAIL_ON_ERROR;
    }

    /** The shipped codecs to look in before this source makes a codec for the bean, or null. */
    default StaticCodecs shippedFirst(Class<?> beanClass) {
        return null;
    }

    /** Thrown in strict mode, in place of the use of the stock (de)serializer. */
    final class StrictModeException extends IllegalStateException
    {
        private static final long serialVersionUID = 1L;

        public StrictModeException(String message, Throwable cause) {
            super(message, cause);
        }

        /** The failure of a bean, for the first use and for each later one. */
        public static StrictModeException of(Class<?> beanClass, Direction direction,
                Throwable cause) {
            return new StrictModeException("Blackbird has no " + direction + " codec for "
                    + beanClass.getName() + ", and strict mode does not permit the stock one: "
                    + cause, cause);
        }
    }

    /** False in HIDDEN linkage. */
    default boolean linksStatically() {
        return true;
    }

    /**
     * Whether to plan as if one class loader defined every class outside the
     * platform, as in a packaged application, whatever loaders define them here.
     */
    default boolean oneLoader() {
        return false;
    }

    /** The bean's writer, or null: the bean stays stock. */
    default ValueSerializer<Object> writer(Class<?> beanClass, List<GenWProp> props,
            BeanSerializerBase fallback, ViewStrategy views, boolean includeByDefault,
            boolean nativePolyWrites) throws ReflectiveOperationException {
        return WriterCodegen.provide(this, beanClass, props, fallback, views, includeByDefault,
                nativePolyWrites);
    }

    /** The bean's reader, or null: the bean stays stock. */
    default ValueDeserializer<Object> reader(Class<?> beanClass, List<GenProp> props,
            PropertyNameMatcher matcher, int[] matchArms, BeanDeserializerBase source,
            BeanPropertyMap beanProps, Construction construction, boolean injectables,
            ViewStrategy views, String[] localNames) throws ReflectiveOperationException {
        return ReaderCodegen.provide(this, beanClass, props, matcher, matchArms, source,
                beanProps, construction, injectables, views, localNames);
    }

    /**
     * HIDDEN linkage: codecs generated and defined at run time, for a bean
     * without a shipped one. No code reachable from a PrebakedBlackbirdModule
     * creates one, so that none calls the generators, the emitters or a class
     * definer.
     */
    final class Hidden implements StaticCodecs, java.io.Serializable
    {
        private static final long serialVersionUID = 1L;

        private final boolean _strict;

        private final StaticCodecs _shipped;

        public Hidden() {
            this(false, null);
        }

        /** shipped: a Serializable source whose shippedFirst() decides per bean, or null. */
        public Hidden(boolean strict, StaticCodecs shipped) {
            _strict = strict;
            _shipped = shipped;
        }

        @Override
        public Object codec(Plan plan) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean strict() {
            return _strict || CodegenFallbacks.FAIL_ON_ERROR;
        }

        @Override
        public StaticCodecs shippedFirst(Class<?> beanClass) {
            return (_shipped == null) ? null : _shipped.shippedFirst(beanClass);
        }

        // Generation returns null only for a codec too large to JIT-compile.
        private <T> T checkSize(T codec, Class<?> beanClass, Direction direction) {
            if (codec == null && !strict()) {
                CodegenFallbacks.overSizeLimit(beanClass, direction);
            } else if (codec == null) {
                throw new StrictModeException("The Blackbird " + direction + " codec for "
                        + beanClass.getName() + " is over the size limit, and strict mode does"
                        + " not permit the stock one. Use a smaller type, or a mapper without"
                        + " strict mode.", null);
            }
            return codec;
        }

        @Override
        public boolean linksStatically() {
            return false;
        }

        @Override
        public ValueSerializer<Object> writer(Class<?> beanClass, List<GenWProp> props,
                BeanSerializerBase fallback, ViewStrategy views, boolean includeByDefault,
                boolean nativePolyWrites) throws ReflectiveOperationException {
            return checkSize(WriterCodegen.generate(beanClass, props, fallback, views,
                    includeByDefault, nativePolyWrites), beanClass, Direction.SERIALIZER);
        }

        @Override
        public ValueDeserializer<Object> reader(Class<?> beanClass, List<GenProp> props,
                PropertyNameMatcher matcher, int[] matchArms, BeanDeserializerBase source,
                BeanPropertyMap beanProps, Construction construction, boolean injectables,
                ViewStrategy views, String[] localNames) throws ReflectiveOperationException {
            return checkSize(ReaderCodegen.generate(beanClass, props, matcher, matchArms, source,
                    beanProps, construction, injectables, views, localNames), beanClass,
                    Direction.DESERIALIZER);
        }
    }

    // Generated code names only the JDK's classes, its own, those of the
    // linked members, and these. Descs.of refuses a non-JDK class not listed;
    // members' classes and names given to ClassDesc.of do not pass through it.
    List<Class<?>> NAMED = List.of(tools.jackson.core.JsonGenerator.class,
            tools.jackson.core.JsonParser.class, tools.jackson.core.JsonToken.class,
            tools.jackson.core.SerializableString.class,
            tools.jackson.core.io.SerializedString.class,
            tools.jackson.core.sym.PropertyNameMatcher.class,
            tools.jackson.core.type.WritableTypeId.class,
            tools.jackson.databind.DeserializationContext.class,
            tools.jackson.databind.DeserializationFeature.class,
            tools.jackson.databind.SerializationContext.class,
            tools.jackson.databind.ValueDeserializer.class,
            tools.jackson.databind.ValueSerializer.class,
            tools.jackson.databind.deser.NullValueProvider.class,
            tools.jackson.databind.deser.SettableBeanProperty.class,
            tools.jackson.databind.deser.UnresolvedForwardReference.class,
            tools.jackson.databind.deser.ValueInstantiator.class,
            tools.jackson.databind.deser.bean.BeanDeserializer.class,
            tools.jackson.databind.deser.bean.BeanPropertyMap.class,
            tools.jackson.databind.deser.bean.BuilderBasedDeserializer.class,
            tools.jackson.databind.deser.impl.NullsConstantProvider.class,
            tools.jackson.databind.jsontype.TypeSerializer.class,
            tools.jackson.databind.ser.BeanPropertyWriter.class,
            tools.jackson.databind.ser.PropertyWriter.class,
            tools.jackson.databind.ser.bean.BeanSerializerBase.class,
            CodecArguments.class, ClassDataBootstrap.class, GeneratedBuilderBase.class,
            GeneratedReaderBase.class, GeneratedWriterBase.class, ValueWriter.class,
            WriteHelpers.class);

    /**
     * A codec as Blackbird plans it: the key covers everything the class
     * bytes depend on, and the class name carries the bean name and a digest
     * of the key. emitted: the emitter's input, a ReaderCodegen.Plan or a
     * WriterCodegen.Plan. linked: the classes the codec links (NAMED, the bean,
     * and the declaring classes and descriptor types of its members).
     */
    record Plan(Class<?> beanClass, Direction direction, String key, String className,
            Object emitted, CodecArguments args, Class<?> base,
            Collection<Class<?>> linked)
    {
        /**
         * A new codec of the given class, or null when it does not extend the
         * expected base or its class loader resolves a linked class to
         * another class than the plan's (its accesses would then fail, or
         * reach another class, after the bean's processing started). In a
         * native image every class has one definition.
         */
        public Object instantiate(Class<?> codecClass) throws ReflectiveOperationException {
            if (!base.isAssignableFrom(codecClass)) {
                return null;
            }
            if (!NativeImageUtil.isInNativeImage()) {
                for (Class<?> c : linked) {
                    while (c.isArray()) {
                        c = c.getComponentType();
                    }
                    if (!c.isPrimitive()
                            && Class.forName(c.getName(), false, codecClass.getClassLoader()) != c) {
                        String type = c.getName();
                        CodegenDebug.log(() -> direction + " prebaked codec of "
                                + beanClass.getName() + " not found: its class loader resolves "
                                + type + " to another class");
                        return null;
                    }
                }
            }
            try {
                // Called from databind: on the module path, the bean's package
                // is open to it, and need not be to Blackbird.
                AnnotatedConstructor constructor = new AnnotatedConstructor(null,
                        codecClass.getConstructor(CodecArguments.class), null, null);
                constructor.fixAccess(true);
                return constructor.call1(args);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof VirtualMachineError vme) {
                    throw vme; // as if the constructor were called directly
                }
                throw e;
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e); // call1 declares it
            }
        }
    }

    // The classes an access to the member links: its owner and every type its
    // descriptor names (loader-constrained even where a value is only passed on).
    static void addLinked(Collection<Class<?>> linked, Member member) {
        linked.add(member.getDeclaringClass());
        if (member instanceof Executable e) {
            Collections.addAll(linked, e.getParameterTypes());
        }
        if (member instanceof Method m) {
            linked.add(m.getReturnType());
        } else if (member instanceof Field f) {
            linked.add(f.getType());
        }
    }
}
