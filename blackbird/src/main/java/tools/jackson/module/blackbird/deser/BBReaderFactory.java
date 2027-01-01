package tools.jackson.module.blackbird.deser;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.core.sym.PropertyNameMatcher;
import tools.jackson.core.util.Named;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.PropertyName;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.CreatorProperty;
import tools.jackson.databind.deser.SettableAnyProperty;
import tools.jackson.databind.deser.SettableBeanProperty;
import tools.jackson.databind.deser.bean.BeanDeserializerBase;
import tools.jackson.databind.deser.bean.BeanPropertyMap;
import tools.jackson.databind.deser.bean.PropertyBasedCreator;
import tools.jackson.databind.deser.impl.MethodProperty;
import tools.jackson.databind.deser.jdk.NumberDeserializers;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.deser.std.StdValueInstantiator;
import tools.jackson.databind.introspect.AnnotatedConstructor;
import tools.jackson.databind.introspect.AnnotatedField;
import tools.jackson.databind.introspect.AnnotatedMethod;
import tools.jackson.databind.introspect.AnnotatedWithParams;
import tools.jackson.module.blackbird.PrebakedCodecs.Direction;
import tools.jackson.module.blackbird.codegen.StaticCodecs;
import tools.jackson.module.blackbird.codegen.CodegenDebug;
import tools.jackson.module.blackbird.codegen.CodegenFallbacks;
import tools.jackson.module.blackbird.codegen.MemberHandles;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.Construction;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.GenProp;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.Kind;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.Mode;
import tools.jackson.module.blackbird.codegen.ReaderCodegen.ViewStrategy;
import tools.jackson.module.blackbird.codegen.StaticLinkage;
import tools.jackson.module.blackbird.codegen.StaticLinkage.Link;
import tools.jackson.module.blackbird.internal.GeneratedBuilderBase;
import tools.jackson.module.blackbird.internal.GeneratedReaderBase;
import tools.jackson.module.blackbird.internal.IndexMasks;

/**
 * Builds a generated codec from a resolved stock bean deserializer, or returns
 * null when the bean does not qualify. The codec handles a bean only when
 * every feature of the bean has a generated path that matches stock; anything
 * else keeps the stock deserializer (a gate) or the stock property inside the
 * codec (a STOCK arm). Every decision stock databind has already made - which
 * names are ignored or included, how names match (aliases, case
 * insensitivity), which creator builds the bean - is read from the resolved
 * stock deserializer, not computed again. In a codec generated at run time,
 * member access goes through {@link MemberHandles}; what it cannot reach
 * demotes to stock.
 * A STATIC codec links what {@link StaticLinkage} accepts: another member is a
 * STOCK arm, and a bean or builder it cannot construct gets no codec, except
 * through a default creator, which the stock instantiator calls.
 */
final class BBReaderFactory
{
    // Exact classes, per kind: a subclass may read differently, and the
    // deserializer of another kind (registered for the type, say) reads the
    // value its own way, or fails, and its value may not fit the property.
    private static final Map<Kind, Class<?>> STOCK_SCALAR_DESERS = Map.of(
            Kind.STRING, StringDeserializer.class,
            Kind.INT, NumberDeserializers.IntegerDeserializer.class,
            Kind.LONG, NumberDeserializers.LongDeserializer.class,
            Kind.DOUBLE, NumberDeserializers.DoubleDeserializer.class,
            Kind.BOOLEAN, NumberDeserializers.BooleanDeserializer.class);

    private BBReaderFactory() {}

    /**
     * The resolved stock state a codec is generated from, read by the
     * placeholder (a stock deserializer subclass) from its own fields.
     * buildMethod is non-null exactly for builder-based beans.
     * asArray: the bean's own shape is ARRAY.
     */
    record Source(BeanDeserializerBase deser, SettableAnyProperty anySetter,
            boolean injectables, BeanPropertyMap beanProperties, PropertyBasedCreator creator,
            boolean nonStandardCreation, boolean hasDelegateCreator, boolean hasExternalTypeId,
            boolean hasUnwrapped, boolean asArray, AnnotatedMethod buildMethod) {}

    static ValueDeserializer<Object> tryGenerate(Source stock, DeserializationContext ctxt,
            boolean declaresViews, StaticCodecs staticCodecs) {
        BeanDeserializerBase delegate = stock.deser();
        // Asked before the stack can run out.
        boolean strict = staticCodecs.strict();
        ValueDeserializer<Object> codec;
        try {
            codec = shipped(stock, delegate, ctxt, declaresViews, staticCodecs);
            if (codec == null) {
                codec = generate(stock, ctxt, declaresViews, staticCodecs);
            }
        } catch (StackOverflowError e) {
            // Generation ran out of stack deep in a recursive resolution: the
            // stock path, which needs no generation, can still complete the
            // call. Nothing more (not even logging) runs on the nearly
            // exhausted stack.
            staticCodecs.stackOverflowed();
            if (strict) {
                throw e;
            }
            return null;
        } catch (VirtualMachineError | StaticCodecs.StrictModeException e) {
            // Out of memory or a broken JVM, not a generator bug: never demote.
            throw e;
        } catch (Throwable t) {
            if (CodegenDebug.ENABLED) {
                CodegenDebug.log(() -> "reader tryGenerate " + delegate.handledType().getName() + " threw:");
                t.printStackTrace();
            }
            staticCodecs.failed(delegate.handledType(), Direction.DESERIALIZER, t);
            CodegenFallbacks.generationFailure(delegate.handledType(), t);
            if (strict) {
                throw StaticCodecs.StrictModeException.of(delegate.handledType(),
                        Direction.DESERIALIZER, t);
            }
            return null;
        }
        // Outside the try: tracing must not turn into a demotion of a codec
        // that generated fine.
        ValueDeserializer<Object> result = codec;
        CodegenDebug.log(() -> "reader tryGenerate " + delegate.handledType().getName()
                + " -> " + (result == null ? "null (gated)" : result.getClass().getName()));
        return result;
    }

    // The bean's shipped codec, or null: one is made at run time.
    private static ValueDeserializer<Object> shipped(Source stock,
            BeanDeserializerBase delegate, DeserializationContext ctxt, boolean declaresViews,
            StaticCodecs staticCodecs) {
        try {
            StaticCodecs shipped = staticCodecs.shippedFirst(delegate.handledType());
            return (shipped == null) ? null : generate(stock, ctxt, declaresViews, shipped);
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            CodegenFallbacks.generationFailure(delegate.handledType(), t);
            return null;
        }
    }

    private static ValueDeserializer<Object> gate(StaticCodecs staticCodecs, Class<?> beanClass,
            String reason) {
        CodegenDebug.log(() -> "reader gate: " + reason);
        staticCodecs.gated(beanClass, Direction.DESERIALIZER, reason);
        return null;
    }

    private static ValueDeserializer<Object> generate(Source stock, DeserializationContext ctxt,
            boolean declaresViews, StaticCodecs staticCodecs)
            throws ReflectiveOperationException {
        BeanDeserializerBase delegate = stock.deser();
        // Deliberately no delegate.hasViews() gate: 3.x disables
        // DEFAULT_VIEW_INCLUSION by default, which marks every bean as needing
        // view processing; the generated codec instead checks
        // ctxt.getActiveView() per call and delegates when a view is active.
        // Stock contextualizes an array-shaped bean to its as-array
        // deserializer, which reads with its own loop and calls back into
        // the placeholder only on stock paths (unwrapping, copies, the
        // builder update overload), never into a codec.
        if (stock.asArray()) {
            return gate(staticCodecs, delegate.handledType(), "array shape");
        }
        if (delegate.getObjectIdReader(ctxt) != null) {
            return gate(staticCodecs, delegate.handledType(), "object id");
        }
        Class<?> beanClass = delegate.handledType();
        if (staticCodecs.linksStatically() && StaticLinkage.ofPlatform(beanClass)) {
            return gate(staticCodecs, delegate.handledType(), "class of the JDK");
        }
        if (Modifier.isAbstract(beanClass.getModifiers())) {
            return gate(staticCodecs, delegate.handledType(), "abstract");
        }
        if (stock.buildMethod() != null) {
            return generateBuilder(delegate, ctxt, beanClass, stock, declaresViews, staticCodecs);
        }
        // Stock builds the bean with the default creator and runs the
        // property loop only without "non-standard creation": a delegating
        // or property-based creator (also beside a default constructor), an
        // external type id, or unwrapped properties all take other stock
        // paths.
        if (beanClass.isRecord() || stock.nonStandardCreation()) {
            return generateCreator(delegate, ctxt, beanClass, stock, declaresViews, staticCodecs);
        }
        // A constant constructor handle is only equivalent when the
        // instantiator is the stock one and its default creator IS the
        // no-arg constructor (its failure handling is mirrored for exactly
        // that instantiator). Everything else that still reports
        // canCreateUsingDefault - a no-arg @JsonCreator factory, a custom
        // instantiator, a constructor the lookup cannot unreflect - constructs
        // through the instantiator held in class data instead.
        Construction construction = Construction.instantiator(delegate.getValueInstantiator());
        if (delegate.getValueInstantiator().getClass() == StdValueInstantiator.class
                && delegate.getValueInstantiator().getDefaultCreator()
                        instanceof AnnotatedConstructor ac) {
            if (staticCodecs.linksStatically()) {
                // STATIC: new + invokespecial, when linkable.
                Link ctor = StaticLinkage.constructor(ac.getAnnotated(), beanClass,
                        staticCodecs.oneLoader());
                if (ctor != null) {
                    construction = new Construction(Mode.CONSTRUCTOR, null, null, ctor);
                } else {
                    CodegenDebug.log("reader demote: ctor not linkable, instantiator mode");
                }
            } else {
                try {
                    construction = Construction.constructor(
                            MemberHandles.defaultConstructor(ac.getAnnotated()));
                } catch (IllegalAccessException e) {
                    CodegenDebug.log("reader demote: ctor access, instantiator mode");
                }
            }
        }
        return generateWithStockMatcher(delegate, ctxt, beanClass, stock, construction,
                declaresViews, null, staticCodecs);
    }

    // Builder-based beans: the stock ValueInstantiator creates the builder,
    // properties apply through normalized (Object, eV)Object setter handles,
    // and the build method - a constant (Object)Object handle - produces the
    // value.
    private static ValueDeserializer<Object> generateBuilder(BeanDeserializerBase delegate,
            DeserializationContext ctxt, Class<?> builderClass, Source stock,
            boolean declaresViews, StaticCodecs staticCodecs)
            throws ReflectiveOperationException {
        if (stock.nonStandardCreation()) {
            return gate(staticCodecs, builderClass, "builder with non-standard creation");
        }
        Method build = stock.buildMethod().getAnnotated();
        if (build == null) {
            return gate(staticCodecs, builderClass, "builder without build method");
        }
        // At run time the builder class itself may be private: the codec never
        // names it (the instantiator creates it, and the handles are erased).
        // A STATIC codec links the build method (see StaticLinkage).
        if (build.getParameterCount() != 0) {
            return gate(staticCodecs, builderClass, "builder shape");
        }
        if (staticCodecs.linksStatically()) {
            // STATIC: a direct call, or HIDDEN's gate on an access failure.
            // databind builds no builder for a primitive value type (no boxing).
            Link buildLink = StaticLinkage.getter(build, builderClass, staticCodecs.oneLoader());
            if (buildLink == null || build.getReturnType().isPrimitive()) {
                return gate(staticCodecs, builderClass, "build method access");
            }
            if (!StaticLinkage.sharesTypes(buildLink, builderClass, staticCodecs.oneLoader())) {
                buildLink = null; // the codec calls the stock finishBuild
            }
            return generateWithStockMatcher(delegate, ctxt, builderClass, stock,
                    new Construction(Mode.BUILDER, null, delegate.getValueInstantiator(),
                            buildLink), declaresViews, builderClass, staticCodecs);
        }
        MethodHandle buildMH;
        try {
            buildMH = MemberHandles.unary(build);
        } catch (IllegalAccessException e) {
            return gate(staticCodecs, builderClass, "build method access");
        }
        return generateWithStockMatcher(delegate, ctxt, builderClass, stock,
                Construction.builder(delegate.getValueInstantiator(), buildMH), declaresViews,
                builderClass, staticCodecs);
    }

    // POJO and builder codecs reuse the stock name matcher: the bean
    // property map's matcher, with aliases after the primary names and the
    // stock case-insensitivity. Initialized here, during resolve; the
    // placeholders then skip stock createContextual's rebuild of it (see
    // BBReaderPlaceholder.initNameMatcher).
    private static ValueDeserializer<Object> generateWithStockMatcher(
            BeanDeserializerBase delegate, DeserializationContext ctxt, Class<?> beanClass,
            Source stock, Construction construction,
            boolean declaresViews, Class<?> builderClass, StaticCodecs staticCodecs)
            throws ReflectiveOperationException {
        BeanPropertyMap beanProps = stock.beanProperties();
        beanProps.initMatcher(ctxt.tokenStreamFactory());
        SettableBeanProperty[] byIndex = beanProps.getNameMatcherProperties();
        int primaries = beanProps.size();
        if (primaries == 0) {
            return gate(staticCodecs, beanClass, "no props");
        }
        List<GenProp> props = new ArrayList<>(primaries);
        for (int i = 0; i < primaries; i++) {
            SettableBeanProperty prop = byIndex[i];
            if (prop.getMetadata().getMergeInfo() != null) {
                return gate(staticCodecs, beanClass, "merge prop " + prop.getName());
            }
            props.add(staticCodecs.linksStatically() ? classifyStatic(prop, beanClass, builderClass,
                            staticCodecs.oneLoader())
                    : builderClass == null ? classify(prop)
                    : classifyBuilder(prop, builderClass));
        }
        int[] matchArms = matchArms(byIndex, primaries);
        if (matchArms == null) {
            return gate(staticCodecs, beanClass, "matcher layout");
        }
        return staticCodecs.reader(beanClass, props, beanProps.getNameMatcher(), matchArms,
                delegate, beanProps, construction, stock.injectables(),
                viewStrategy(ctxt, delegate, props, declaresViews), null);
    }

    // The stock matcher has one index per primary name (the arms, in order),
    // then alias entries that each hold their primary property; returns the
    // arm per matcher index.
    private static int[] matchArms(SettableBeanProperty[] byIndex, int primaries) {
        Map<SettableBeanProperty, Integer> arm = new IdentityHashMap<>();
        int[] out = new int[byIndex.length];
        for (int i = 0; i < byIndex.length; i++) {
            Integer a = (i < primaries) ? Integer.valueOf(i) : arm.get(byIndex[i]);
            if (a == null) {
                return null;
            }
            arm.putIfAbsent(byIndex[i], a);
            out[i] = a;
        }
        return out;
    }

    // With DEFAULT_VIEW_INCLUSION on, unannotated properties have no views,
    // so the resolved hasViews() (which also sees views assigned in code, by
    // updateBuilder or a property definition) tells exactly whether views
    // can affect the bean; without any, no per-arm view code is emitted
    // (NONE). With inclusion off, disabled inclusion forces the empty set
    // onto every unannotated property, so hasViews() cannot tell a declared
    // view apart; beans that declare no @JsonView (read from the property
    // definitions at modify time) have every property hidden under an active
    // view, so the degenerate view-active call DELEGATEs to stock and the
    // no-view hot path stays free of mask tests. Otherwise MASK (the fast
    // path under views) up to 64 properties, DELEGATE beyond. Mask
    // visibility is read per property from SettableBeanProperty.visibleInView,
    // so semantics stay exactly stock.
    private static ViewStrategy viewStrategy(DeserializationContext ctxt,
            BeanDeserializerBase delegate, List<GenProp> props, boolean declaresViews) {
        if (ctxt.isEnabled(MapperFeature.DEFAULT_VIEW_INCLUSION)) {
            if (!delegate.hasViews()) {
                return ViewStrategy.NONE;
            }
        } else if (!declaresViews) {
            return ViewStrategy.DELEGATE;
        }
        return IndexMasks.fits(props.size()) ? ViewStrategy.MASK : ViewStrategy.DELEGATE;
    }

    // The arguments of a property-based creator (the canonical constructor of a
    // record, or another constructor or static factory method) collect in typed
    // locals. Every property must be a plain CreatorProperty whose type fits its
    // parameter.
    private static ValueDeserializer<Object> generateCreator(BeanDeserializerBase delegate,
            DeserializationContext ctxt, Class<?> beanClass, Source stock,
            boolean declaresViews, StaticCodecs staticCodecs)
            throws ReflectiveOperationException {
        PropertyBasedCreator creator = stock.creator();
        // Stock prefers a delegating creator to the property-based one, and
        // external type ids, unwrapped properties, any-setters (also as a
        // creator parameter) and injectables take paths the typed-locals loop
        // does not model.
        if (creator == null || stock.hasDelegateCreator() || stock.hasExternalTypeId()
                || stock.hasUnwrapped() || stock.anySetter() != null
                || stock.injectables()) {
            return gate(staticCodecs, beanClass, "non-standard creation (delegating creator,"
                    + " external type id, unwrapped, any-setter or injection)");
        }
        // The generated code calls the creator itself and mirrors the failure
        // handling of the stock instantiator; a custom one must construct.
        AnnotatedWithParams member = delegate.getValueInstantiator().getWithArgsCreator();
        if (delegate.getValueInstantiator().getClass() != StdValueInstantiator.class
                || !(member instanceof AnnotatedConstructor || member instanceof AnnotatedMethod)) {
            return gate(staticCodecs, beanClass, "custom value instantiator");
        }
        Executable executable = (Executable) member.getAnnotated();
        Class<?>[] paramTypes = executable.getParameterTypes();
        // The mask of seen arguments in the generated code is one long.
        if (!IndexMasks.fits(paramTypes.length) || paramTypes.length == 0) {
            return gate(staticCodecs, beanClass, "creator size");
        }
        SettableBeanProperty[] creatorProps = creator.allPropertiesInOrder();
        if (creatorProps.length != paramTypes.length) {
            return gate(staticCodecs, beanClass, "creator arity");
        }
        // Stock reads names through the creator, then through the bean
        // properties, whose values it stores after the creation: a bean with
        // such a property, or such a name, keeps the stock path. A record
        // ignores the names of its components that only the properties have.
        for (SettableBeanProperty prop : stock.beanProperties()) {
            if (!(prop instanceof CreatorProperty)
                    || (!beanClass.isRecord() && !creatorFindsNames(ctxt, creator, prop))) {
                return gate(staticCodecs, beanClass,
                        "creator beside the property " + prop.getName());
            }
        }
        for (int i = 0; i < paramTypes.length; i++) {
            SettableBeanProperty prop = creatorProps[i];
            // Wrapper classes (managed references among them) do work at
            // construction that the typed-locals loop does not. A type-variable
            // parameter erases to its bound; the resolved type need only fit it.
            if (prop == null || prop.getClass() != CreatorProperty.class
                    || prop.getCreatorIndex() != i
                    || prop.getMetadata().getMergeInfo() != null
                    || prop.getInjectionDefinition() != null
                    || !paramTypes[i].isAssignableFrom(prop.getType().getRawClass())) {
                return gate(staticCodecs, beanClass, "creator parameter " + i);
            }
        }
        Construction construction;
        if (staticCodecs.linksStatically()) {
            // STATIC: a direct call, or HIDDEN's gate on an access failure.
            Link link = (executable instanceof Constructor<?> ctor)
                    ? StaticLinkage.constructor(ctor, beanClass, staticCodecs.oneLoader())
                    : StaticLinkage.factory((Method) executable, beanClass,
                            staticCodecs.oneLoader());
            if (link == null) {
                return gate(staticCodecs, beanClass, "creator access");
            }
            construction = new Construction(Mode.CREATOR, null, null, link);
        } else {
            try {
                construction = Construction.creator(MemberHandles.creator(executable));
            } catch (IllegalAccessException e) {
                // The lookup cannot reach the creator, so databind could not
                // open it either: demote, stock fails the same way at first use.
                return gate(staticCodecs, beanClass, "creator access");
            }
        }
        List<GenProp> props = new ArrayList<>(paramTypes.length);
        String[] localNames = localNames(beanClass, executable, paramTypes);
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> paramType = paramTypes[i];
            SettableBeanProperty prop = creatorProps[i];
            ValueDeserializer<?> valueDeser = prop.getValueDeserializer();
            Kind kind;
            ValueDeserializer<?> child = null;
            String reason = null;
            if (prop.getValueTypeDeserializer() != null) {
                kind = Kind.STOCK;
                reason = POLYMORPHIC;
            } else if (staticCodecs.linksStatically()
                    ? valueDeser instanceof BeanDeserializerBase && !paramType.isPrimitive()
                    : isCodec(valueDeser)) {
                kind = Kind.CHILD;
                child = valueDeser;
            } else {
                // The resolved type: a type variable resolved to String reads
                // through the String arm into the parameter's erased local.
                kind = scalarKind(prop.getType().getRawClass());
                if (kind == null || valueDeser == null
                        || valueDeser.getClass() != STOCK_SCALAR_DESERS.get(kind)
                        || (staticCodecs.linksStatically() && !deserializerFits(valueDeser,
                                prop.getType().getRawClass()))) {
                    kind = callsDeserializer(valueDeser, prop.getType().getRawClass())
                            && !paramType.isPrimitive() ? Kind.VALUE : Kind.STOCK;
                    child = (kind == Kind.VALUE) ? valueDeser : null;
                    reason = (kind == Kind.STOCK) ? noArm(paramType, valueDeser) : null;
                }
            }
            props.add(new GenProp(prop.getName(), kind, prop, paramType, child, null, null,
                    prop.isRequired(), reason));
        }
        // The stock fallback paths of the codec read non-creator names
        // through the bean property matcher, which createContextual would
        // initialize next.
        BeanPropertyMap beanProps = stock.beanProperties();
        beanProps.initMatcher(ctxt.tokenStreamFactory());
        CreatorNames names = creatorNames(ctxt, creator, beanProps, props);
        return staticCodecs.reader(beanClass, props, names.matcher(), names.matchArms(),
                delegate, beanProps, construction, false,
                viewStrategy(ctxt, delegate, props, declaresViews), localNames);
    }

    // For debuggers. A record's canonical constructor is the creator with the
    // types of the components: no other has the same signature.
    private static String[] localNames(Class<?> beanClass, Executable creator,
            Class<?>[] paramTypes) {
        String[] names = new String[paramTypes.length];
        RecordComponent[] comps = (creator instanceof Constructor<?>)
                ? beanClass.getRecordComponents() : null;
        boolean canonical = comps != null && Arrays.equals(paramTypes,
                Arrays.stream(comps).map(RecordComponent::getType).toArray(Class<?>[]::new));
        for (int i = 0; i < names.length; i++) {
            names[i] = canonical ? comps[i].getName() : "arg" + i;
        }
        return names;
    }

    private static boolean creatorFindsNames(DeserializationContext ctxt,
            PropertyBasedCreator creator, SettableBeanProperty prop) {
        return creator.findCreatorProperty(prop.getName()) != null
                && prop.findAliases(ctxt.getConfig()).stream()
                        .allMatch(a -> creator.findCreatorProperty(a.getSimpleName()) != null);
    }

    private record CreatorNames(PropertyNameMatcher matcher, int[] matchArms) {}

    // Stock reads the names through PropertyBasedCreator
    // .findCreatorProperty: a map of primary names and aliases (lower-cased
    // with the locale of the names when case-insensitive) without the names to ignore.
    // The matcher here holds exactly the names that map finds for each
    // parameter. A parameter whose name it does not find (an ignored one)
    // gets no name: the document's value takes the unknown path, as in
    // stock, and the parameter keeps the stock absent value.
    private static CreatorNames creatorNames(DeserializationContext ctxt,
            PropertyBasedCreator creator, BeanPropertyMap beanProps, List<GenProp> props) {
        List<Named> names = new ArrayList<>();
        List<Integer> arms = new ArrayList<>();
        for (int i = 0; i < props.size(); i++) {
            SettableBeanProperty prop = props.get(i).stock();
            if (creator.findCreatorProperty(prop.getName()) == prop) {
                names.add(Named.fromString(prop.getName()));
                arms.add(i);
            }
        }
        for (int i = 0; i < props.size(); i++) {
            SettableBeanProperty prop = props.get(i).stock();
            for (PropertyName alias : prop.findAliases(ctxt.getConfig())) {
                String name = alias.getSimpleName();
                if (creator.findCreatorProperty(name) == prop) {
                    names.add(Named.fromString(name));
                    arms.add(i);
                }
            }
        }
        // false: the matcher interns the names itself.
        PropertyNameMatcher matcher = beanProps.isCaseInsensitive()
                ? ctxt.tokenStreamFactory().constructCINameMatcher(names, false,
                        beanProps.getLocale())
                : ctxt.tokenStreamFactory().constructNameMatcher(names, false);
        int[] matchArms = new int[arms.size()];
        for (int k = 0; k < matchArms.length; k++) {
            matchArms[k] = arms.get(k);
        }
        return new CreatorNames(matcher, matchArms);
    }

    // Generated stores are only equivalent for the plain stock property
    // class (MethodProperty, which backs setters and fields alike):
    // subclasses and wrappers (managed and back references, object id
    // references, setterless and merging properties, user wrappers from
    // updateBuilder) do their work in deserializeAndSet, so they keep it.
    // A value type deserializer (polymorphic values, default typing) is
    // applied only by the stock property.
    private static GenProp classify(SettableBeanProperty prop) {
        String unsupported = unsupported(prop);
        if (unsupported != null) {
            return stock(prop, unsupported);
        }
        Class<?> raw = prop.getType().getRawClass();
        MethodHandle handle = storeHandle(prop, raw);
        if (handle == null) {
            return stock(prop, NO_ACCESS);
        }
        return withValueKind(prop, raw, handle);
    }

    // Builder setters must return void or the builder class exactly (the
    // normalized handle keeps the fluent return as the new builder, which
    // is what stock deserializeSetAndReturn does with a non-null result).
    private static GenProp classifyBuilder(SettableBeanProperty prop, Class<?> builderClass) {
        String unsupported = unsupported(prop);
        if (unsupported != null) {
            return stock(prop, unsupported);
        }
        Class<?> raw = prop.getType().getRawClass();
        Method setter = setterOf(prop, raw);
        if (setter == null
                || (setter.getReturnType() != void.class
                        && setter.getReturnType() != builderClass)) {
            return stock(prop, NOT_FLUENT);
        }
        MethodHandle handle;
        try {
            handle = MemberHandles.builderSetter(setter, raw);
        } catch (IllegalAccessException | RuntimeException e) {
            return stock(prop, NO_ACCESS);
        }
        return withValueKind(prop, raw, handle);
    }

    // classify and classifyBuilder (builderClass not null) for STATIC linkage:
    // the store must be linkable (StaticLinkage) instead of unreflectable. As
    // in HIDDEN, an unusable setter does not fall back to the field.
    private static GenProp classifyStatic(SettableBeanProperty prop, Class<?> beanClass,
            Class<?> builderClass, boolean oneLoader) {
        String unsupported = unsupported(prop);
        if (unsupported != null) {
            return stock(prop, unsupported);
        }
        Class<?> raw = prop.getType().getRawClass();
        Method setter = setterOf(prop, raw);
        Field field = (setter == null && builderClass == null) ? fieldOf(prop, raw) : null;
        if (setter == null && (field == null || Modifier.isFinal(field.getModifiers()))) {
            return stock(prop, NO_STORE);
        }
        Link link = (setter != null) ? StaticLinkage.setter(setter, beanClass, oneLoader)
                : (field != null) ? StaticLinkage.fieldPut(field, beanClass, oneLoader) : null;
        if (link == null) {
            return stock(prop, NO_ACCESS);
        }
        if (!StaticLinkage.sharesTypes(link, beanClass, oneLoader)) {
            return stock(prop, StaticCodecs.OTHER_LOADER);
        }
        if (builderClass != null && setter.getReturnType() != void.class
                && setter.getReturnType() != builderClass) {
            return stock(prop, NOT_FLUENT);
        }
        return withValueKind(prop, raw, null, link);
    }

    private static GenProp withValueKind(SettableBeanProperty prop, Class<?> raw,
            MethodHandle handle) {
        return withValueKind(prop, raw, handle, null);
    }

    private static GenProp withValueKind(SettableBeanProperty prop, Class<?> raw,
            MethodHandle handle, Link link) {
        ValueDeserializer<?> valueDeser = prop.getValueDeserializer();
        // STATIC (a link is carried): any bean deserializer, not only a codec,
        // as whether the child's codec exists yet depends on resolution order
        // and the class must not; the arm calls the property's deserializer.
        if ((link != null) ? valueDeser instanceof BeanDeserializerBase && callsDeserializer(valueDeser, raw)
                : isCodec(valueDeser)) {
            return new GenProp(prop.getName(), Kind.CHILD, prop, raw, valueDeser, handle, link);
        }
        Kind kind = scalarKind(raw);
        if (kind == null || valueDeser == null
                || valueDeser.getClass() != STOCK_SCALAR_DESERS.get(kind)
                || (link != null && !deserializerFits(valueDeser, raw))) {
            return !callsDeserializer(valueDeser, raw) ? stock(prop, noArm(raw, valueDeser))
                    : new GenProp(prop.getName(), Kind.VALUE, prop, raw, valueDeser, handle, link);
        }
        return new GenProp(prop.getName(), kind, prop, raw, null, handle, link);
    }

    // The property's store as an erased (Object, eV)void handle: a setter
    // call or a field put, whichever backs the property. Final fields stay on
    // the stock path so their (stock-defined) behavior is preserved exactly;
    // an access failure demotes the property to the stock path.
    private static MethodHandle storeHandle(SettableBeanProperty prop, Class<?> raw) {
        try {
            Method setter = setterOf(prop, raw);
            if (setter != null) {
                return MemberHandles.setter(setter, raw);
            }
            Field field = fieldOf(prop, raw);
            if (field != null && !Modifier.isFinal(field.getModifiers())) {
                return MemberHandles.fieldSetter(field);
            }
            return null;
        } catch (IllegalAccessException | RuntimeException e) {
            return null;
        }
    }

    private static Field fieldOf(SettableBeanProperty prop, Class<?> raw) {
        if (!(prop.getMember() instanceof AnnotatedField af)) {
            return null;
        }
        Field field = af.getAnnotated();
        if (field == null || Modifier.isStatic(field.getModifiers())
                || field.getType() != raw) {
            return null;
        }
        return field;
    }

    private static Method setterOf(SettableBeanProperty prop, Class<?> raw) {
        if (!(prop.getMember() instanceof AnnotatedMethod am)) {
            return null;
        }
        Method setter = am.getAnnotated();
        if (setter == null || setter.getParameterCount() != 1
                || setter.getParameterTypes()[0] != raw) {
            return null;
        }
        return setter;
    }

    private static GenProp stock(SettableBeanProperty prop, String reason) {
        CodegenDebug.log(() -> "reader prop stock: " + prop.getName() + ": " + reason);
        return GenProp.stock(prop, reason);
    }

    private static final String NO_ACCESS = StaticCodecs.NO_SETTER;
    // Also stock in HIDDEN, unlike NO_ACCESS.
    private static final String NO_STORE = "no setter or non-final field of the property's type";
    private static final String NOT_FLUENT = "builder setter returns neither void nor the builder";
    private static final String POLYMORPHIC = "polymorphic value";

    // Why only the stock property can handle prop, or null.
    private static String unsupported(SettableBeanProperty prop) {
        return (prop.getClass() != MethodProperty.class) ? prop.getClass().getName()
                : (prop.getValueTypeDeserializer() != null) ? POLYMORPHIC : null;
    }

    private static String noArm(Class<?> raw, ValueDeserializer<?> deser) {
        return raw.getName() + " value read by "
                + (deser == null ? "no deserializer" : deser.getClass().getName());
    }

    private static boolean isCodec(ValueDeserializer<?> deser) {
        return (deser instanceof GeneratedReaderBase) || (deser instanceof GeneratedBuilderBase);
    }

    // STATIC only: the stock scalar deserializer must also be the instance for
    // the member's own type (the Integer, Long and Boolean deserializers each
    // have one for the primitive and one for the wrapper).
    private static boolean deserializerFits(ValueDeserializer<?> deser, Class<?> raw) {
        return deser.handledType() == raw;
    }

    // Whether a VALUE arm can take the place of the stock property. Not for a
    // String: a deserializer other than the stock one may return another type,
    // which the setter call of stock reports in its own words.
    private static boolean callsDeserializer(ValueDeserializer<?> deser, Class<?> raw) {
        return deser != null && !raw.isPrimitive() && raw != String.class;
    }

    private static Kind scalarKind(Class<?> raw) {
        if (raw == String.class) {
            return Kind.STRING;
        }
        if (raw == int.class) {
            return Kind.INT;
        }
        if (raw == long.class) {
            return Kind.LONG;
        }
        if (raw == double.class) {
            return Kind.DOUBLE;
        }
        if (raw == boolean.class) {
            return Kind.BOOLEAN;
        }
        return null;
    }
}
