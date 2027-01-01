# Jackson Blackbird

Blackbird accelerates Jackson databind with generated per-bean codecs. For
each bean type it defines one hidden class with the JDK ClassFile API
(JEP 484) and installs it as that bean's deserializer. The generated codec
matches property names with the parser's `PropertyNameMatcher`, dispatches on
the match index with a `tableswitch`, and reads each property with direct,
monomorphic code. The JIT sees one inlinable region per bean type instead of
the stock dispatch chain. This README describes that default mode; for codecs
generated at build time, see "Prebaked codecs" below.

This is the second Blackbird engine. The first (Jackson 2.x, and 3.x before
this version) built accessor lambdas with `LambdaMetafactory` inside the stock
deserializer loop. The current engine replaces the loop itself. Blackbird
2.x continues to serve Jackson 2.x users.

## Requirements

- Jackson 3.x, with `jackson-core` and `jackson-databind` of the same version.
  If the release-25 classes fail to initialize, for example because a
  `jackson-core` or `jackson-databind` of another version does not have a
  class that they need, Blackbird behaves as on Java 24. The warning or the
  exception names the error.
- Java 25 or later at run time. The code generators use the ClassFile API
  (final in Java 24) and compile at release 25, the current LTS release. The
  jar is a multi-release jar: the generators are under
  `META-INF/versions/25`, and all other classes are release 17. On Java 17
  to 24, module discovery (`MapperBuilder.findAndAddModules()`) skips
  Blackbird with one logged warning, and the mapper works without it. An
  explicit `addModule(new BlackbirdModule())` throws
  `IllegalStateException`.
- If you repackage Blackbird into an uber jar (for example with the Maven
  Shade plugin), keep `Multi-Release: true` in the manifest of that jar.
  Without it, the JVM does not see the release-25 classes, and Blackbird
  behaves as on Java 24.
- Building the module needs JDK 25 or later. On an older JDK the reactor
  leaves the Blackbird modules out, and a release build (`-Prelease`) fails.

## Status

[![Maven Central](https://img.shields.io/maven-central/v/tools.jackson.module/jackson-module-blackbird.svg?label=Maven%20Central)](https://central.sonatype.com/artifact/tools.jackson.module/jackson-module-blackbird)

The module passes the full Blackbird test suite.

Run-time codecs unload with the mapper: the hidden classes are anchored only
by the codec instances in the mapper's caches. The old engine's lambdas stayed
alive with the target ClassLoader, so applications that created many mappers
ran out of metaspace. That limitation is gone.

## Usage

### Maven dependency

Blackbird is available on Maven Central:

```xml
<dependency>
  <groupId>tools.jackson.module</groupId>
  <artifactId>jackson-module-blackbird</artifactId>
</dependency>
```

### Registering the module

Register the module with the mapper:

```java
ObjectMapper mapper = JsonMapper.builder()
    .addModule(new BlackbirdModule())
    .build();
```

then do data binding as usual:

```java
Value val = mapper.readValue(jsonSource, Value.class);
mapper.writeValue(new File("result.json"), val);
```

If another module needs to see the original bean serializer or deserializer,
register `BlackbirdModule` first and the other module second. Databind runs
these modifiers in reverse registration order. If Blackbird runs first, the
other modifier may see a Blackbird placeholder and skip a bean it would
otherwise handle. Where possible, use the bean type to decide which beans to
handle instead of checking the exact serializer or deserializer class.

No access setup is required beyond what stock databind already needs. On the
module path, that is `opens your.package to tools.jackson.databind` for
non-public classes and members; Blackbird adds no requirement of its own.
Generated codecs reach members through `MethodHandle` constants unreflected
after databind's own access checks, so everything stock databind can read or
write - private members, non-public classes, records, foreign classloaders -
accelerates. A member databind cannot open falls back to the stock path,
which fails (or succeeds) exactly as it would without Blackbird.

A library that is divided between class loaders is not supported: a loader that
has its own copy of some classes of the library, and takes others from its
parent. Blackbird can ask the class loader of a bean for the classes that the
bean's members name, and the loader then defines its copy.

The `BlackbirdModule` constructors and overrides that supply a
`MethodHandles.Lookup` (`findLookup()`, `findLookupSupplier()`) remain for
compatibility, but Blackbird no longer uses the lookup: no acceleration
needs it. The module exports only `tools.jackson.module.blackbird`.
Blackbird defines the generated codecs in its own module.

### Prebaked codecs (generated at build time)

This API is experimental and can change in a minor release.

Blackbird can generate its codecs at build time, as ordinary class files that
you ship with the application. `new BlackbirdModule()` finds them, and
generates the other codecs at run time. A GraalVM native image cannot generate
codecs: there, a bean without a shipped codec stays stock. The build and the
application need Java 25 or later.

#### From the Java compiler

Put `@PrebakeCodecs` on the class that makes the mapper of the application:

```java
@PrebakeCodecs({Order.class, Customer.class})
public class AppMapper implements Supplier<ObjectMapper> {
    @Override
    public ObjectMapper get() {
        return JsonMapper.builder().addModule(new BlackbirdModule()).build();
    }
}
```

Then give the `processor` jar of Blackbird to the compiler as an annotation
processor. With Maven, in
the configuration of the `maven-compiler-plugin`:

```xml
<annotationProcessorPaths>
  <path>
    <groupId>tools.jackson.module</groupId>
    <artifactId>jackson-module-blackbird</artifactId>
    <version>${jackson.version}</version>
    <classifier>processor</classifier>
  </path>
</annotationProcessorPaths>
```

With Gradle:

```groovy
annotationProcessor "tools.jackson.module:jackson-module-blackbird:$jacksonVersion:processor"
```

When `javac` finishes, Blackbird makes an instance of the class in the
compiler, gets the mapper, and writes the codecs next to the compiled classes.
Thus the class must not need the running application, and it must not start
threads or open connections.

Blackbird writes the codecs only when the compiler compiles this class. If your
build recompiles only the changed files, compile this class again when one of
its types changes, or run the generator as a build step. A bean that changed
does not use its earlier codec.

A codec that cannot be generated gives a compiler warning. With
`@PrebakeCodecs(value = ..., strict = true)`, the compilation fails.

Blackbird gets the class path from the compiler one file at a time. Thus
`findAndAddModules()` can miss a module during the build. Add the modules by
name. If two entries of the class path have the same class, the build can use
the class of the later entry.

#### From another build step

For a named module, a compiler other than `javac`, or classes that `javac` does
not compile (for example Kotlin), run the generator after the compilation. Use
the class path or module path of the application. The arguments are the
directory of the classes and the names of all classes in it that have
`@PrebakeCodecs`. The command replaces all codecs in the directory, also those
that `javac` wrote:

```
java -cp <class path> tools.jackson.module.blackbird.PrebakedCodecGenerator \
    target/classes com.example.AppMapper
```

In a named module, export or open the package of this class to
`tools.jackson.module.blackbird`. The command writes only codecs for beans of
the module of this class. For beans of another named module, run the command
with a class of that module.

A framework can call the generator directly:

```java
PrebakedCodecGenerator.Result result = PrebakedCodecGenerator.generate(
    mapper, List.of(Order.class, Customer.class));
result.writeTo(classesDir);
result.unaccelerated().forEach(u -> log.info(u.toString()));
```

`result.files()` has the same files for a framework that packages them itself.
Ship all of them: the codecs, a marker file by which `new BlackbirdModule()`
knows that there are codecs, and the reachability metadata for a native image.
`writeTo()` replaces the files of an earlier call in the same directory, so
give all types of one directory to one call.

#### Which types to give

The generator makes codecs for the given types and for the declared property
and `@JsonValue` types that their serializers reach. Give it each other type
that the application reads or writes, such as a subtype of a polymorphic
property.

#### Where to put the classes

Each codec is in the package of its bean. Put its class file with the classes
of the bean, so that the same class loader defines both. If the application has
more than one class loader, `result.codecOwners()` gives the class that each
codec belongs to.

- A class of the JDK gets no codec, because an application cannot add a class
  to its package.
- A sealed package accepts a codec only from the jar that seals it.
- The compiler and `writeTo()` write all codecs to one directory. A codec for a
  bean of another jar is found when one class loader has both, as on a usual
  class path.
- On the module path, a codec is part of the module of its bean. That module
  must have `requires tools.jackson.module.blackbird`.

#### When a codec is used

A codec serves only the plan that it was generated for. The plan contains the
bean's properties, how the mapper handles each of them, and the Blackbird
version. If the application's mapper has another plan for the bean, for example
because of a mix-in or another naming strategy, it does not find the codec.
Generate the codecs again when you upgrade Jackson or change a bean or the
mapper.

The plan also contains the order of the properties, so that order must be the
same in each JVM. It can change if the mapper does not sort the properties, as
with `JsonMapper.builderWithJackson2Defaults()`, and two or more properties
have only methods and no field. The generator makes no codec for such a bean
and reports a failure. Name the properties in `@JsonPropertyOrder`, or enable
`MapperFeature.SORT_PROPERTIES_ALPHABETICALLY`.

The module decides what happens to a bean that Blackbird supports and that has
no usable codec:

| Module | JVM | Native image |
|---|---|---|
| `new BlackbirdModule()` | generates a codec | stock |
| `new BlackbirdModule().strict()` | generates a codec | fails |
| `BlackbirdModule.withPrebakedCodecs()` | stock | stock |
| `BlackbirdModule.withPrebakedCodecs().strict()` | fails | fails |

On a JVM, `new BlackbirdModule()` also generates a codec for a bean that has a
member which a prebaked codec cannot reach (see the next section), because the
generated codec is faster.

`withPrebakedCodecs()` defines no class at run time. Its
`prebakedCodecs().lookups()` shows, for each bean class and direction, whether
the mapper found a codec. If a native image must not contain the ClassFile API,
use this module, and exclude the service provider that uses that API:
`-H:ServiceLoaderFeatureExcludeServiceProviders=tools.jackson.module.blackbird.internal.DiscoveredBlackbirdModule`.

#### What stays stock

`result.unaccelerated()` lists each type and each property that the generator
met and that no codec accelerates, with the reason. `isFailure()` tells a
failure from a type or property that Blackbird does not support. The compiler
shows the first as a warning and the second as a note. If the generator has more
than one class loader, an entry can apply only to an application with the same
loaders. A reason that names an application with one class loader applies only
to that application.

The list does not contain a type that the generator did not meet, or a stack
overflow in the generation of a deeply nested type. To find a type that is
missing from the build, test the application with
`BlackbirdModule.withPrebakedCodecs().strict()`.

A prebaked codec supports what a run-time codec supports, except that it is an
ordinary class and must obey the access rules of Java:

- It reaches members that are not private, and public members that the bean
  inherits from another package. Other properties stay stock in the codec.
- On the module path, it reaches only classes of modules that the module of its
  bean reads. If the application uses the module path, run the generator with
  the beans in the same modules.
- A bean with an inaccessible property-based creator and a builder with an
  inaccessible build method keep the stock deserializer.
- A property that the bean inherits from a class of another class loader stays
  stock if its member is not public, or if the bean's loader finds another copy
  of a class that the member names. The generator makes codecs for an application whose class loaders divide the
  classes as those of the generator do, and for an application that loads all
  its classes with one. With another division, the application can fail to find
  the codecs of the bean.
- An OSGi bundle cannot load a codec, because Blackbird does not export the
  package of its base class.
- A hidden class gets no codec.

### Strict mode

By default, a bean stays stock when Blackbird fails to make its codec. To find
such a bean, use `new BlackbirdModule().strict()`. Each use of the bean then
fails with an exception that names it. The cause can be a failure in Blackbird,
a codec over the size limit, or a stack overflow in the generation.

A bean or property that Blackbird does not support stays stock also in strict
mode. The system property
`tools.jackson.module.blackbird.failOnCodegenError=true` makes each Blackbird
module of the JVM strict.

## What is optimized?

Blackbird generates a codec for a bean only where the generated code does
what stock databind does. The codec is a copy of the stock deserializer or
serializer whose main read or write method is generated. Inputs and features
that the generated code does not handle go to the stock code.

Deserialization (JSON to POJOs):

- POJOs that stock builds with a no-arg constructor: construction and
  stores through constant `MethodHandle`s, which the JIT inlines like direct
  calls. Non-public setters and constructors accelerate the same way public
  ones do. Non-final fields (any visibility) store through constant field
  handles. Final fields keep stock behavior.
- Records, and POJOs with a property-based `@JsonCreator` constructor or static
  factory method: typed locals in the order of the parameters and a direct call
  of the creator. When the document leaves out an argument, the generated code
  gets its absent value (such as `Optional.empty()`) the way stock does and
  still calls the creator directly. A read that needs an argument check of the
  stock creator (a missing required argument,
  `FAIL_ON_MISSING_CREATOR_PROPERTIES`, `FAIL_ON_NULL_CREATOR_PROPERTIES`)
  still goes through it. So does a read whose absent value is not the exact
  wrapper of a primitive argument, and every read with a missing argument of a
  creator too large for this code.
- Builder-based beans (for example Immutables types): fluent setter calls
  through constant handles, and the build method called through a constant
  handle.
- `String`, `int`, `long`, `double` and `boolean` values are read with direct
  parser calls. For any other value that is not a primitive, the codec calls
  the property's deserializer and stores the result directly. A value with an
  unexpected token (such as `null` or a string for a number) goes through the
  stock property.

Serialization (POJOs to JSON): straight-line writers with pre-encoded name
constants and direct getter or field reads. Property writes go through one
class of write helpers that all writers share. The helpers are
sized to compile as standalone units, which avoids a C2 code-quality penalty
for inlined copies of hot jackson-core methods inside looping writer bodies,
and one shared copy keeps the compiled code small.

A property keeps the stock property implementation inside the generated
codec when it has polymorphic type handling (`@JsonTypeInfo` or default
typing), a primitive type other than `int`, `long`, `double` and `boolean`, a
custom deserializer for a primitive or `String` value, a custom serializer for
a primitive value, a property wrapper (managed and
back references, or wrappers from a `ValueDeserializerModifier`), a
non-default null serializer, an applied view, or value suppression. A bean
keeps the stock deserializer or serializer when it has Object Ids, a
delegating creator, an external type id, or unwrapped or merging properties. A
bean with a property-based creator also keeps the stock deserializer when its
class is abstract, or when it has a property that is not a parameter of the
creator (such as one with a setter), an any-setter, or injectable values. A bean whose own shape is
`@JsonFormat(shape = JsonFormat.Shape.ARRAY)` (by annotation or config
override) keeps the stock deserializer and serializer: stock reads and
writes it with its own as-array code. HotSpot does not compile methods over
8000 bytes of bytecode. If a generated method would be close to that size, the
codec leaves the properties with a direct deserializer or serializer call to
the stock property. If the method is still too large, the bean keeps the stock
code.

## What is not?

- Streaming parser and generator access.
- The tree model.

## Debugging

With `-Dblackbird.debug.codegen=true`, the module prints each generation
decision (engaged, or which gate demoted the bean) to standard error. With
`-Dblackbird.debug.dumpDir=<dir>`, the module writes each generated class's
bytes to that directory as `<bean-class-name>-reader.class` or
`-writer.class` (a prebaked codec as `<codec-class-name>.class` when
`generate` emits it), for inspection with javap or a decompiler.

When code generation fails for a bean, the bean keeps the stock path, and
the module logs the failure at `DEBUG` (`FINE` in java.util.logging) through
the `System.Logger` named `tools.jackson.module.blackbird`. One case is not
reported anywhere: when generation runs out of stack, deep in the resolution
of a deeply nested type, the bean keeps the stock path silently (logging on
that stack could fail again). The codegen trace then shows the bean's
`reader resolve` or `writer resolve` line with no outcome after it.

## Performance

The table gives throughput relative to stock databind. Each ratio is from
one JMH run that measured both engines: the classic column from a run of
the classic jar, and the new column from a run of this version. "Classic"
is Blackbird 3.2.2, the last release of the LambdaMetafactory engine, with
the same databind.

| Benchmark                                   | Classic | This version |
|---------------------------------------------|--------:|-------------:|
| Record read (nested record, list of 3)      |   1.40x |        2.32x |
| Record write                                |   1.08x |        1.22x |
| Builder bean read (8 properties)            |   1.01x |        1.26x |
| Builder bean write                          |   1.21x |        1.44x |
| Setter POJO read (media item)               |   0.97x |        1.22x |
| Setter POJO write (media item)              |   1.01x |        1.19x |
| 1000 beans, 8 `int` properties, read        |   1.07x |        1.34x |
| 1000 beans, 8 `int` properties, write       |   1.14x |        1.59x |
| 1000 beans, 5 properties, read              |   1.06x |        1.20x |
| 1000 beans, 5 properties, write             |   1.01x |        1.22x |
| Same beans through a `@JsonCreator`, read   |   1.26x |        1.32x |
| 40-property bean, read                      |   1.06x |        1.36x |
| 40-property bean, write                     |   1.25x |        1.72x |
| 200-property bean, read                     |   1.04x |        0.99x |
| 200-property bean, write                    |   1.14x |        2.07x |

The read of the 200-property bean is slower than with classic Blackbird. Its
generated reader would be larger than 7000 bytes of bytecode, so the bean keeps
the stock deserializer. HotSpot does not compile methods over 8000 bytes
(`DontCompileHugeMethods`), and an interpreted reader was 3.7 times slower than
stock.

Cold start costs more than stock. The first read and write of 500 distinct
types (250 records and 250 setter beans) in a fresh JVM take 0.83 ms per
type with stock databind, 1.85 ms with this version and 1.82 ms with
classic Blackbird. Thus each bean type costs approximately 1 ms more on
first use, for introspection, code generation and class definition.

Environment: JMH 1.37, JDK 25.0.4, Linux on x86_64 (AMD Ryzen 7 5800X3D,
8 cores and 16 threads), 3 forks of 5 iterations of 1 s after 5 warmup
iterations, and 20 forks for cold start. Other processes used 1 to 2 CPUs
during the runs, and a run during which they used more than 3 CPUs was
repeated. For the read rows, whose code did not change, an earlier run on
the same host with less than 0.4 CPU of other load gave ratios within
0.07x of these. To run the benchmarks, see
[benchmarks/README.md](benchmarks/README.md).
