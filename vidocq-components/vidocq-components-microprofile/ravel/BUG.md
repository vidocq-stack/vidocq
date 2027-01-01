## BUG-20270101-265 — The exception of a type's factory, which quotes the value, was rethrown by the implicit converters

- **Date**: 2027-01-01
- **Status**: FIXED (fix/ravel-conversion-failure-quotes)
- **Severity**: low
- **Module**: ravel-core
- **Symptom**: the implicit converters (reflective `ImplicitConverter`, and `ImplicitConversion` that the generated ones
  use) rethrew the `IllegalArgumentException` or `NullPointerException` of the type's factory as it was, and
  `RavelConfig.convert` chained it as the cause. The message of such an exception usually quotes its input
  (`NumberFormatException: For input string: "<value>"`), so a secret typed in the wrong key reached the log.
- **Minimal repro**: `ImplicitConverterFailureTest` (the two "named and not kept" tests), `ImplicitConversionTest.anIllegalArgumentOrNullPointerOfTheFactoryIsNamedAndNotKept`.
- **Cause**: those two exceptions were let through on purpose; the other failures were already named.
- **Fix**: every failure of the factory becomes `Cannot convert the value to <type>: <exception class>` with no cause.
  **Behaviour change**, documented in `type-converters.adoc`: a type's factory can no longer choose the message of an
  `IllegalArgumentException` the configuration throws; an application converter (`Converter`) still passes through as it
  is. The enum refusal, already written without the value, is not wrapped again.
- **Generated converters**: the code the annotation processor generates for a factory that declares a checked exception now throws `ImplicitConversion.refused(typeName, e)`, a refusal `convert` passes on as it is, so its message still names the checked exception's class rather than `IllegalArgumentException` (`RavelProcessorTest.theGeneratedConvertersCallTheFactoryTheSpecificationPicks`).

## BUG-20270101-266 — An unterminated ${ in a value put the whole raw value in the exception message

- **Date**: 2027-01-01
- **Status**: FIXED (fix/ravel-conversion-failure-quotes)
- **Severity**: low
- **Module**: ravel-core
- **Symptom**: a configuration value with a `${` that is never closed stopped the read with
  `Unterminated property expression in: <the raw value>`, or the key or default part of an expression in it. The value
  may be a password or a token: it reached the boot error and the logs.
- **Minimal repro**: `UnterminatedExpressionTest` (three tests).
- **Cause**: `RavelConfig.resolveTemplate` did not know the key it was resolving and quoted its text.
- **Fix**: the key being resolved is passed down, and the message is `Unterminated property expression in the value of
  '<key>'`, for the nested key and default parts too.

## BUG-20261224-61 — A converter that inherits `Converter<T>` through a generic type is ignored

- **Opening date**: 2026-12-24
- **Status**: FIXED on test/ravel-fuzz
- **Found by**: review of the fuzz targets

### Symptom

With `class B extends Base<Double>` and `Base<T> implements Converter<T>`, `withConverters(new B())` (and a discovered
converter of that shape) was dropped without a word, and the built-in converter answered.

### Minimal repro

`RavelConfigBuilderTest.withConverters_findsTheTypeThroughGenericSupertypes`.

### Fix

The type is resolved through the generic superclasses and interfaces.

## BUG-20261224-62 — At the highest ordinal a plain key outranks its profiled one

- **Opening date**: 2026-12-24
- **Status**: FIXED on test/ravel-fuzz
- **Found by**: review of the fuzz targets

### Symptom

With `config_ordinal=2147483647`, the profiled view of the source took `ordinal + 1`, which overflowed, and `a` was
read instead of `%dev.a`.

### Minimal repro

`ConfigProfilesAndExpressionsTest.aProfiledKeyWinsAtTheHighestOrdinal`.

### Fix

The ordinal stops at `Integer.MAX_VALUE`; the profiled view is listed first there.
## BUG-20261224-55 — A value that does not convert was quoted in the error, a mistyped secret with it

- **Date**: 2026-12-24
- **Status**: FIXED (#277): no message of a failed conversion quotes the value; `getValue` and `getOptionalValue` name
  the key and the type.
- **Module**: `ravel-core` (`BuiltInConverters`, `ImplicitConverter`, `RavelConfig`), `ravel-api` (`ImplicitConversion`)
- **Symptom**: a password set in an `int` key, or a token in a `Duration` one, stopped the start with
  `Cannot convert 's3cr3t' to int`, and the cause repeated it (`For input string: "s3cr3t"`,
  `Text 's3cr3t' could not be parsed at index 0`): the secret reached the boot error and the logs. The message did not
  name the key either.
- **Minimal reproduction**: `ConversionErrorsTest` (`ravel-core`): `getValue("db.pool.size", Integer.class)` on
  `db.pool.size=s3cr3t-Pa55`, and each built-in converter on a value it refuses; `ImplicitConversionTest` (`ravel-api`).
- **Cause**: every built-in converter wrote `"Cannot convert '" + value + "' to <type>"` and chained the JDK's parsing
  exception, whose message quotes its input; the implicit converters did the same for an enum and for the failures they
  wrap. The converter does not know the key, and `RavelConfig` let its exception pass as it was.
- **Fix**: the built-in converters throw `Cannot convert the value to <type>` with no cause; the implicit ones
  (`ImplicitConverter`, and `ImplicitConversion` that generated converters use) do the same for an enum, and name the
  class of a failure they wrap, `Cannot convert the value to java.time.Year: java.time.format.DateTimeParseException`,
  without keeping it. `RavelConfig.getValue` and `getOptionalValue` wrap the converter's `IllegalArgumentException` in
  `Cannot convert the value of '<key>' to <type>`, the converter's exception as the cause. MicroProfile Config TCK
  378/378. Documented in `type-converters.adoc` (When a value does not convert). The runtime's `VidocqConfigImpl`, which
  named the class of the converter's cause (`vidocq.http.port is not a valid Integer (NumberFormatException): ...`),
  names the deepest one, and none when it is a plain `IllegalArgumentException`:
  `vidocq.http.port is not a valid Integer: expected an integer within the range of Integer`.
- **Open**: the converters generated by `ravel-processor` still quote the value when they wrap a checked exception
  (BUG-20261224-78); an application converter's exception passes through as it is. What was open here is closed by
  BUG-20270101-265 (a factory's `IllegalArgumentException` or `NullPointerException`) and BUG-20270101-266 (an
  unterminated `${` expression).
## BUG-20261224-78 — A generated converter puts the value it refuses in its message

- **Opening date**: 2026-12-24
- **Status**: FIXED on fix/ravel-injection
- **Found by**: review of BUG-20261224-55

### Symptom

When the factory of a converter generated by `ravel-processor` threw a checked exception, the message quoted the value,
and the cause was kept: a secret of a wrong format reached the log.

### Minimal repro

`RavelProcessorTest.theGeneratedConvertersCallTheFactoryTheSpecificationPicks`.

### Fix

The message names the type and the exception class, without the value or the cause, as the reflective converter does.

## BUG-20261224-68 — Releasing a configuration closes none of its sources and converters

- **Date**: 2026-12-24
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-core` (`RavelConfigProviderResolver`, `RavelConfig`)
- **Symptom**: `releaseConfig` and `releaseConfigs` leave open the `ConfigSource`s and `Converter`s that implement
  `AutoCloseable`, which MicroProfile Config 3.1 closes on release: a source holding a connection or a watcher
  outlives the application, at each `vidocq dev` reload.
- **Minimal reproduction**: `RavelConfigCloseTest`.
- **Cause**: both methods only removed the registry entry.
- **Fix**: both close what the released `RavelConfig` holds, once. `releaseConfig` now unregisters the configuration
  from every class loader, not the first one only, so that a closed one is not served; `releaseConfigs` leaves open a
  configuration also registered outside the layer.

## BUG-20261224-67 — A list or a set injected from a value of separators only is empty

- **Date**: 2026-12-24
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-cdi-vauban` (`RavelConfigPropertyResolver.resolveCollection`)
- **Symptom**: with `p=,` an injected `List<String>` or `Set<String>` is empty, where a `String[]` of the same property
  fails with a `DeploymentException`. MicroProfile Config 3.1 §5.4 treats a value that converts to nothing as a
  missing one.
- **Minimal reproduction**: `RavelConfigPropertyResolverTest`, `KEY=,` injected as `List<String>`.
- **Cause**: `resolveCollection` replaced the `null` of the array converter with an empty collection.
- **Fix**: a present value converting to nothing is a `DeploymentException`, as for an array (`Optional` of a list
  or a set is empty). `defaultValue` still does not apply: `ConfigProperty#defaultValue` excludes a value for which
  the converter returns `null`. A list or a set is not checked at start: the exception comes when it is injected.

## BUG-20261224-66 — A `Provider<T>` with no other injection point of `T` fails: "No bean found"

- **Date**: 2026-12-24
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-cdi-vauban` (`ConfigCdiExtension`)
- **Symptom**: `@Inject @ConfigProperty(name = "app.port") Provider<Integer> port` starts, then `port.get()` throws
  `UnsatisfiedResolutionException: No bean found for type: java.lang.Integer`, unless another injection point of the
  application asks for an `Integer`. Same for `Provider<List<String>>`.
- **Minimal reproduction**: `VaubanContainerIntegrationTest.resolves_a_provider_that_is_the_only_injection_point_of_its_type_spec_section6_1`.
- **Cause**: the extension synthesised a bean of type `Provider<T>`, which the container never reads: `Provider` and
  `Instance` are built in, and look a bean of type `T` up.
- **Fix**: for a `Provider<T>` or `Instance<T>` injection point the extension synthesises the bean of `T`.

## BUG-20261224-65 — `Optional`, `Provider` and `Supplier` of a `List` or a `Set` fail: "No Converter found for java.util.List"

- **Date**: 2026-12-24
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-cdi-vauban` (`RavelConfigPropertyResolver`)
- **Symptom**: `@Inject @ConfigProperty Optional<List<String>>` with the property set throws
  `IllegalArgumentException: No Converter found for java.util.List`; `Supplier<Set<String>>` and, once resolved,
  `Provider<List<String>>` fail the same way. With `defaultValue` only: `DeploymentException: No converter for type
  java.util.Set`.
- **Minimal reproduction**: `RavelConfigPropertyResolverTest` (`Optional_of_*`, `Provider_of_a_List_*`,
  `Supplier_of_a_Set_*`) and `VaubanContainerIntegrationTest.resolves_multi_valued_wrappers_through_bce_pipeline_spec_section5_4`.
- **Cause**: the wrapped type was reduced to its raw class, for which there is no converter.
- **Fix**: a wrapped list or set is split and converted element by element, as an unwrapped one.

## BUG-20261224-64 — `defaultValue` is ignored on an optional member of a `@ConfigProperties` class

- **Date**: 2026-12-24
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-processor` (`RavelProcessor`), `ravel-cdi-vauban` (`ConfigPropertiesSyntheticCreator`)
- **Symptom**: `@ConfigProperty(defaultValue = "9") Optional<Integer> maybe;` is empty when the property is missing,
  and so are `OptionalInt`, `OptionalLong` and `OptionalDouble` members. The same declaration injected on a bean field
  takes the default.
- **Minimal reproduction**: `RavelProcessorTest.anOptionalMemberTakesTheDefaultValueOfAMissingProperty` and
  `ConfigPropertiesSyntheticCreatorTest.optional_members_take_the_default_value_of_a_missing_property_spec_section6_1`.
- **Cause**: both paths read `defaultValue` for non-optional members only.
- **Fix**: a missing or empty property takes a non-empty `defaultValue`; a present value that converts to nothing does
  not (`ConfigProperty#defaultValue`).

## BUG-20261224-63 — An `Optional` list, set or array member of a `@ConfigProperties` class is read as a `String`

- **Date**: 2026-12-24
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-processor` (`RavelProcessor`), `ravel-cdi-vauban` (`ConfigPropertiesSyntheticCreator`)
- **Symptom**: `Optional<List<String>>`, `Optional<Set<Integer>>`, `Optional<Integer[]>` and `Optional<int[]>` members
  hold the raw `String` of the property (`Optional[a,b]`); the first use of an element throws `ClassCastException`.
- **Minimal reproduction**: `RavelProcessorTest.anOptionalListSetOrArrayMemberConvertsItsElements` (generated path)
  and `ConfigPropertiesSyntheticCreatorTest.optional_list_set_and_array_members_convert_their_elements_spec_section5_4`
  (reflective path).
- **Cause**: both paths took any type argument that is not a plain class (and, in the processor, any array) for
  `String`.
- **Fix**: the array class is read as it is, a list or a set is converted element by element.

## BUG-20261223-03 — `@ConfigProperty` on the parameter of a producer method fails at the first call: "metadata is required on injection point"

- **Date**: 2026-12-23
- **Status**: OPEN
- **Module**: `ravel-cdi-vauban` (`RavelConfigPropertyResolver.resolve`, `ConfigPropertySyntheticCreator`); possibly
  Vauban (the injection point it gives for a producer parameter)
- **Symptom**: the application compiles and starts, then the first lookup of the produced bean throws
  `java.lang.IllegalArgumentException: @ConfigProperty metadata is required on injection point`
  (`RavelConfigPropertyResolver.resolve:69`, from `ConfigPropertySyntheticCreator.create:43`). `@ConfigProperty` on a
  field, and on the parameter of a bean constructor, work. A migration from Quarkus or Jakarta EE servers meets it,
  as injecting the configuration into a producer is common there. Found while writing a migration guide;
  reproduced on `main` at `ae80c0b53` (2026-12-23).
- **Minimal reproduction**: in an application made by `vidocq create -x rest-cassini,config-ravel`:
  ```java
  @ApplicationScoped
  public class Producers {
      @Produces @Singleton @Named("currency")
      String currency(@ConfigProperty(name = "shop.currency", defaultValue = "EUR") String value) { return value; }
  }

  @VidocqTest
  class ProducerParamTest {
      @Inject @Named("currency") String currency;
      @Test void producerParameter() { assertEquals("EUR", currency); }
  }
  ```
  `./mvnw test`: `TestInstantiationException ... @ConfigProperty metadata is required on injection point`. Control:
  `@Inject Bean(@ConfigProperty(name = "shop.currency", defaultValue = "EUR") String value)` on a bean constructor passes.
- **Suspected cause (hypothesis, not investigated)**: `resolve` reads `injectionPoint.getAnnotated().getAnnotation(ConfigProperty.class)`.
  For the parameter of a producer method the injection point the synthetic creator receives through
  `lookup.select(InjectionPoint.class)` has no `@ConfigProperty` on its `Annotated` (an injection point built without the
  parameter's annotations, or the one of another member), where a constructor parameter has it. To find out which side
  builds it (`VaubanInjectionPoint` for producer parameters, or the synthetic bean's own lookup).
- **Investigations**:
  - 2026-12-23: re-run on current `main` with the producer above (red) and with a constructor parameter (green).

## BUG-20261223-05 — A `List<String>` member of a `@ConfigProperties` class fails at first use: "No Converter found for java.util.List"

- **Date**: 2026-12-23
- **Status**: FIXED on `fix/ravel-injection`
- **Module**: `ravel-processor` (`RavelProcessor`, the generated `$$RavelConfigProperties`)
- **Symptom**: the start succeeds and the first use of the `@ConfigProperties` bean throws
  `java.lang.IllegalArgumentException: No Converter found for java.util.List` (`RavelConfig.findConverter:361`, from
  `RavelConfig.getOptionalValue:170`, from `Tags$$RavelConfigProperties.create`). `@Inject @ConfigProperty List<String>`
  on a field works, and a `String[]` member of the same class works. A `List<String>` member is the natural rewrite
  of a Quarkus `@ConfigMapping` list. Found while writing a migration guide; reproduced on `main` at `ae80c0b53` (2026-12-23).
- **Minimal reproduction**: in an application made by `vidocq create -x rest-cassini,config-ravel`:
  ```java
  @ConfigProperties(prefix = "shop")   // org.eclipse.microprofile.config.inject.ConfigProperties
  public class Tags { public List<String> tags; }

  @ApplicationScoped
  public class Holder {
      @Inject @ConfigProperties Tags tags;
      public String describe() { return String.valueOf(tags.tags); }
  }

  @VidocqTest(properties = "shop.tags=a,b")
  class ListMemberTest { @Inject Holder holder; @Test void list() { assertEquals("[a, b]", holder.describe()); } }
  ```
  `./mvnw test`: `No Converter found for java.util.List`.
- **Suspected cause (hypothesis)**: the generated factory reads the member with
  `config.getOptionalValue(name(prefix, "tags"), java.util.List.class)` (see
  `target/generated-sources/annotations/com/acme/mini/Tags$$RavelConfigProperties.java`), where the field injection of
  `RavelConfigPropertyResolver` splits the value and converts each element (`resolveCollection`). `RavelProcessor`
  (the `default` branch of the switch that builds `lookup`, around lines 267-277) passes the raw erasure of a `List`
  or `Set` member, for which there is no converter. Expected: the same conversion as for a field injection (the
  MicroProfile Config 3.1 text was not re-read, and the TCK not run).
- **Investigations**:
  - 2026-12-23: re-run on current `main`: red with `List<String>`, as described.
  - 2026-12-24: the reflective path failed the same way. Both now split and convert each element
    (`RavelProcessorTest.aListOrSetMemberConvertsItsElements`,
    `ConfigPropertiesSyntheticCreatorTest.list_and_set_members_convert_their_elements_spec_section5_4`). A property
    that is missing, or made of separators only, leaves the member's Java initializer.

## BUG-20261222-57 — An IDE build of one source dropped the factories and converters of the others

- **Date**: 2026-12-22
- **Status**: FIXED on `fix/processor-incremental-mansart-ravel`
- **Symptom**: an IDE (Eclipse, VS Code) compiles the changed sources only, over the output of its previous build. An
  edit of one class rewrote `META-INF/services/io.vidocq.ravel.spi.GeneratedConfigProperties` with the
  `@ConfigProperties` factories of the recompiled sources, and `_RavelConverters` with their converted types: the other
  classes fell back to the reflective path.
- **Minimal reproduction**: `IncrementalBuildTest` (ravel-processor): compile two classes, then one again over the same
  output with it on the class path. Red before the fix: one factory listed, and `java.time.Duration` missing from
  `_RavelConverters` when only the `URI` class was compiled again.
- **Cause**: `RavelProcessor` wrote the services file and the converters class from this compilation's elements.
- **Fix**: the services file keeps the factories of the previous file whose class exists and whose
  `@ConfigProperties` class was not compiled again. The converters class reads the types of the previous one from its
  source (`Filer.getResource(SOURCE_OUTPUT, …)`, which JDT's IDE Filer answers from the generated sources folder),
  keeps those that still take a generated converter, and is written again in that class's package. Maven deletes the
  generated sources and the services files before a compilation, so a full build writes the same files as before. A
  compilation with no `@ConfigProperties` or `@ConfigProperty` does not call the processor.

## BUG-20261222-31 — A test compilation wrote a second `_RavelConverters`, which hid the main one

- **Date**: 2026-12-22 (found while fixing Vauban's BUG-20261222-21, same cause)
- **Status**: FIXED on `fix/processor-test-round-names`
- **Symptom**: Maven compiles the main sources, then the tests, each with the processor. A test class injecting a
  converted type (`@ConfigProperty URI home`) from a package whose main classes inject one too made the test
  compilation write `pkg._RavelConverters` again, with the test types only. When the tests ran, the test-classes
  copy hid the main class: the main types lost their generated converters (the reflective path took over). Eclipse,
  which compiles the tests apart with the main classes on the path, refuses the class as already defined.
- **Minimal reproduction**: `TestRoundConvertersTest` (ravel-processor): main sources into `classes`, tests into
  `test-classes` with `classes` on the class path, with javac and with an Eclipse-like wrapper whose
  `Elements.getFileObjectOf` answers `null` for a class file (JDT 3.47). Red before the fix: no
  `_RavelConvertersTests`, and no generated converter for the main `Duration` on the tests' class path.
- **Cause**: `RavelProcessor` named its class `_RavelConverters` in every compilation.
- **Fix**: `RavelProcessor.mainHolds` tells a test compilation the way Vauban does: the class exists as a class file
  outside the compilation's own output, or, when the compiler gives no file for it (Eclipse), in the main output
  beside it (`test-classes` → `classes`, Gradle's `classes/java/test` → `classes/java/main`). That compilation writes
  `_RavelConvertersTests`, listed in its own services file: the class path and Vidocq's test layer find both. On a
  plain module path the main `module-info.java` names only the main class: test types take the reflective path.
  javac's main output is unchanged.

## BUG-20261209-141 — `META-INF/microprofile-config.properties` written in UTF-8 reads `SÃ©bastien` (Vidocq/vidocq#1005)

- **Date**: 2026-12-09
- **Status**: FIXED in `938069eef`
- **Symptom**: `greeting.name=Sébastien` in a UTF-8 `META-INF/microprofile-config.properties` (or a
  `microprofile-config-<profile>.properties`) reads `SÃ©bastien` through `Config` and `@ConfigProperty`.
- **Minimal reproduction**: `MicroprofilePropertiesConfigSourceTest.loadAll_reads_a_utf8_file_as_utf8`: a
  class loader serving only that file, written in UTF-8; red before the fix.
- **Cause**: `MicroprofilePropertiesConfigSource` called `Properties.load(InputStream)`, which decodes ISO-8859-1.
  The MicroProfile Config 3.1 specification names no encoding for the file.
- **Fix**: `io.vidocq.ravel.spi.PropertiesFiles.load(Properties, InputStream)` (new, public, `ravel-api`) decodes the
  file like `PropertyResourceBundle` does since Java 9 (JEP 226): UTF-8, strict; ISO-8859-1 when the bytes are not
  valid UTF-8 (for the whole file, where the JDK switches per buffer of a few kilobytes), so that a file written for the old rule keeps its meaning; then `Properties.load(Reader)`, so
  `\u00e9` escapes still work. A UTF-8 byte order mark at the start is dropped. Vidocq's Config extension reads
  `vidocq.properties`, `application.properties` and the external file with it (runtime BUG-20261209-140).
  `PropertiesFilesTest`; docs: `config-sources.adoc#encoding`.

## BUG-20261123-57 — The TCK script installs the branch into the shared `~/.m2`

- **Date**: 2026-11-23
- **Status**: FIXED in `8fc6307a8`. Every Maven call of the script takes
  `-Dmaven.repo.local=<Ravel folder>/.tck-repository -Dmaven.repo.local.tail=$HOME/.m2/repository`
  (`TCK_LOCAL_REPOSITORY` moves the first): it installs and resolves there first, and only reads `~/.m2`.
  `.tck-repository/` is git-ignored. Docs: `tck.adoc`, `TCK.md`, `CLAUDE.md`.
- **Symptom**: `run-official-tck-mp-config-3.1.sh` ran `mvn -ntp -pl ravel-api,ravel-core,ravel-cdi-vauban -am
  install -DskipTests`, then the TCK, on the default local repository, `~/.m2/repository`, which every build and
  session of the machine shares. A run from a branch replaced the published Ravel snapshot there: the other builds
  then resolved the branch's jars until the next snapshot download. Same bug in the TCK scripts of Foy, Peano,
  Ibarra, Bodoni, Cervantes, Cyrano, Dirac, Grimm, Heisenberg, Humboldt and Knock.
- **Minimal repro**: `OfficialTckScriptTest` (`ravel-tck`, default `-Ptck` run): the script, run with a `mvn` first
  on the `PATH` that logs its arguments, made two Maven calls without `-Dmaven.repo.local`.
- **Cause**: the script predates the workspace rule "never install into `~/.m2` from a branch build".

## BUG-20261113-01 — The check of the required configuration values depended on the extension running again at start (ravel#50)

- **Date**: 2026-11-13
- **Status**: FIXED on `fix/config-start-check`: `ConfigCdiExtension` reads no configuration any more. It records
  what must be checked as text — for each required `@ConfigProperty` the key, the name of the injected type, the
  `defaultValue` and the injection site; for each `@ConfigProperties` class its name and the prefix written where
  it is injected — and registers `ConfigStartCheck`, a synthetic observer of `jakarta.enterprise.event.Startup`
  (priority 0), with that text as `String[]` parameters. The observer loads the types by name, reads
  `ConfigProvider.getConfig()` and throws one `DeploymentException` listing every problem, with the wording the
  extension had. `ConfigStartCheckTest`, `ConfigCdiExtensionTest`, `ConfigCdiExtensionPhasesTest` and
  `VaubanContainerIntegrationTest` (red, then green); `BuildTimeStartCheckTest` starts a Vauban container from the
  metadata of a build, without the extension.
- **Reported by**: Vidocq/ravel#50, while preparing Vidocq/vauban#288 (Vauban runs the build compatible extensions
  at build only, and loads their results at start).
- **Symptom**: once Vauban no longer runs the extension at start, a missing required property does not stop the
  start; the first request that needs the value answers 500.
- **Minimal reproduction**: an `@ApplicationScoped` bean with `@Inject @ConfigProperty(name = "shop.name") String`,
  compiled with `ravel-cdi-vauban` on the processor path, started without `shop.name` by a container that loads the
  build's synthetic metadata and does not run the extension.
- **Cause**: since BUG-20261001-01 the value checks returned early at build time (`ExtensionPhase.isBuildTime()`),
  and counted on the container running the extension a second time, at each start.
- **Other containers**: a full CDI container runs the extension while it deploys, and not every one fires
  `Startup`: the embedded Weld of Arquillian, which runs the TCK, does not (5 TCK classes failed with "Expected
  exception of type DeploymentException … but no exception was thrown" with the observer alone). The portable
  `ConfigPropertiesExclusionExtension` therefore takes the synthetic observer over
  (`ProcessSyntheticObserverMethod`, vetoed) and runs it at `AfterDeploymentValidation`, as a deployment problem.
  Weld SE with discovery disabled loads no portable extension: there the `Startup` observer does the check
  (`WeldStartCheckTest`). TCK on Weld: 378 run, 0 failure, 0 error, 0 skipped, as before.

## BUG-20261102-01 — The configuration registry kept every stopped application layer reachable

- **Date**: 2026-11-02
- **Status**: FIXED on `fix/release-config-at-stop`: `RavelConfigProviderResolver` implements the new
  `io.vidocq.ravel.spi.LayeredConfigProviderResolver#releaseConfigs(ClassLoader)`, which removes the configuration of
  a class loader and of every loader that has it among its ancestors; `RavelLayeredReleaseTest` (red, then green,
  including a `WeakReference` on the released loader). The Vidocq runtime calls it when a layer stops
  (vidocq BUG-20261102-06).
- **Reported by**: the static audit of vidocq-workspace#40 item 23 (heap dump of 15 hot reloads: 16 live layer
  class loaders instead of 1)
- **Minimal reproduction**: `getConfig(loader)` for a throw-away class loader and one built on it, drop both,
  `System.gc()`: the loaders are never collected.
- **Cause**: the registry is a `ConcurrentHashMap<ClassLoader, Config>` held by the JVM-wide
  `ConfigProviderResolver.instance`; a `Config` references the application's classes (sources, generated
  converters), hence its key, so a weak key cannot work, and the standard `releaseConfig(Config)` needs the
  `Config` of each loader, among them the ones a container builds on top of the layer's.
- **Other resolvers**: unaffected; nothing changes for Weld or Open Liberty (portability ITs unchanged).


## BUG-20260712-01 — hardcoded implementation version constant in the published api artifact

- **Date** : 2026-07-12
- **Statut** : FIXED (branch fix/build-derived-version — ships with the next release)
- **Module touché** : Ravel.IMPLEMENTATION_VERSION (ravel-api/Ravel.java)
- **Symptôme** : the artifact published on Maven Central as 0.2.0 reports a hardcoded
  "0.1.0-SNAPSHOT" implementation version — the constant was maintained by hand and never
  updated by the release train. Same class as vidocq BUG-20260704-01 (CLI banner).
- **Reproduction minimale** : read the constant from the published 0.2.0 jar.
- **Hypothèse de cause** : compile-time constant, no build filtering.
- **Investigations** :
  - 2026-07-12 : found by grepping for stale version strings after the issue #3 follow-up.
    Fixed: version.properties filtered by Maven next to the class, constant loaded at class
    init (same-module Java Modules resource, no opens). No longer compile-time-inlineable, which
    also protects future consumers from the javac inlining trap.

## BUG-20260713-01 — MP Config TCK gaps when running on the Vauban CDI runtime (vs Weld)

- **Date** : 2026-07-13
- **Statut** : FIXED (2026-07-13 — ravel-cdi-vauban + Vauban fixes, runner migrated, 349/349 on the assembled runtime)
- **Module touché** : ravel-cdi-vauban (+ possibly vauban resolution rules)
- **Symptôme** : migrating the vidocq runtime TCK runner
  (`vidocq-runtime-tck-ravel-config`) from Weld SE embedded to the assembled Vidocq
  runtime (shared `vidocq-runtime-arquillian` container) runs 375 tests with 16
  failures in 4 families:
  1. array-typed `@ConfigProperty` injection unsatisfied (`Boolean[]`, `Class[]` —
     ArrayConverterTest, ClassConverterTest): no producer covers CDI array types;
  2. `@ConfigProperties` bean resolution ambiguous (ConfigPropertiesTest) and the
     negative test `ConfigPropertiesMissingPropertyInjectionTest` does NOT fail
     deployment as the spec requires;
  3. `CDIPropertyExpressionsTest`: deployment validation reports
     "Missing required config property 'my.prop'" although the property is defined
     via a config expression in the deployment — validation-time Config lookup does
     not see the deployment's expression-resolved values;
  4. `@Inject Config`/`@ConfigProperty` enrichment ambiguous (2 beans match) on
     7 test classes — the Config producer appears registered twice when the
     ConfigCdiExtension runs through the runtime BCE path;
  plus config-profile tests (ConfigPropertyFileProfileTest, OverrideConfigProfileTest)
  and DefaultConfigSourceOrdinalTest.checkSetup (system property visibility timing).
- **Reproduction minimale** :
  ```
  # rewrite vidocq-runtime-tck-ravel-config on the knock-health model
  # (vidocq-runtime-core + vidocq-runtime-ravel-config-extension +
  #  vidocq-runtime-arquillian, drop Weld) then:
  cd vidocq && ./mvnw -Ptck -pl vidocq-runtime-integration-tests/vidocq-runtime-tck-ravel-config test
  # -> 375 run / 16 failures (2026-07-13, full log kept by the campaign notes)
  ```
- **Hypothèse de cause** : ravel's CDI wiring was only ever exercised under Weld
  (weld-lite-extension-translator); the Vauban path (BCE + _VaubanComponents)
  lacks the array-type producers and duplicates the Config producer registration.
- **Investigations** :
  - 2026-07-13 : campaign "TCK runners on the assembled runtime" — 7 of the 8
    runtime TCK runners migrated to the shared Vidocq container (28+127+168+463+
    344+206+85 all green); this runner intentionally left on Weld until the four
    families above are fixed. The Weld run still certifies ravel-core and the
    portable ConfigCdiExtension (349/349).
  - 2026-07-13 (fix) : all four families resolved — **349/349 on the assembled
    Vidocq runtime** (zero skip), Weld per-brick run still 349/349. Root causes
    split between ravel and Vauban:
    1. arrays — Vauban recorded synthetic bean types given as runtime array
       classes as flat ClassType (`[Ljava.lang.Boolean;`), unmatchable against
       ArrayType injection points (vauban VAU-BCE-004);
    2. `@ConfigProperties` — the Weld-only portable exclusion extension never
       runs on CDI Lite: ConfigCdiExtension now vetoes type-level
       `@ConfigProperties` classes itself (`@Enhancement` adds `@Vetoed`) and
       re-validates required fields in `@Validation` (covers the broken-deployment
       TCK tests); programmatic lookups needed Vauban to stop dropping
       `select(type, qualifiers...)` qualifiers and to expose a synthetic
       InjectionPoint to synthetic bean creators;
    3. expressions/profile/ordinal — the Vauban build-time composite discovery
       loader did not expose `getResources` of the deployment loader, so the
       MicroprofilePropertiesConfigSource (and ServiceLoader ConfigSources) were
       invisible during BCE validation; fixed in Vauban, and the Arquillian
       container's system-property surfacing hack (which clobbered
       `config_ordinal` and broke `%dev.` profiles) was removed from vidocq;
    4. duplicate Config bean — ConfigCdiExtension now skips its fallback
       `@Default Config` synthetic bean when a Config-typed bean (the producer
       from the jar's APT bean index) is already registered; Vauban also
       validates observer-method non-event parameters as real injection points
       (MissingValueOnObserverMethodInjectionTest).

## BUG-20260827-01 — separator-only values (`","`, `",,"`) are not treated as absent for array/list lookups

- **Date** : 2026-08-27
- **Statut** : FIXED (branch pr/ybl/config-empty-values — ArrayConverter returns null for zero elements; ravel-tck 378/378 on 2026-08-27)
- **Module touché** : ravel-core `RavelConfig.getValue` / `getOptionalValue` / `getValues` / `getOptionalValues` (array and collection conversion path)
- **Symptôme** : MP Config TCK 3.1.1 `emptyvalue.EmptyValuesTestProgrammaticLookup` — 4 failures
  out of 29 (`testCommaStringGetValueArray`, `testDoubleCommaStringGetValueArray` expect
  `NoSuchElementException`; `testCommaStringGetOptionalValue`,
  `testDoubleCommaStringGetOptionalValues` expect an empty `Optional`). A property whose raw
  value is only separators (`my.prop=,` or `my.prop=,,`) yields zero elements once split; the
  spec (§ Empty values / converters for arrays) requires such a value to be considered
  **missing** for array/list/set lookups, exactly like `""`. Ravel currently returns a present,
  empty array / list.
- **Reproduction minimale** :
  ```
  cd vidocq && ./mvnw -Ptck -pl vidocq-runtime-integration-tests/vidocq-runtime-tck-ravel-config test \
    -Dtest=EmptyValuesTestProgrammaticLookup -Dsurefire.failIfNoSpecifiedTests=false
  # 29 run, 4 failures. Same suite passes for "" (empty) and "foo," / ",bar" (trailing/leading separator).
  ```
- **Hypothèse de cause** : the array/collection branch of the lookup only maps `""` to
  "absent" (before splitting); after splitting on unescaped commas an all-empty element list
  must also be mapped to "absent" (throw `NoSuchElementException` in `getValue(s)`, return
  `Optional.empty()` in `getOptionalValue(s)`).
- **Investigations** :
  - 2026-08-27 : discovered during the MP 7.1 conformance audit. The suite had **never run**:
    both `ravel-tck/pom.xml` and the vidocq runner restrict surefire to `**/*Test.class`,
    `**/*Tests.class`, `**/*IT.class`, which silently drops
    `EmptyValuesTestProgrammaticLookup` (28 tests) and `TestCustomConfigProfile` (1 test, passes).
    The documented 349/349 is therefore 349 out of 378 — WildFly 38 runs 378 on the same TCK.
    Fix both include lists (add `**/EmptyValuesTestProgrammaticLookup.class` and
    `**/TestCustomConfigProfile.class`, or switch to `**/*.class` with TestNG's own
    `@Test` filtering) together with the code fix so the regression stays visible.

## BUG-20261001-01 — `@Inject @ConfigProperty` does not compile, then does not start, under the Vauban processor (ravel#21)

- **Date** : 2026-10-01
- **Statut** : FIXED (branch `fix/config-values-checked-at-container-start`, with vauban `fix/extension-build-time-signal` and vidocq `fix/ravel-config-codegen-bundle`)
- **Module touché** : ravel-cdi-vauban (`ConfigCdiExtension`)
- **Symptôme** : reported by Sébastien Blanc on 0.3.0 (Vidocq/ravel#21). A plain
  `@Inject @ConfigProperty(name = "shop.name") String` fails the compilation with
  "Unsatisfied dependency"; the only way out was `-Avauban.validation=false`. Peeled layer by layer:
  1. 0.3.0 only: Vauban did not see `@ConfigProperty` as a qualifier at compile time — fixed on main
     by vauban#70 (BUG-20260914-13 there).
  2. Ravel's extension never ran in the compiler: no artifact put it on the processor path
     (fixed in vidocq: `vidocq-runtime-ravel-config-extension-codegen`).
  3. Once it ran there, it checked the *values* against the build machine:
     `Missing required config property 'shop.name'`, although the value lives in the deployment
     (`vidocq.properties`, the environment).
  4. It also synthesised the fallback `@Default Config` bean, because the compilation does not see
     `RavelConfigProducer`; frozen into the application, that bean made every `@Inject Config`
     ambiguous at start.
- **Reproduction minimale** : an `@ApplicationScoped` bean with the field above, compiled with
  `ravel-cdi-vauban` on the processor path (vidocq `vidocq-runtime-it-ravel-config`).
- **Correction** : the extension asks Vauban whether it runs at build time
  (`ExtensionPhase.isBuildTime()`); there it registers the injection points and their beans but
  leaves the value checks (`@ConfigProperty` and `@ConfigProperties`) and the fallback `Config`
  bean to the container start, which runs it again. Pinned by `ConfigCdiExtensionTest`
  (`*_at_build_time`); `VaubanContainerIntegrationTest` still proves a missing key fails the start.
