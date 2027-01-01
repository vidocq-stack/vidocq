# BUG.md — champollion

Suivi des bugs reproductibles. Convention : voir `../CLAUDE.md` (workspace root).

Statuts : `OPEN` → `INVESTIGATING` → `FIXED` (commit hash) → `CLOSED`.

---

## BUG-20270101-205 — JSON Patch: the nesting-level cache forgets a value a `copy` holds at two places, so apply costs rounds x width

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-patch-levels-cache)
- **Severity**: low (availability: JSON Patch apply cost as rounds times width, for a patch a client sends)
- **Module**: `champollion-jsonp` (`PatchLimits.KnownLevels`).
- **Symptom**: on an array `/b` of 5,000 items, 100 rounds of `add /t [0]`, `copy /t -> /b/0`, `move /b -> /c/b`,
  `move /c/b -> /b`, `replace /t/0`, `replace /b/0/0` walked the array at each round: 500,000 values visited, where
  one walk (5,000) is enough. The cost grows with the rounds times the width, and nothing bounded the rounds.
- **Minimal repro**: `PatchSharedValueCostTest`, red before the fix.
- **Cause**: `KnownLevels.keep` forgot an immutable container as soon as a draft replaced it at one place. A `copy`
  inserts the same instance at another place: a later change through that place found it unknown, so `changed`
  forgot the levels of every ancestor, the wide array among them, and the next `move` one level down walked it again.
- **Fix**: the levels of the replaced container stay in the cache; a sweep drops what the document no longer holds.
  What stays is weighed in the count that triggers a sweep, so the cache still holds no more than the document and
  what was walked since the last sweep. `PatchNestingLimitTest.theContainersRebuiltUnderAMovedParentAreForgotten`
  now bounds the versions kept between two sweeps, where it counted none.
## BUG-20270101-203 — JSON-P: `toString()` of a nested array or object copies the text of each subtree at every level

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-tostring-linear)
- **Severity**: low (availability: CPU and allocation as depth times size)
- **Module**: `champollion-jsonp` (`ChampollionJsonArray`, `ChampollionJsonObject`).
- **Symptom**: `toString()` on a value nested 400 levels deep around 120,000 characters of text allocated 194 MB
  (about 1,600 times the text): each container built the full text of its subtree as a `String`, and its parent
  copied it into its own builder, and again into its own `String`. The parser accepts 500 levels by default.
- **Minimal repro**: `ToStringCostTest.theTextOfADeepValueIsWrittenOnceIntoOneBuffer` (red before the fix).
- **Cause**: `StringBuilder.append(Object)` calls `toString()` on each child.
- **Fix**: `ChampollionJsonArray` and `ChampollionJsonObject` write their text with a package-private `appendTo` that
  the two `toString()` methods and each other call, into one buffer; the text is the same. Other `JsonValue`
  implementations are appended with their own `toString()`.
## BUG-20270101-202 — JSON-B: a `Set` read from an array has no bound on elements that share one hash code

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-jsonb-set-collisions)
- **Severity**: medium (availability: a request body costs CPU as the square of its size)
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry.collectionReader`, new `spi.SetElements`),
  `champollion-codegen-apt` (`RestBindingEmitter`).
- **Symptom**: a `Set<E>` property whose elements are not `Comparable` and hash by content (a record, a bean, a
  list, a map, `Object`) reads an array of 20,000 elements with one hash code in about 4.5 s, in the runtime and in the
  generated REST bindings; the time grows with the square of the array.
- **Minimal repro**: `SetElementsCollisionTest` (runtime), `RestBindingsSetCollisionTest` (generated binding), red
  before the fix (no refusal).
- **Cause**: the readers add each element to a `HashSet` / `LinkedHashSet`; the bin of elements with one hash code
  is searched with `equals` at each insertion when they cannot be ordered.
- **Fix**: `SetElements` fills the set and counts the distinct elements per hash code for elements that are not
  `Comparable` and for sets that are not sorted; the 257th is refused with a `JsonbException`. The runtime reader and the
  emitted REST readers use it. The limit is fixed (256), not configurable: no legitimate set has that many distinct
  elements with one hash code.
## BUG-20270101-200 — JSON-B: `@JsonbTransient` on an accessor does not hide a field whose name the accessor does not spell the same way

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-jsonb-transient-accessors)
- **Severity**: low (a value the class marks as hidden is written, or bound from a document, when its field is public
  or shown by a visibility strategy)
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`).
- **Symptom**: with `public String SSN` and `@JsonbTransient getSSN()`, `toJson` writes `"SSN"` and `fromJson` binds
  it (the accessors' property is `sSN`, the field's name is `SSN`, and the hidden-property set was compared with the
  field's own name). The same with a private field that a `PropertyVisibilityStrategy` shows. A field `eMail` or `_id`
  with `@JsonbTransient geteMail()` / `get_id()` / `seteMail(..)` is not hidden at all: those methods were not
  accessors for the bean naming rule (a capital had to follow `get`, `is`, `set`), so their annotation never reached the
  hidden-property set.
- **Minimal repro**: `TransientAccessorHidesFieldTest` (five cases: write, read, visibility strategy, odd names, setter
  alone), red before the fix.
- **Cause**: the set of hidden properties holds names derived from the accessors (first letter lower-cased); a field was
  tested against it by its own name only, whereas `findFieldByName` already pairs `sSN` with `SSN`. Methods named
  `get`/`is`/`set` followed by a character that is not a capital were never looked at.
- **Fix**: a field is hidden when the set holds its name or the name its accessors give it
  (`RuntimeBindingRegistry.hidesField`), on the write side and on the read side, public fields and fields shown by a
  visibility strategy alike. The `@JsonbTransient` methods named `get`/`is`/`set` plus a non-capital start now add the
  rest of their name to the hidden set (`transientMisnamedAccessorProperties`); such methods are still not accessors
  otherwise, so nothing new is written or read through them.
## BUG-20270101-206 — Protobuf: the bytes of a failed unknown group are prepended to the next recorded group

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-protobuf-group-encoder)
- **Severity**: low (content of one message leaks into the unknown group of the next read through the same decoder)
- **Module**: `champollion-protobuf` (`CodedInputStream.skipGroup`).
- **Symptom**: after a `MalformedProtobufException` inside an unknown group, the same `CodedInputStream` read on: the
  next unknown group was recorded as `08 01 10 02` where its content is `10 02`. The first bytes came from the failed
  group and were written back in front of the next one, unchecked.
- **Minimal repro**: `FailedGroupRecordingTest`, red before the fix.
- **Cause**: the per-decoder group encoder is a 64-byte buffered `CodedOutputStream`; when the group failed,
  `skipGroupContent` threw before `flush()` and the bytes stayed in the buffer until the next group flushed them.
- **Fix**: an encoder a group failed with is dropped, and a new one is made for the next group.
## BUG-20270101-207 — Protobuf: each unknown field number costs a map entry, a builder with five lists and a second copy

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-protobuf-unknown-fields)
- **Severity**: low (availability: heap of a message that keeps its unknown fields, about 460 bytes allocated for 4 bytes on the wire)
- **Module**: `champollion-protobuf` (`UnknownFieldSet`).
- **Symptom**: a message record that declares `UnknownFieldSet unknownFields` and receives 20,000 fields with distinct
  unknown numbers (4 bytes each) allocated 9.3 MB while it was read: about 460 bytes per field, and the set was copied
  again when it was built. One message of the transport's 4 MiB limit cost hundreds of MB.
- **Minimal repro**: `UnknownFieldsCostTest.distinctUnknownFieldsCostAFewTimesTheirBytes`, red before the fix.
- **Cause**: the builder kept, for each distinct number, a `LinkedHashMap` entry, a boxed key, a `FieldBuilder` with
  five `ArrayList`s and their arrays, beside the ordered list of raw entries, and `build()` copied both.
- **Fix**: the builder keeps the ordered entries only (one small object each); the view by field number (`asMap`,
  `get`, `equals`, `hashCode`) is built the first time something asks for it. What is written back, and its size, are
  unchanged. No count or byte bound is added: a bound that refuses a message would change what a gateway that
  forwards unknown fields accepts; the cost per field is now a small multiple of its bytes.
## BUG-20270101-208 — champollion-codegen:generate has javac load the annotation processor by name from the project's compile classpath

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-codegen-processor-path)
- **Severity**: low (build integrity: code of a dependency jar runs in the Maven JVM)
- **Module**: `champollion-codegen-maven-plugin` (`GenerateMojo`).
- **Symptom**: a jar of the project's compile classpath that holds a class named
  `io.vidocq.jakartaee.champollion.codegen.apt.JsonbStaticProcessor`, before the genuine one, is the processor the goal
  runs, in the Maven JVM, at `generate-sources`.
- **Minimal repro**: `GenerateMojoProcessorSourceTest`: the goal runs in a child JVM with the plugin in a class
  loader of its own (as Maven loads a plugin) and a look-alike processor first on the project's classpath; red before
  the fix (the look-alike was loaded).
- **Cause**: the goal gave javac `-processor <name>` and the project's classpath as `CLASS_PATH`, and no processor
  path: javac resolves the name in a loader built over the class path.
- **Fix**: the goal gives javac the processor it ships, an instance made from the plugin's own class loader
  (`task.setProcessors`); the project's classpath stays `CLASS_PATH`, for the types the triggers refer to.
## BUG-20270101-201 — JSON-B: a read through a `@JsonbTypeInfo` parent skips the adapter or deserializer the configuration registers for the subtype

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-jsonb-subtype-codec)
- **Severity**: low (the codec is applied when the class is read as itself, and not when it is read as its parent)
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry.subtypeReader`).
- **Symptom**: with `JsonbConfig.withAdapters(new CatFromForm())` for a concrete `Cat` that is a `@JsonbSubtype` of
  `Animal`, `fromJson(json, Cat.class)` goes through the adapter and `fromJson(json, Animal.class)` binds the members of
  `Cat` directly, with its public setters and fields. The same for `withDeserializers`. The write side had been fixed
  (BUG-20261210-117).
- **Minimal repro**: `SubtypeConfiguredCodecTest` (adapter, deserializer, a subtype without codec), red before the fix.
- **Cause**: `subtypeReader` consulted the codecs the class declares by annotation only, not the ones of the
  configuration that `readerFor` applies to the same class.
- **Fix**: `subtypeReader` looks up the configured adapter, then the configured deserializer, of the concrete class
  after the declared ones, and replays the `START_OBJECT` the discriminators came after, as for a declared codec.
  A deserializer reads the value as a stream of events from there (`next()`), as it does for a declared codec: the
  discriminator was already consumed, so `getObject()` is not available to it.
## BUG-20270101-204 — JSON-P: `createDiff` and `createMergeDiff` compare each subtree again at every nesting level

- **Date**: 2027-01-01
- **Status**: FIXED (fix/champollion-diff-single-pass)
- **Severity**: low (availability: CPU as depth times size, for two documents a party controls)
- **Module**: `champollion-jsonp` (`ChampollionJsonPatchDiff`, `ChampollionJsonMergePatch`).
- **Symptom**: two documents that are a chain of 300 nested objects over an array of 2,000 items, differing in its last
  item, cost 600,000 item comparisons instead of 2,000: the whole remaining subtree was compared at each level before
  the diff went one level down.
- **Minimal repro**: `DiffSinglePassTest` (patch diff and merge diff), red before the fix.
- **Cause**: `diffValue` called `equalsByValue` on each pair, then recursed into the same pair, where each member was
  compared in full again.
- **Fix**: a pair of objects or of arrays is compared while it is diffed, and emits nothing where it is equal;
  `equalsByValue` only compares the values that are not containers. `ChampollionJsonMergePatch.diffValue` returns
  `null` for no difference. The patches produced are the same.

## BUG-20261228-91 — Tests: the allocation checks fail when the JIT spends a one-off cost in their measured round

- **Date**: 2026-12-28
- **Status**: FIXED (fix/champollion-allocation-test-under-load)
- **Module**: tests of `champollion-jsonb` (`ToJsonOnStreamTest`, `FromJsonOnStreamTest`) and `champollion-jsonp`
  (`SmallBodyReadingTest`, `Utf8StreamGeneratorTest`); no production code.
- **Symptom**: the pull request build of Vidocq/vidocq#1474, which changed only `vidocq-parent` and so ran every test,
  failed in `ToJsonOnStreamTest.aListOfAHundredTodosOnAStreamAllocatesNoBufferPerCall`: "toJson of 100 todos on a
  stream allocates 5245 bytes per call" (bound 1 024). The same commit passed on the next run.
- **Minimal reproduction**: from the monorepo root, run the whole suite of `champollion-jsonb` in random order,
  `./mvnw -o -pl vidocq-components/vidocq-components-jakartaee/vidocq-components-jakartaee-core/champollion/champollion-jsonb
  -Dsurefire.runOrder=random -Dsurefire.runOrder.random.seed=6 test`, many times. The test alone, the suite in file
  order, and the suite with every CPU of the machine busy all passed.
- **Cause**: each test measures the bytes allocated by 5 000 calls after 2 000 calls of warm-up, once. With a probe that
  printed twelve rounds of 5 000 calls, 26 runs of the suite in random order gave a steady 352 to 456 bytes per call in
  every round but one: the first round of run 26 gave 2 064 bytes, the next 451, then 424. A one-off cost of the JIT
  (a recompilation or a deoptimization, not identified) fell in the only measured round. A buffer allocated per call,
  what the tests guard against, shows in every round.
- **Fix**: the four `bytesPerCall` helpers return the least of five rounds. Not reproduced deterministically: the fix
  rests on the probe's figures above, not on a test that fails before it.

## BUG-20261223-71 — JSON-B: `fromJson` accepts content after the value

- **Date**: 2026-12-23
- **Status**: FIXED (fix/champollion-jsonb-int-range-trailing)
- **Severity**: low (input validation: a malformed body is accepted)
- **Module**: `champollion-jsonb` (`ChampollionJsonb.readValue`).
- **Symptom**: behind a REST resource, `{"postalCode":"80331","weightGrams":1800,"maxDeliveryDays":2}}` (one closing
  brace too many) is read as the record and the request answers 200. Any `fromJson` (String, Reader, InputStream; a
  `@JsonbStatic` record or the runtime binding) reads the first value and ignores what follows it.
- **Minimal repro**: `jsonb.fromJson("1 2", Object.class)` returns `1`.
- **Cause**: in JSON-B, not in JSON-P. `ChampollionJsonParser` refuses content after the root value
  (`Unexpected token after root value`), but only when asked for an event past it, as JSON-P's contract wants: a
  parser may read one value of a longer stream. `ChampollionJsonb.readValue` never asked.
- **Fix**: `readValue` asks the parser for the events left after the value (the rest of a value a reader left unread,
  then the end) and turns the parser's refusal into a `JsonbException`. Whitespace after the value is still accepted;
  the JSON-P parser is unchanged.
- **Verification**: `TrailingContentTest` (runtime: String, Reader, short and long InputStream, any value type; a
  parser still reads the first value of a stream) and `StaticBindingTrailingContentTest` (generated binding): red before
  the fix (16 of 18, 5 of 6), green after.

## BUG-20261223-70 — JSON-B: a number out of an integral type's range is bound with its low-order bits

- **Date**: 2026-12-23
- **Status**: FIXED (fix/champollion-jsonb-int-range-trailing)
- **Severity**: medium (silent corruption of the value bound, from any request body; bounded to that value)
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry`, `JsonbLeaf`, new `IntegralNumbers`), `champollion-codegen-apt`
  (`JsonbStaticProcessor`), `champollion-jsonp` (`ChampollionJsonParser.isExactLong`, internal).
- **Symptom**: `record QuoteInput(String postalCode, int weightGrams, int maxDeliveryDays)`, `@JsonbStatic`, behind a
  REST resource: `{"postalCode":"80331","weightGrams":4294969096,"maxDeliveryDays":2}` (2^32 + 1800) is bound with
  `weightGrams == 1800`, and the request answers 200. The runtime binding does the same, and so do `long` (past 19
  digits), `short`, `byte`, their boxes, `OptionalInt`/`OptionalLong`, the primitive arrays and `@JsonbNumberFormat`
  integral properties; a number with a fraction lost it (`1.5` read as `1`).
- **Minimal repro**: `jsonb.fromJson("{\"weightGrams\":4294969096}", Quote.class).weightGrams == 1800`.
- **Cause**: the readers called `JsonParser.getInt()` / `getLong()`, whose JSON-P contract is the low-order bits of
  `getBigDecimal().intValue()` / `longValue()`, and cast to `short`/`byte`; the generated readers emitted the same
  calls; `@JsonbNumberFormat` converted with `Number.intValue()`.
- **Fix**: `IntegralNumbers` reads the number into the type only when the type holds it exactly, and refuses it with a
  `JsonbException` otherwise (out of range, or a fraction other than zeros; `1.0` and `1e2` are still read). A literal
  of at most 18 integral digits from Champollion's parser takes the `long` it already parses, without a `BigDecimal`;
  anything else goes through `BigDecimal`, whose integral digits are counted before `longValueExact`, so `1e99999`
  costs nothing. The runtime readers, `@JsonbNumberFormat` and the new `JsonbLeaf.intAt`/`longAt`/`shortAt`/`byteAt`,
  which the generated readers now call, all use it. `char` is read from the text of its value, as before (no number is
  narrowed into it). Bindings generated by this release need this runtime or a later one.
- **Verification**: `IntegralRangeTest` (runtime, `JsonbLeaf`) and `StaticBindingIntegralRangeTest` (generated
  bindings, a nested record included): red before the fix (56 of 58, 31 of 32), green after.

## BUG-20261222-02 — APT: with a REST resource in the compilation, a record whose canonical constructor calls a method does not compile

- **Date**: 2026-12-22
- **Status**: FIXED (fix/record-constructor-with-rest-processors)
- **Severity**: high (a validating record is the natural substitute for Bean Validation; any application with a REST resource)
- **Module**: `champollion-codegen-apt` (`ResponseEntities`, run by `RestBindings.reachResponseEntities`).
- **Symptom**: in a module that has a REST resource, a `record` whose compact or explicit canonical constructor calls a
  method (`title.isBlank()`, `title.strip()`, `Objects.requireNonNull(title)`) fails to compile with
  `invalid canonical constructor in record ...: (canonical constructor must not contain explicit constructor invocation)`.
  The record need not be used by the resource. Found by the Spring Boot migration guide pilot (`vidocq create -x
  rest-cassini,config-ravel`, a trivial resource, a record `NewBook`).
- **Minimal repro**: `RecordConstructorCallsCompileTest` (javac, `JsonbStaticProcessor` alone, a one-method resource and
  `record NewBook(String title, int year) { public NewBook { title = title.strip(); } }`). It is wider than the report: a
  call in *any* method of a record that has an explicit canonical constructor fails it, and so does a call in a class
  that nests such a record, or that extends a class of the compilation that does.
- **Cause**: `ResponseEntities.Scanner.visitMethodInvocation` asked `Trees.getElement` for every call of every compiled
  type. `JavacTrees.getElement` attributes the innermost class that holds the tree, and `Attr.attribClass` attributes
  its superclass and its member classes with it. That attribution leaves an implicit `super();` at the head of the body
  of a record's explicit canonical constructor, which `javac` keeps in the next round, where its own record check reads
  it as an explicit constructor invocation. Proof: a processor of ten lines that only calls `Trees.getElement` on the
  calls reproduces it without Champollion; its tree dump of the constructor body is `if (...) ...;` in round 1 and
  `super();,if (...) ...;` in round 2. A record without an explicit canonical constructor (the implicit one), a
  non-canonical constructor (`this(...)`) and a plain class are not affected. Not Cassini, not Vauban (its
  `ConstructorTypeUses` reads annotation values only).
- **Fix**: the scanner asks the compiler only about calls named `ok`, `accepted` or `entity`, and not at all in a type that
  holds, nests or inherits (from the compilation) a record with an explicit canonical constructor
  (`Elements.isCanonicalConstructor` and `getOrigin` = `EXPLICIT`): a note names the type, and the entities it hands to
  a `Response` keep the reflective JSON-B mapping, as with a compiler that has no trees. No public API change.
- **Verification**: `RecordConstructorCallsCompileTest`, red before the fix (the report's record, an explicit canonical
  constructor, a nested record, a record in the resource itself), green after; the same file checks the note, the type
  that extends one with such a record, and that another type of the compilation, and a record without an explicit
  canonical constructor, are still read for their entities. The whole `champollion-codegen-apt` module: 204 tests green.
- **Not verified**: the entity of a `Response` given in a type that holds such a record (the common case: a resource
  with its DTO record nested in it) is no longer bound statically. Reading it needs the compiler to attribute the type
  without leaving the `super();`, which the tree API does not offer. Whether a later JDK fixes the javac side is not known
  (checked on JDK 25).

---

## BUG-20261219-36 — JSON-P: the diff of two documents copies the whole pointer of a value into each of its children

- **Date**: 2026-12-19
- **Status**: FIXED (branch `fix/champollion-json-patch-cost`).
- **Module**: `champollion-jsonp` (`ChampollionJsonPatchDiff`, `PointerPath`, `ChampollionJsonString`).
- **Symptom**: `Json.createDiff` took memory and time of the length of a pointer times the number of values under
  it: a key of a million characters over an array of a hundred thousand values made a hundred thousand copies of the
  key, one per operation emitted, and one more built then dropped for each value that was equal.
- **Minimal reproduction**: `PatchDiffCostTest.aLongKeyIsNotCopiedIntoThePointerOfEachChild` and
  `equalValuesUnderALongKeyCostNothingMoreThanTheKey`: a key of 100,000 characters over arrays of 5,000 and 20,000
  values; about 500,000,000 and 2,000,000,000 characters copied with a pointer that is a text.
- **Cause**: `diffObject` and `diffArray` built the pointer of each child as `pointer + "/" + token`, a new `String`
  holding the whole pointer of the parent, and each emitted operation kept its own as its `path`.
- **Fix**: a pointer is a `PointerPath`, the link of the pointer of its parent and one escaped token, which is the
  `path` of the operation and a `JsonString`: its text is written when it is read, and not kept. The children of a
  value share its link, and an operation costs one link. `ChampollionJsonString` now equals any `JsonString` of the
  same text, as `JsonString.equals` says, so that the paths compare with the strings of a patch read from a text, in
  both directions. The operations, their order and the text of their paths are unchanged.
- **Verification**: the tests above, red with a pointer that writes its text when it is made, green with the link;
  `PatchDiffCostTest.theOperationsAreThoseOfRfc6902` and `theDiffOfRandomDocumentsIsTheEagerOnes` (the diff of 5,000
  random documents, with keys that hold `/` and `~`, equals what the eager algorithm gives, the text of the patch and
  its hash code included, and applies to the target); `aPathIsAStringLikeAnyOther`.

---

## BUG-20261219-35 — JSON-P: a JSON Patch that adds to or removes from the front of a wide array moves the whole array each time

- **Date**: 2026-12-19
- **Status**: FIXED (branch `fix/champollion-json-patch-cost`).
- **Module**: `champollion-jsonp` (`ChampollionJsonArray.draftOf`, `ChunkedItems`).
- **Symptom**: a patch of `N` `add` or `remove` operations at a low index of an array of `W` items cost `N` times `W`
  reference moves, whatever the number of copies of the array: a patch of a few hundred kilobytes that inserts at
  `/x/0` over and over, or removes `/x/0` from a wide array of the document, held a CPU for tens of seconds.
- **Minimal reproduction**: `PatchArrayShiftTest.insertsAtTheFrontOfAWideArrayDoNotMoveItAll` and
  `removesAtTheFrontOfAWideArrayDoNotMoveItAll`: 5,000 operations at index 0 of an array of 100,000 values; about
  500,000,000 references moved before the fix (the count of a draft made of one chunk, as the `ArrayList` was).
- **Cause**: the copy of an array that a patch changes in place (BUG-20261210-65) was an `ArrayList`, whose `add(index)`
  and `remove(index)` move every item after the index.
- **Fix**: the copy holds its items in a `ChunkedItems`, a list of chunks of 1,024 items at most: an insertion or a
  removal moves the items of one chunk, and steps over the chunks before it, which the chunk last read or changed
  shortens for a walk of the list. A chunk that grows past the limit splits in two, one that empties is dropped.
  The arrays the patch returns are the immutable ones as before.
- **Verification**: the tests above, red with the chunk size raised to the width of the array and green with the
  chunks; `ChunkedItemsTest` (a random sequence of insertions, removals, replacements and reads gives what an
  `ArrayList` gives, at several chunk sizes); `PatchArrayShiftTest.aPatchOverWideArraysAppliesAsItsOperationsOneByOne`
  (random patches over arrays wider than a chunk give what their operations give one by one through the public pointer).

---

## BUG-20261219-34 — JSON-P: a JSON Patch walks a wide container again each time its only deepest child leaves

- **Date**: 2026-12-19
- **Status**: FIXED (branch `fix/champollion-json-patch-cost`).
- **Module**: `champollion-jsonp` (`PatchLimits.KnownLevels`).
- **Symptom**: a patch that takes the only nested value out of a wide array, puts it back, and moves the array one
  level down and back walks every item of the array again at each round, for the nesting check: the cost of a patch
  grows with its number of rounds times the width of the array.
- **Minimal reproduction**: `PatchCostTest.aWideContainerWhoseOnlyDeepestChildLeavesIsNotWalkedAgain`: an array of
  10,000 values and one nested array, 200 rounds of `move /w/10000 -> /w/-`, `move /w -> /a/w`, `move /a/w -> /w`;
  2,000,000 values visited before the fix.
- **Cause**: the levels kept for a container tell how many of its children are as deep as it allows. When the last of
  them left, the levels could not be told and were forgotten (BUG-20261211-33 kept them only while another child was as
  deep), so the next check walked the container again.
- **Fix**: when that count runs out, the container is counted once and keeps the number of its children at each
  level. Each later change moves one child from a level to another in that count, and the levels are read off it
  without a walk. The levels kept are the same as those counted afresh.
- **Verification**: the test above, red before the fix; `PatchCostTest.theLevelsOfAWideContainerFollowItsChildrenWhenTheyLeaveOneByOne`
  (levels checked against a count made afresh after each change) and the random patches of `PatchCostTest` and
  `PatchNestingLimitTest`, which check the nesting decisions and the levels kept after each operation.

---

## BUG-20261219-33 — Protobuf: serialising a nested message measures every subtree again at each level

- **Date**: 2026-12-19
- **Status**: FIXED (branch `fix/champollion-protobuf-jsonb-accessors`).
- **Module**: `champollion-protobuf` (`RuntimeBinding`, `Protobuf.toByteArray`).
- **Symptom**: the cost of writing a message grows with its depth times its size: a message at depth `d` is measured
  for the buffer, then again by each of the `d` messages above it for their length prefix, and a text at the bottom
  of the chain is encoded to UTF-8 `d` times to learn its length. A deeply nested message, or a `google.protobuf.Any`
  that holds one, is written far slower than its size says.
- **Minimal reproduction**: `NestedSizeMemoTest` (`champollion-protobuf`): a chain of 40 messages with a text at the
  bottom; the accessor of the text is read once to measure and once to write (it was read once per level).
- **Cause**: `computeMessageSize` kept nothing, and `writeScalarNoTag` and `writeScalarTyped` call it on the nested
  message before they write it, which calls it again for its own nested messages.
- **Fix**: each call that measures or writes (`toByteArray`, `writeTo`, `getSerializedSize`) keeps an identity map of
  the sizes of the messages it has measured, as protobuf-java memoises the size of a message. `toByteArray` shares it
  between the measure for its buffer and the write. The bytes written are unchanged.
- **Verification**: the test above, red before the fix and green after it; the 537 tests of `champollion-protobuf`
  green.

---

## BUG-20261219-32 — JSON-B: `@JsonbTransient` or `transient` on a field named `SSN`, `PIN`, `URL` does not hide its accessors

- **Date**: 2026-12-19
- **Status**: FIXED (branch `fix/champollion-protobuf-jsonb-accessors`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`).
- **Symptom**: with `@JsonbTransient private String SSN;` (or `transient`) and public `getSSN`/`setSSN`, the property
  stays visible under the JSON name `sSN`: `fromJson("{\"sSN\":\"x\"}")` calls `setSSN`, and `toJson` writes the
  value. Same for any field whose name starts with two capitals (`PIN`, `URL`, `ADMIN`).
- **Minimal reproduction**: `TransientCapitalsFieldTest` (`champollion-jsonb`): a bean with a `@JsonbTransient` field
  `SSN` and `transient` fields `PIN` and `URL`, each with a public getter and setter; it reads `sSN`, `pIN` and
  `uRL` and writes the bean.
- **Cause**: the property name of an accessor is its name with the first letter lower-cased (`getSSN` gives `sSN`),
  and the field was looked up by that name: `getDeclaredField("sSN")` finds nothing, so the field was never taken for
  the one of the property. The java.beans rule keeps `SSN` when the first two letters are capitals.
- **Fix**: `findFieldByName`, now one method shared by the two registries, also looks for the field the java.beans rule
  pairs with the name when the name has a lower-case first letter and an upper-case second one. The JSON name of a
  property that stays visible is unchanged.
- **Verification**: the test above, red before the fix and green after it; the 573 tests of `champollion-jsonb` green.
  The bindings generated for `@JsonbStatic` types were not examined here.

---

## BUG-20261219-31 — Protobuf: each unknown group that is kept allocates a 4 KiB encoder buffer

- **Date**: 2026-12-19
- **Status**: FIXED (branch `fix/champollion-protobuf-jsonb-accessors`).
- **Module**: `champollion-protobuf` (`CodedInputStream.skipGroup`).
- **Symptom**: parsing a message that keeps its unknown fields (an `UnknownFieldSet unknownFields` component) allocates
  a 4 KiB buffer for each unknown group, whatever its size: a group of two bytes on the wire (`7B 7C`) costs
  about two thousand times its size, and a request body made of such groups allocates gigabytes in short-lived
  garbage.
- **Minimal reproduction**: `UnknownGroupAllocationTest` (`champollion-protobuf`): 2,000 empty groups skipped into an
  `UnknownFieldSet.Builder`, from an array and from a stream; the bytes allocated by the thread, per group, must stay
  under 1 KiB.
- **Cause**: `skipGroup` created a `ByteArrayOutputStream` and a `CodedOutputStream` over it (a `byte[4096]` buffer)
  for every group it recorded.
- **Fix**: the stream keeps one such pair, created at the first recorded group, with a 64-byte buffer, and resets it
  at each group: groups are skipped one at a time, never inside one another, so a group costs what it holds.
- **Verification**: the test above, red before the fix and green after it; `UnknownGroupTest`, `UnknownFieldSetTest`
  and `CodedInputStreamTest` unchanged and green.

---

## BUG-20261216-04 — JSON-B: a `float`, a `null` into a primitive and `@JsonbPropertyOrder` on a record

- **Date**: 2026-12-16
- **Status**: FIXED (branch `fix/champollion-parity-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`), `champollion-codegen-apt`
  (`JsonbStaticProcessor`).
- **Symptom**: three differences between the binding generated for a `@JsonbStatic` record and the reflective
  runtime, left by BUG-20261215-11. (1) `record R(float f, List<Float> l, Optional<Float> o, Map<String, Float> m)`
  with `0.1f`: the runtime wrote `0.1`, the binding `0.10000000149011612` everywhere; the runtime itself wrote a
  `float[]` widened the same way (`[0.10000000149011612]`, and `-0.0` where a `Float` gave `0.0`), through
  `toJson` and through the REST bindings, which use its writers. (2) `{"i":null}` read into an `int` component: the
  binding set `0`, the runtime failed with a `JsonbException` wrapping a `NullPointerException` for a record or a
  `@JsonbCreator`, a `JsonbException` about an argument mismatch for a setter, and a bare
  `IllegalArgumentException` for a field. (3) `@JsonbPropertyOrder({"b", "a"})` on
  `record R(String a, @JsonbProperty("bb") String b)` wrote `{"a":…,"bb":…}` in both: the names were matched against
  the JSON names only, where the JSON-B API says they are the Java names.
- **Minimal reproduction**: `StaticRecordComponentParityTest.aFloatEverywhereItAppears`,
  `floatsOfEveryMagnitude`, `aNullForAPrimitiveComponent`, `aPropertyOrderByJavaName`,
  `aPropertyOrderWhereAJavaNameIsTheJsonNameOfAnother` (`champollion-codegen-apt`); `FloatWritingTest`,
  `NullIntoPrimitiveTest`, `RecordCustomisationsTest.aPropertyOrderOnARecordNamesAComponentByItsJavaName`
  (`champollion-jsonb`).
- **Cause**: (1) the processor emitted `g.write((double) f)` and `g.write(x.doubleValue())` for a `float` and a
  `Float`, where the runtime writes `new BigDecimal(Float.toString(f))`; the runtime's `float[]` writer called
  `g.write(float)`, which widens to `double`. (2) the generated reader skipped a `null` for a primitive component
  and kept its default; the runtime passed the `null` on to the constructor, the setter or the field, which failed
  each in its own way. (3) `applyRecordPropertyOrder` and `JsonbStaticProcessor.writeOrder` compared the JSON names.
- **Fix**: (1) a `float` is written as the decimal value `Float.toString` gives, written as a `BigDecimal` (so
  `1e10f` gives `1.0E+10`, `1e-5f` gives `0.000010`, `16777216f` gives `16777216`, `-0.0f` gives `0.0`), by the
  runtime (also the elements of a `float[]`, `RuntimeBindingRegistry.floatNumber`) and by the generated binding (a
  `float` component, and a `Float` in a `List`, an `Optional` or a `Map`). A `NaN` or an infinite `float` is refused
  by both with the `NumberFormatException` the generator throws for a `double` one ("JSON does not allow NaN or
  Infinity"), where the `BigDecimal` constructor failed with "Character N is neither a decimal digit…". A `double`
  keeps its `Double.toString` form (`1.0E10`, `1.0E-5`, `-0.0`). (2) a JSON `null` read
  into a primitive is refused with `JsonbException("null for the primitive property <JSON name>")`, the message the
  REST bindings already gave, by the runtime (`RuntimeReadRegistry.refusingNull`, on record components,
  `@JsonbCreator` parameters, setters and fields, those set after a creator and those a visibility strategy shows)
  and by the generated binding; an absent property keeps its default value, and a `null` into a boxed type stays
  `null`. (3) on a record, each name is matched against the JSON names first, as on a class, then against the Java
  names, in the runtime and in the binding.
- **Behaviour change**: a `float[]` is written `[0.1]` instead of `[0.10000000149011612]`, and as a `BigDecimal`:
  `-0.0f` in it is written `0.0`, as a `Float` already was, so the sign of a negative zero is lost where it was
  kept; `1e10f` is written `1.0E+10` where it was `1.0E10`. A `NaN` or an infinite `float` fails with "JSON does
  not allow NaN or Infinity". A `null` for a primitive fails with the message above, where its exception type
  and message varied. A record's `@JsonbPropertyOrder` that names a renamed component by its Java name now puts it
  first.
- **Not done**: on a class, `@JsonbPropertyOrder` still matches the JSON names, then the names the naming strategy
  turns into JSON names: the Java name of a property renamed by `@JsonbProperty` is not recognised there. A
  `float` `-0.0f` is written `0.0` everywhere (a `BigDecimal` has no negative zero) and reads back as `0.0f`; a
  `double` `-0.0` keeps its sign.

## BUG-20261215-11 — APT: a `@JsonbStatic` binding writes a record component otherwise than the runtime

- **Date**: 2026-12-15
- **Status**: FIXED (branch `fix/champollion-jsonb-static-binding`).
- **Module**: `champollion-codegen-apt` (`JsonbStaticProcessor`, `RestBindings.nillable`).
- **Symptom**: for the same record, the binding generated for `@JsonbStatic` and the reflective runtime wrote
  different JSON. `record R(@JsonbProperty(nillable = true) String note)` with a null note: the runtime wrote
  `{"note":null}`, the binding `{}`; the same with `@JsonbProperty(nillable = true)` on the accessor, with
  `@JsonbNillable` on the record type or on its package, and with a `@JsonbNillable` `Optional` that is empty or null.
  `@JsonbNillable(false)` on a component: the runtime left the null out, the binding wrote `{"note":null}`. A
  `@JsonbNumberFormat("#0.00")` on the record type, on its package, or on the interface method a component's accessor
  implements: the runtime wrote `{"price":"1.50"}`, the binding `{"price":1.5}`, and the binding could not read back
  what the runtime wrote. `@JsonbPropertyOrder({"c", "renamed"})` on the record: the runtime wrote those first, the
  binding the declaration order. A record that carries `@JsonbTypeInfo` or implements an interface that does: the
  runtime wrote the discriminator (`{"@t":"dog","name":"Rex"}`), the binding `{"name":"Rex"}`. Generated bindings
  are picked up through `ServiceLoader` with no further step, so the output of an application changed with the
  processor on its path.
- **Minimal reproduction**: `StaticRecordComponentParityTest` (each record written by the reflective runtime, the
  same sources compiled without the processor, and by its binding),
  `JsonbStaticProcessorDiagnosticsTest.a_number_format_a_component_takes_from_its_interface_its_record_or_its_package_is_a_compile_error`,
  `JsonbStaticProcessorDiagnosticsTest.a_record_under_a_type_info_is_a_compile_error`.
- **Cause**: `JsonbStaticProcessor.isJsonbNillable` only asked whether `@JsonbNillable` was present on the component,
  its accessor or its field: it read neither its value, nor `@JsonbProperty.nillable`, nor the record type and its
  package, which the runtime (`RuntimeBindingRegistry.computeNillable`) reads in that order; an `Optional` component
  was never written null. `componentCodec` looked for `@JsonbNumberFormat` on the component, its accessor and its
  field, where the runtime also takes it from the interface method the accessor implements, the record and its
  package (`RuntimeBindingRegistry.annotatedMember`, `formatAnnotation`). The processor read neither
  `@JsonbPropertyOrder` nor `@JsonbTypeInfo` on a `@JsonbStatic` record.
- **Fix**: the binding takes a component's nillability from `RestBindings.nillable`, the rule the REST bindings
  already follow (the accessor, then the field: `@JsonbNillable` and its value, or `@JsonbProperty(nillable = true)`;
  else `@JsonbNillable` on the record, else on its package), and writes `null` for a nillable empty or null
  `Optional`. A number component that takes a `@JsonbNumberFormat` from the interface method its accessor implements,
  from the record or from its package is a compile error naming the record, the component and where the format comes
  from, as one on the component already was (BUG-20261212-37). The binding writes the components in the runtime's
  order (`RuntimeBindingRegistry.applyRecordPropertyOrder`): the JSON names `@JsonbPropertyOrder` lists, in its order,
  then the others as declared. A `@JsonbStatic` record that carries `@JsonbTypeInfo`, or implements an interface that
  does at any depth, is a compile error naming the record and the interface.
- **Behaviour change**: the output of such `@JsonbStatic` records is now the runtime's. A `@JsonbStatic` record with
  a number component under a record, package or interface `@JsonbNumberFormat`, or under a `@JsonbTypeInfo`, no
  longer compiles: remove `@JsonbStatic` to keep the runtime mapping. A format on a record without a number component
  still compiles. Every refusal names the record by its qualified name.
- **Not done**: `@JsonbPropertyOrder` was matched against JSON names only, a `float` was written widened to
  `double` by the binding, and `{"i":null}` read into an `int` component set `0` in the binding where the runtime
  failed: fixed by BUG-20261216-04.

## BUG-20261212-35 — JSON-B: a `@JsonbTypeInfo` alias turns the type requested into a sibling subtype

- **Date**: 2026-12-12
- **Status**: FIXED (branch `fix/champollion-polymorphic-requested-type`).
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry.polymorphicReader`).
- **Symptom**: with `Dog` and `Cat` both listed by the `@JsonbTypeInfo` of `Animal`,
  `fromJson("{\"@t\":\"cat\"}", Dog.class)` returned a `Cat`: the payload chose a class the caller did not ask for,
  and the caller's `Dog` variable held a `Cat` (a `ClassCastException` later, or code that trusted the type run on
  another one). The same held for a property, an element of a collection, an array or a map typed `Dog`, and for an
  intermediate type (`Mammal` read a `Bird`).
- **Minimal reproduction**: `PolymorphicRequestedTypeTest.aLeafRefusesTheAliasOfASibling`.
- **Cause**: the reader of any type below a `@JsonbTypeInfo` reads the aliases of the top of the chain and builds the
  class the alias names; nothing compared that class with the type requested.
- **Fix**: once the discriminators name the class, the reader refuses it with a `JsonbException` naming both classes
  unless the type requested is assignable from it. The root accepts every subtype it lists; an intermediate class or
  interface, or a leaf, only the subtypes assignable to it; a generic type is checked by its raw class, as it is
  read; a `Class` given as a `Type` takes the same path. The bindings generated at build (`@JsonbStatic` and REST)
  already refused it: a record subtype checks its own alias, and a base binding is only generated for the top of a
  single-level hierarchy (`RestBindingsCustomisationsTest` now covers the leaf).
- **Behaviour change**: a payload whose alias names a class that is not the type requested, nor a subtype of it, is
  refused where it was read into that class.
- **Tests**: `PolymorphicRequestedTypeTest` (siblings, intermediate abstract class, intermediate interface, leaf,
  root unchanged, record subtypes, `Type` target, `List`, array, `Map` and record member).

## BUG-20261212-36 — JSON-B: a class read through a `@JsonbCreator` sets the members a visibility strategy hides

- **Date**: 2026-12-12
- **Status**: FIXED (branch `fix/champollion-creator-visibility`).
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry.discoverExtraWriters`).
- **Symptom**: under a `PropertyVisibilityStrategy` that hides setters (from `JsonbConfig` or `@JsonbVisibility`), a
  plain bean leaves `{"role":"admin"}` unread, but a class read through a `@JsonbCreator` gets `role = "admin"` from
  its public setter after the creator. A public field the strategy hides was set too, and a private field it shows
  was left unset.
- **Minimal reproduction**: `CreatorVisibilityStrategyTest.a_creator_type_does_not_apply_a_setter_the_strategy_hides`
  (`@JsonbCreator CreatedAccount(@JsonbProperty("name") String name)` with a public `setRole`, read with a strategy
  that hides setters and fields).
- **Cause**: the setters and public fields applied after a creator came from `discoverExtraWriters`, which applied
  the hidden properties of the plain reader (transient, static, `@JsonbTransient`, non-public setters) but not
  `applyVisibility`, the step of the plain reader that offers each writer to the strategy and adds the non-public
  fields it shows.
- **Fix**: `discoverExtraWriters` calls `applyVisibility` on its writers, as `beanWriters` does, then drops any
  writer whose JSON name is a creator parameter (a non-public field the strategy shows under that name is left to
  the creator).
- **Behaviour change**: under a visibility strategy, a class read through a `@JsonbCreator` sets after its creator
  exactly what a bean without creator would read, less the creator parameters: a setter is applied when the strategy
  shows the setter or its field, a public field when it shows the field, and a non-public, non-final instance field
  it shows is set. Without a strategy nothing changes.
- **Generated bindings**: no gap. `@JsonbStatic` covers records only, which have no `@JsonbCreator`; `RestBindings`
  leaves to the runtime a class whose hierarchy or package carries `@JsonbVisibility`, and a `Jsonb` whose
  configuration sets a visibility strategy does not use generated bindings.
- **Tests**: `CreatorVisibilityStrategyTest` (8), 4 red before the fix: a setter hidden by the configured strategy,
  a setter hidden by `@JsonbVisibility`, a public field hidden, a private field shown. The others guard the plain
  bean, a setter whose field the strategy shows, a creator parameter's private field left to the creator, and the
  behaviour without a strategy. `InheritedTransientTest` (transient getter or field, `@JsonbTransient` override after
  a creator) stays green.

## BUG-20261212-37 — JSON-B: the serializer or deserializer of a record component is never called

- **Date**: 2026-12-12
- **Status**: FIXED (branch `fix/champollion-record-transient-field`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry.componentWriter`, `RuntimeReadRegistry.componentReaders`),
  `champollion-codegen-apt` (`JsonbStaticProcessor`).
- **Symptom**: `record Card(@JsonbTypeSerializer(Mask.class) String pan)` wrote `{"pan":"4111..."}`: the masking
  serializer never ran, nor a `@JsonbTypeDeserializer` on a component, whatever the accessor. The same annotation on
  a field or a getter of a class is called. The binding generated for the types a JAX-RS resource exchanges left
  such a record to the runtime ("which the runtime does not call"), so it was ignored there too. A `@JsonbStatic`
  binding ignored them as well, and also a component's `@JsonbTypeAdapter` and the `@JsonbNumberFormat` of a number
  component, which the runtime applies: it wrote the raw value, a masked card number in clear; generated bindings are
  picked up through `ServiceLoader` with no further step.
- **Minimal reproduction**: `RecordExplicitAccessorTest.aComponentsSerializerAndDeserializerAreCalled`,
  `RecordExplicitAccessorBindingsTest.aComponentWithASerializerKeepsTheRuntimeWhichCallsIt`,
  `JsonbStaticProcessorDiagnosticsTest.a_component_with_an_adapter_a_serializer_or_a_number_format_is_a_compile_error`.
- **Cause**: the writer of a component tried its adapter and its formats, not its serializer; its reader, its
  adapter and its formats, not its deserializer. `JsonbStaticProcessor` reads no codec or number format on a
  component.
- **Fix**: a component's writer tries `@JsonbTypeSerializer` after the adapter, its reader `@JsonbTypeDeserializer`
  after the adapter, on the accessor or the field, as for a getter or a field (`customSerializerWriter`,
  `customDeserializerReader`). A `@JsonbStatic` record whose component (not transient) carries `@JsonbTypeAdapter`,
  `@JsonbTypeSerializer`, `@JsonbTypeDeserializer`, or `@JsonbNumberFormat` on a number, on the component, its
  accessor or its field, is a compile error naming the record, the component and the annotation, as a record that
  declares a codec itself (BUG-20261210-26). A `@JsonbNumberFormat` on a component that is no number, or a
  `@JsonbDateFormat` (no type a `@JsonbStatic` binding maps is a date), still compiles: the runtime ignores them too.
- **Behaviour change**: a component's serializer and deserializer now run. A `@JsonbStatic` record carrying one of
  these annotations on a component no longer compiles: remove `@JsonbStatic` to keep the runtime mapping. The REST
  binding still leaves a component with a serializer or a deserializer to the runtime, which now calls it.
- **Still open**: a `@JsonbNumberFormat` or `@JsonbNillable` on the record type or its package, which the runtime
  applies to the components, is neither applied nor refused by a `@JsonbStatic` binding (seen in
  `JsonbStaticProcessor`, not reproduced by a test). Fixed by BUG-20261215-11.

## BUG-20261212-34 — JSON-B: a record that declares its accessor loses the `@JsonbTransient` of its component

- **Date**: 2026-12-12
- **Status**: FIXED (branch `fix/champollion-record-transient-field`) for `@JsonbTransient`, `@JsonbProperty`,
  `@JsonbTypeAdapter` and `@JsonbNillable`; the component annotations a `@JsonbStatic` binding cannot apply are refused
  at compile time (BUG-20261212-37).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`), `champollion-codegen-apt`
  (`JsonbStaticProcessor`, `RestBindings`).
- **Symptom**: `record Account(String login, @JsonbTransient String hash)` that declares `public String hash()`
  itself: `toJson(new Account("a", "secret"))` gave `{"login":"a","hash":"secret"}`, and
  `fromJson("{\"login\":\"a\",\"hash\":\"x\"}", Account.class)` read `hash` as `"x"`. The binding generated for a
  `@JsonbStatic` record, and the one generated for a record a JAX-RS resource exchanges, wrote and read it too. The
  same record with the accessor the compiler writes hid the component. A component that holds a secret was exposed
  as soon as its record declared the accessor, for a defensive copy or a Javadoc.
- **Minimal reproduction**: `RecordExplicitAccessorTest` (`champollion-jsonb`, runtime write and read),
  `RecordExplicitAccessorBindingsTest` (`champollion-codegen-apt`, both generated bindings).
- **Cause**: an annotation written on a record component lands on the elements it applies to (JLS 8.10.3).
  `@JsonbTransient` applies to fields and methods, not to record components: it lands on the private field and on
  the accessor the compiler writes, and only on the field when the record declares the accessor. The runtime
  (`RuntimeBindingRegistry.isJsonbTransient`, which `RuntimeReadRegistry` calls), `JsonbStaticProcessor.isJsonbTransient`
  and `RestBindings.componentProperty` looked at the component and its accessor only. `@JsonbProperty` (runtime and
  both bindings), `@JsonbTypeAdapter` (runtime and REST binding) and `@JsonbNillable` (`@JsonbStatic` binding) had the
  same gap; `@JsonbDateFormat`, `@JsonbNumberFormat` and `@JsonbNillable` elsewhere already looked at the field.
- **Fix**: the annotations of a component are looked for on its accessor, its field, then the component, in one
  place per model: `RuntimeBindingRegistry.componentMembers` (reflection, shared by the write and read registries)
  and `RestBindings.componentMembers` (annotation processing, shared by both processors). An annotation the accessor
  declares wins over the component's: `@JsonbProperty("a")` on the accessor and `@JsonbProperty("b")` on the
  component name the property `a` in the runtime and in both bindings, as a getter's name wins over its field's. The
  REST binding takes the component's adapter from the accessor or the field, as the runtime now does.
- **Tests**: also `theAccessorsNameWinsOverTheComponents` and `aCompactConstructorKeepsTheComponentTransient`
  (runtime), `theAccessorsNameWinsInTheRuntimeAndBothBindings` and
  `aCompactConstructorKeepsTheComponentTransientInBothBindings` (bindings) guard that order and a record with a
  compact constructor.
- **Behaviour change**: on such a record, a transient component is no longer written nor read, a renamed or adapted
  one is written and read under its name and through its adapter, and a `@JsonbNillable` one is written `null` by a
  `@JsonbStatic` binding, as the runtime wrote it.

## BUG-20261211-33 — JSON-P: a JSON Patch walks a wide array again when one of its deepest items gets shallower

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-side`) for the walk; the shift in the middle of an array is left as it is
  (below).
- **Module**: `champollion-jsonp` (`PatchLimits.KnownLevels`, `PatchLimits.levels`).
- **Symptom**: 5,000 rounds of `remove /big/<i>/0`, `move /big` to `/c/big` and back, on an array of 100,000 items
  `[[i],i]`, took 10 to 15 s (BENCH-20261211-02): each round cost the width of the array.
- **Minimal reproduction**: `PatchCostTest.aWideContainerWhoseDeepestChildGetsShallowerIsNotWalkedAgain` (200
  rounds over 10,300 items: 2,000,000 values visited, 10,000 now).
- **Cause**: the levels kept for a container changed in place (BUG-20261210-65) were dropped when the child taken
  out, or the child that got shallower, was among the deepest: nothing told whether another child was as deep. The
  remove dropped the levels of the item, then of the array, and the next move one level down, which checks the
  nesting of what it moves, walked the array whole.
- **Fix**: each entry of `KnownLevels` carries, with the levels of a container, a lower bound on the number of its
  children that make them (those one level less, or more under the cap), counted when a walk completes the
  container. A change takes the child out with its levels before (the bound drops by one when it was among the
  deepest, or may have been) and puts it back with its levels after (a deeper child raises the levels and is the only
  one to make them; one as deep adds one to the bound). The levels stay while the bound is above zero, and are
  dropped, as before, once it reaches zero. A child whose levels after the change cannot be told, but did not rise
  (one whose deepest child left), no longer drops the levels of its parent. The bound is a lower bound, never more
  than the children that make the levels: an entry kept wrong would let a patch nest the document past the limit.
- **Tests**: `theLevelsKeptAfterEachOperationAreTheLevelsCountedAfresh` applies 20,000 random patches operation by
  operation (`ChampollionJsonPatch.applyOne`, package-private for it) under limits of 3 to 8 levels, and checks after
  each operation, for each container of the document whose levels are kept, that they are its levels counted afresh
  and that the bound is no more than the children that make them; it catches a bound off by one either way, which a
  mutation run confirmed. `theNestingChecksOfAPatchMatchLevelsCountedAfresh` checks 20,000 random patches against
  their operations applied one by one, each nesting check made on levels counted afresh: same refusals.
  `aPatchAppliesAsItsOperationsOneByOne` (10,000 random patches) stays green.
- **Still costs its width**: a container whose last known deepest child gets shallower is walked again when a check
  next needs its levels: alternating that change with a move one level down of a wide container that has a single
  deepest child still costs its width per round. Inserting into, or removing from, the middle of a wide array moves
  the items after it (`ArrayList`): 10,000 such operations take about 60 ms on 100,000 values and about 0.6 s on
  1,000,000 (BENCH-20261211-02), linear in the width per operation. A gap buffer or a persistent list inside the
  drafts would remove the shift, but every draft operation, the freeze and the levels walk read the drafts as lists:
  that change touches all of them for a memory move of a few microseconds per operation, so it is not done.

## BUG-20261211-32 — JSON-B: a codec that swallows its refusal ends the write in a JsonGenerationException that does not name it

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-side`): the failure carries the refusal; it stays a
  `JsonGenerationException` (below).
- **Module**: `champollion-jsonb` (`CodecCalls.withRefusal`, `ChampollionJsonb.toJson`).
- **Symptom**: a serializer that hands its instance back and catches the `JsonbException` of BUG-20261210-165 wrote
  nothing, or half a value; the generator then failed on the incomplete document, at its close, and `toJson` threw
  a `JsonGenerationException` ("Generating incomplete JSON") that said nothing of the codec refused.
- **Minimal reproduction**: `SelfHoldingCodecValueTest.aCodecThatSwallowsTheRefusalIsRefusedAtOnceAfterIt`.
- **Cause**: the refusal was thrown and caught inside the codec; the failure that ended the write came later, from
  the generator.
- **Fix**: `CodecCalls` keeps the message of the first refusal of the `toJson`. Each `toJson` (to a `Writer` or an
  `OutputStream`) catches a `JsonGenerationException`, the generator's close included, and, when a codec was refused
  in that `toJson`, adds to it, as a suppressed exception, a `JsonbException` with the refusal's message (codec and
  class named), then throws it. A generator failure with no refusal before it is thrown as it is
  (`aSerializerThatWritesNothingFailsOnTheGenerator`), and a codec that catches the refusal and writes a complete
  value in its place is written (`aCodecThatRecoversFromTheRefusalIsWritten`).
- **Found in review**: the first version threw, after any refusal, a `JsonbException` blaming the codec refused
  ("it went on after the refusal, and left the JSON incomplete"). A codec that recovered from its refusal with a
  complete value, then another serializer that broke the generator on its own, ended in that `JsonbException`, of
  another type and blaming the wrong codec (`aGeneratorFailureAfterARecoveredRefusalIsTheGenerators`). Nothing tells
  the codec that left the document incomplete from one that recovered: the generator API does not say what a codec
  wrote. The failure now keeps the generator's type and message in both cases, with the refusal attached.

## BUG-20261211-31 — JSON-B codegen: a generated binding does not guard the codecs of its properties

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-side`).
- **Module**: `champollion-codegen-apt` (`RestBindingEmitter`), `champollion-jsonb` (`spi.JsonbCodecCalls`).
- **Symptom**: the guard of BUG-20261210-165 runs around the codecs the runtime calls, not around those a binding
  generated for a type a JAX-RS resource exchanges calls itself. A property `@JsonbTypeSerializer` that hands its
  value back inside a list (`ctx.serialize(List.of(value), g)`), or a property `@JsonbTypeAdapter` whose
  `adaptToJson` returns `Map.of("w", value)`, on a type with a generated binding, met the same instance again at each
  level until the stack overflowed: the write ended in the `JsonbException` "JSON nested too deeply" of
  BUG-20261206-109, where the runtime refuses the codec, by name, after 8 levels. Not a crash, low severity.
- **Minimal reproduction**: `SelfHoldingCodecBindingsTest` (`champollion-codegen-apt`): a bean whose getter
  `getSelf()` returns `this`, written by such a serializer, or by such an adapter.
- **Cause**: `RestBindingEmitter.writeMapped` emitted `adaptToJson(v)` and `.get().serialize(v, g, ctx)` directly.
- **Fix**: the generated code opens the guard before the codec and closes it in a `finally` once the value the codec
  makes is written, through the new public `io.vidocq.champollion.jsonb.spi.JsonbCodecCalls` (`enter`/`exit`, the
  `CodecCalls` of the runtime; the field of the codec's supplier stands for the codec, as the runtime's supplier
  does). A chain of distinct instances written by a property serializer is still written as by the runtime.
- **Compatibility**: a binding generated by this processor calls `JsonbCodecCalls`, so it needs a runtime of this
  version or later, as every generated binding needs a runtime at least as recent as its processor. A binding
  generated by an earlier processor runs unchanged on this runtime, unguarded as before.

## BUG-20261210-165 — JSON-B: a codec that hands back a value holding the instance it writes recurses until the stack overflows

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-leftovers-2`).
- **Module**: `champollion-jsonb` (`CodecCalls`, `RuntimeBindingRegistry`, `ChampollionJsonb.writeValue`).
- **Symptom**: the open points of BUG-20261210-103: a serializer registered with `JsonbConfig.withSerializers` that
  calls `ctx.serialize(value, g)` or `ctx.serialize(List.of(value), g)`, an adapter (configured or `@JsonbTypeAdapter`
  on the type) whose `adaptToJson` returns `Map.of("w", value)`, and a `@JsonbTypeSerializer` that hands its value
  back inside another value, met the same instance again at each level until the stack overflowed; the write ended in
  the `JsonbException` "JSON nested too deeply" of BUG-20261206-109, on every stack size, after a
  `StackOverflowError`. Not a crash, low severity.
- **Minimal reproduction**: `SelfHoldingCodecValueTest` (five shapes; the same instance written twice one after the
  other, and a chain of distinct instances, still written).
- **Cause**: nothing tells a codec that it is already writing the instance it is given.
- **Fix**: each `toJson` binds a `CodecCalls` once, in `writeValue`, with a `ScopedValue` (not a `ThreadLocal`, which
  the architecture rules forbid). Each configured serializer and adapter, each type-level serializer
  (`SerializerCodec`) and adapter, and each member serializer and adapter records the instance it writes, by identity,
  while it writes it, and counts its calls with that instance, one inside the other; the ninth throws a
  `JsonbException` that names the codec class and the value class ("... met again the instance of ... it is writing,
  8 times, one call inside the other: the value it hands back, or returns, holds the instance it writes"). The instance handed back as it is to a type-level serializer is still written by the
  mapping of its class (BUG-20261210-103): that path does not run the serializer again. A codec call nested in another
  adds no stack frame for the guard: a hash set insert and remove per codec call, and one binding per `toJson`. A
  codec run outside a `toJson` of this implementation is not guarded and behaves as before.
- **Found in review**: the first version refused the codec the first time it met the instance again, which broke a
  codec that breaks a cycle itself: a serializer (on the class, or of the configuration) or an adapter of the
  configuration that keeps the nodes it has seen and writes `{"$ref":...}` for one it meets again wrote the graph
  a -> b -> a on `main` and was refused on the branch. The guard now counts the calls and refuses past 8:
  `aTypeSerializerThatBreaksACycleItselfIsWritten`, `aConfiguredSerializerThatBreaksACycleItselfIsWritten`,
  `aConfiguredAdapterThatBreaksACycleItselfIsWritten`.
- **Found in the second review**: a codec that hands its instance back k times and swallows each refusal ran
  about k^8 times (k = 4: 21,845 calls; k = 16 did not end), where `main` stopped at 3,102 calls with "too deep". A
  pair refused once is now refused at once until the `toJson` ends: the codec runs 8 times
  (`aCodecThatSwallowsTheRefusalIsRefusedAtOnceAfterIt`, k = 16, timed out at 10 s before this change).
- **Not covered**: a cycle of many distinct instances through a codec that does not break it (1,000 nodes or more)
  overflows the stack before its 8th round, and ends as on `main`, in the `JsonbException` "JSON nested too deeply"
  of BUG-20261206-109.
- **Change of behaviour**: the message of the exception, and the write fails after 8 rounds instead of overflowing
  the stack. A cyclic object graph written through a codec that does not break the cycle (a bean whose member,
  written by an adapter, holds the bean) fails the same way, as early. Deserializers are unchanged: one that hands its value back still recurses.

## BUG-20261210-164 — Docs: links of the What's new page to anchors that do not exist

- **Date**: 2026-12-11
- **Status**: NOT REPRODUCED.
- **Module**: `docs/en` (`whats-new.adoc`, `reference.adoc`).
- **Symptom**: reported in a review: the entries of `whats-new.adoc` link to `reference.adoc#patch-limits`,
  `#nesting-limit`, `#protobuf-nesting-limit` and `#protobuf-json-document`, said not to exist.
- **Finding**: the four anchors are declared in `reference.adoc` (`[[patch-limits]]`, `[[nesting-limit]]`,
  `[[protobuf-nesting-limit]]`, `[[protobuf-json-document]]`, each above its section title) on `main` and at every
  commit since they were added (947906bf4, 83de13915). A check of every `xref:...#anchor` of the component's pages
  against the `[[id]]` and `[#id]` the pages declare finds none of these four missing.
- **Fix**: none needed.

## BUG-20261210-163 — Protobuf codegen: a `map<K, V>` field fails without naming the field; a field of a message named `map` is dropped

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-leftovers-2`).
- **Module**: `champollion-protobuf-codegen` (`ProtoLexer`, `ProtoParser`).
- **Symptom**: reported, from the code, as "the `.proto` parser silently drops `map<>` fields": `parseMessage` skipped
  to the `;` after the word `map`. A `map<K, V>` field never reached that branch: the lexer has no token for `<` and
  failed first with `Unexpected character '<' at 4:6`, which names neither the file nor the field, nor says that maps
  are not supported. What the branch did drop, without a word, is a field whose type is a message named `map`
  (`map m = 1;`): the generated record had no component for it, and its data was lost at every read.
- **Minimal reproduction**: `ProtoGrammarEdgeTest.a_map_field_fails_the_generation_naming_the_field`,
  `a_field_of_a_message_named_map_is_a_field`.
- **Fix**: the lexer reads `<` and `>`; a field that starts with `map <`, in a message or a `oneof`, fails with a
  `ProtoSyntaxException` `<file>:<line>:<column> — map field '<name>' is not supported by the generator: ...`, which
  says how to keep its data: a repeated message with a field `key = 1` and a field `value = 2`, which a map is on the
  wire. Any other `map` is the name of a type, and the field is parsed as any other.
- **Not done**: map fields in the generator. The runtime maps a `Map` component (`FieldType.MAP`, `mapKey`,
  `mapValue`) and `@ProtobufStatic` refuses one (BUG-20261210-62); the generator would need the AST, the resolver and
  the emitter to carry the key and value types, and a round-trip test against `protoc`.

## BUG-20261210-162 — JSON-P: the `test` operation of a JSON Patch recurses once per level

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-leftovers-2`).
- **Module**: `champollion-jsonp` (`ChampollionJsonPatch.equalsByValue`).
- **Symptom**: an open point of BUG-20261210-63: `equalsByValue`, which the `test` operation runs, recursed once per
  level, as deep as the shallower of the two values: two values built in memory 50,000 levels deep overflowed a stack
  of 256 KB.
- **Minimal reproduction**: `PatchCostTest.theTestOperationComparesDeepValuesOnASmallStack`.
- **Fix**: the pairs of values still to compare are kept on a stack of their own. The message of a failed `test`
  (`abbreviate`, `render`) still recurses, but stops once the message passes 100 characters, each level adding one:
  about 100 levels at most, which the same test covers.

## BUG-20261210-161 — JSON-P: `JsonObject.get` and `containsKey` walk the members one by one

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-leftovers-2`).
- **Module**: `champollion-jsonp` (`ChampollionJsonObject`).
- **Symptom**: found while fixing BUG-20261210-65: `ChampollionJsonObject` extends `AbstractMap` and overrode
  `entrySet` only, so `get(key)` and `containsKey(key)` went through the entries one by one: a lookup cost the width of
  the object, for every application reading a `JsonObject` by key, and for each step of a JSON Pointer into an object
  (200,000 lookups into an object of 200,000 members took more than 20 s).
- **Minimal reproduction**: `PatchCostTest.aMemberIsLookedUpByKey`.
- **Fix**: `get`, `containsKey` and `size` go to the backing `LinkedHashMap`. The typed getters (`getString`,
  `getJsonObject`, ...) already did.

## BUG-20261210-119 — JSON-B: an enum constant with a body, written by its class, is mapped as a bean

- **Date**: 2026-12-11
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry.mappingWriter`).
- **Symptom**: present on `main`, found in review: `enum Grade { A { ... }, B }`; `toJson(Grade.A)`, `Grade.A` as an
  `Object` property or in a `List<Object>` failed with `Failed to read property annotations: module java.base does
  not open sun.reflect.annotation`. Written as `Grade`, it was written by its name.
- **Minimal reproduction**: `InheritedTypeCodecsTest.anEnumConstantWithABodyIsWrittenByItsName`.
- **Cause**: the writer of a value written by its class looks at `value.getClass()`, the anonymous subclass of the
  enum a constant with a body has; `mappingWriter` tested `isEnum()`, which is false for it, and mapped it as a bean
  (the same defect as BUG-20261127-91 on the protobuf side).
- **Fix**: `mappingWriter` writes by its name any subclass of `Enum`.

## BUG-20261210-118 — JSON-B: a class inheriting the codecs of two unrelated interfaces takes the first one listed

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry.codecBearer`).
- **Symptom**: present on `main`, found in review: `class L implements I, Secret`, where `I` carries a wrapping
  `@JsonbTypeSerializer` and `Secret` a masking one, neither extending the other: `L` was written by the serializer of
  `I`, listed first, and its members came out, `{"wrapped":{"password":"pa55"}}`; listed the other way round, it was
  masked. `class L implements I, Secret` where `Secret extends I` also took `I`, the farther one.
- **Minimal reproduction**: `InheritedTypeCodecsTest.aClassInheritingCodecsFromTwoUnrelatedInterfacesIsRefused`.
- **Cause**: `codecBearer` took the first interface, breadth first, that declares a codec.
- **Fix**: the interfaces of the class and of its superclasses that declare an adapter or a serializer are gathered,
  at any depth, and those another of them extends are set aside: the closest one writes the class. When two remain,
  writing the class throws a `JsonbException` naming both; the generated binding of such a class is not used either.
  The class itself or a superclass that declares a codec still wins over the interfaces. A `@JsonbStatic` record of
  such interfaces was already a compile error (BUG-20261210-109).
- **Change of behaviour**: such a class is no longer written; declare its codec on the class, or on an interface that
  extends the two, or register a serializer or an adapter for the class itself in `JsonbConfig`: the configuration's
  exact registration is looked up before the inherited codecs, and writes it (test:
  `aSerializerTheConfigurationRegistersForAClassInheritingTwoCodecsWritesIt`).

## BUG-20261210-117 — JSON-B: a codec the configuration registers for a class is skipped when the runtime writes it by its value's class

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`).
- **Symptom**: present on `main`, found in review: with `withSerializers(new MaskCat())`, where `Cat` is a subtype of
  a `@JsonbTypeInfo` interface `Animal`, `toJson(cat, Animal.class)`, a property `Animal` and a `List<Animal>` element
  wrote `{"@type":"cat","password":"pa55"}`; `toJson(cat)` wrote the masked value. So did a value written as `Object`
  (`List<Object>`, an `Object` property) or as an interface without a codec. An adapter registered the same way was
  skipped alike.
- **Minimal reproduction**: `InheritedTypeCodecsTest.aCodecTheConfigurationRegistersForASubtypeWritesItAsItsPolymorphicSupertype`,
  `aSerializerTheConfigurationRegistersForAClassWritesAValueWrittenAsObject`.
- **Cause**: the registrations of the configuration were looked up by the type a value is written as; the writer of a
  subtype below a `@JsonbTypeInfo`, and the writer that resolves a value by its class, took the writer of the class
  straight from the cache.
- **Fix**: both look up the configuration for the class of the value first, as `writerFor` does for a type, through a
  per-class cache used when the configuration registers an adapter or a serializer.
- **Change of behaviour**: a value is written by the adapter or serializer the configuration registers for its class
  wherever it appears.

## BUG-20261210-116 — JSON-B: a `boolean[]` or a `char[]` holding another value

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry`).
- **Symptom**: present on `main`, found in review: `["x"]` and `[null]` read as `boolean[]` gave `[false]`, `[{}]`
  gave two elements (`START_OBJECT` and `END_OBJECT` each read as `false`), the reader then out of step with the
  document; a `char[]` element that is no string nor number threw the parser's `IllegalStateException`.
- **Minimal reproduction**: `MalformedNumbersTest.anArrayOfBooleansHoldingAnotherValue`,
  `anArrayOfCharsHoldingAnotherValue`.
- **Fix**: an element of a `boolean[]` other than `true` or `false`, and of a `char[]` other than a string or a
  number, is refused with a `JsonbException`.

## BUG-20261210-110 — JSON-B codegen: the reader of a `@JsonbStatic` record takes a value of the wrong shape

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Modules**: `champollion-codegen-apt` (`JsonbStaticProcessor`), `champollion-jsonb` (`JsonbLeaf`).
- **Symptom**: present on `main`, found in review: `@JsonbStatic record Rec(int n, int[] xs, List<Integer> li,
  Optional<Integer> oi, Map<String, Integer> m, long[] ls)` read `{"n":"x"}`, `{"xs":["x"]}`, `{"li":["x"]}`,
  `{"oi":"x"}`, `{"m":{"a":"x"}}`, `{"ls":[null]}` with the parser's raw `IllegalStateException`; a `boolean` read
  anything as `false`, and a `boolean[]` an object as two elements; a document that is no object, or a container
  component of the wrong shape, threw `IllegalStateException("Expected START_ARRAY")`.
- **Minimal reproduction**: `StaticBindingMalformedInputTest` (codegen-apt).
- **Fix**: the generated readers go through `JsonbLeaf.numberAt(parser, event)` and `JsonbLeaf.booleanAt(event)`,
  new in the SPI, which refuse any other event with a `JsonbException`, and throw a `JsonbException` where a
  structure is not the one expected. Bindings compiled by an earlier release keep the old behaviour until recompiled.
- **Strings and enums** (third review): a `String`, an `Optional<String>`, a `String[]` element or an enum component
  of the wrong shape (`{"s":{}}`, `{"inner":{"s":{}}}`, `{"c":{}}`) still threw the parser's `IllegalStateException`,
  and an unknown constant (`{"c":"NOPE"}`) the `IllegalArgumentException` of `Enum.valueOf`. The generated readers now
  go through `JsonbLeaf.stringAt(parser, event)`, which takes a string or a number, and
  `JsonbLeaf.enumAt(type, parser, event)`, which takes a string naming a constant and names the constant and the enum
  in its `JsonbException`. Test: `StaticBindingMalformedInputTest`.
- **Compatibility**: the generated readers call these methods, new in the SPI: a binding compiled by this processor
  needs a runtime of the same release or later, and throws `NoSuchMethodError` on an earlier one. A binding compiled by
  an earlier release runs on this runtime.

## BUG-20261210-109 — JSON-B codegen: a `@JsonbStatic` record skips the codec of its interface

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Modules**: `champollion-codegen-apt` (`JsonbStaticProcessor`, `RestBindings`), `champollion-jsonb`
  (`StaticBindings`).
- **Symptom**: found in review of BUG-20261210-104: `@JsonbStatic record Login(String password) implements
  Credential`, where `Credential` carries a masking `@JsonbTypeSerializer`, and `@JsonbStatic record Session(String
  who, Login login)`: `toJson(login)` wrote `"hidden"`, `toJson(session)` wrote `{"who":"eve","login":{"password":
  "pa55"}}`. The same through `List<Login>`, `Optional<Login>`, `Map<String, Login>`, and for an enum implementing
  such an interface held by a `@JsonbStatic` record.
- **Minimal reproduction**:
  `JsonbStaticProcessorDiagnosticsTest.a_record_whose_interface_declares_a_serializer_or_an_adapter_is_a_compile_error`.
- **Cause**: the processor checked the record's own annotations only (BUG-20261210-26), so `Login$$Binding` compiled
  and `Session$$Binding` called it directly; `StaticBindings` drops a binding of a type that inherits a codec, but a
  binding calls the binding of a nested record without the registry.
- **Fix**: a `@JsonbStatic` record one of whose interfaces, at any depth, declares a `@JsonbTypeAdapter` or a
  `@JsonbTypeSerializer` is a compile error naming the interface and the annotation; so is a `@JsonbStatic` record
  holding, directly or through a container, an enum or a `@JsonbStatic` record (one compiled apart included) that
  declares a codec or implements such an interface. An interface declaring only a `@JsonbTypeDeserializer` does not
  count: the runtime reads a type by its own deserializer only.
- **Jars out of step** (second review): `Login` and `Session` compiled while `Credential` had no codec, then
  `Credential` takes a masking serializer without them being recompiled: `toJson(login)` wrote `"hidden"`, the root
  binding being dropped, but `toJson(session)` wrote the password. `StaticBindings` now also drops the binding of a
  record whose components reach, through containers and records, at any depth, an enum or a record that takes a
  codec; `RestBindings` leaves to the runtime a `@JsonbStatic` type of the class path that declares or inherits one,
  where it called its binding. Tests:
  `InheritedTypeCodecsTest.aGeneratedBindingOfARecordHoldingATypeThatTakesACodecIsNotUsed`,
  `TypeLevelCodecBindingsTest.a_static_record_compiled_before_its_interface_took_a_codec_keeps_the_runtime`.
- **Holders out of step** (third review): `class Visit { lib.Pair pair; List<lib.Pair> pairs; }`, a type a REST
  resource exchanges, where `lib.Pair` holds `lib.Pass`, both `@JsonbStatic` and compiled before `lib.Secret`, an
  interface of `Pass`, took a masking codec: `Visit` wrote `{"pair":{"who":"eve","pass":{"password":"pa55"}}}`.
  `RestBindings` checked the codecs of the `@JsonbStatic` record and of its interfaces, not of what it holds, and
  `StaticBindings` walked records only. `RestBindings` now walks the components of a `@JsonbStatic` record, through
  containers and records, at any depth, and leaves it to the runtime when one of them is an enum or a record that takes
  a codec; it also leaves to the runtime an enum property whose interface declares a codec (it wrote the constant's
  name). `StaticBindings` walks the fields and getters of a bean, and of the beans it holds, as it walks the
  components of a record, once per class. Tests:
  `TypeLevelCodecBindingsTest.a_type_holding_a_static_record_that_holds_one_compiled_before_its_codec_keeps_the_runtime`,
  `InheritedTypeCodecsTest.aGeneratedBindingOfABeanHoldingATypeThatTakesACodecIsNotUsed`.
- **Change of behaviour**: such a record no longer compiles; remove `@JsonbStatic` to keep the runtime mapping.

## BUG-20261210-108 — JSON-B: what is no number, read as a number, escapes as a raw runtime exception

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry`).
- **Symptom**: the string `"abc"` read as `Number` threw a raw `NumberFormatException`; a JSON string read as
  `Integer`, `Long`, `Double`, `BigDecimal`, `BigInteger`... at the root or as an element threw the
  `IllegalStateException` of the parser's number accessor. As a property, both were wrapped in a `JsonbException`.
  `@JsonbNumberFormat` on a `BigInteger` or `BigDecimal` let a `NumberFormatException` out of the conversion of a
  fraction or an infinity. `OptionalInt`, `OptionalLong`, `OptionalDouble` and the arrays `int[]`, `long[]`,
  `double[]`, `short[]`, `float[]`, `byte[]` threw the `IllegalStateException` on a string, an object, an array or,
  for an element of an array of primitives, `null` (found in review).
- **Minimal reproduction**: `MalformedNumbersTest` (`aStringThatIsNoNumber`, `aNumberOfAnExponentBigDecimalCannotHold`,
  `anOptionalNumberOfAStringOrAnObject`, `anArrayOfPrimitiveNumbersHoldingNoNumber`).
- **Cause**: `readNumber` called `new BigDecimal` on the string unguarded; the builtin number readers called
  `getInt`/`getBigDecimal` whatever the event.
- **Fix**: `readNumber` turns the `NumberFormatException` into a `JsonbException`; the builtin number readers, the
  readers of the three optional numbers included, refuse an event other than a number or `null` with a
  `JsonbException` naming it, and the readers of arrays of primitive numbers refuse an element other than a number; the
  reader of `@JsonbNumberFormat` wraps the `NumberFormatException` of the conversion as it wraps a `ParseException`.
- **Change of behaviour**: the exception type only.

## BUG-20261210-107 — JSON-P: a number out of the range of `BigDecimal` escapes as a raw runtime exception

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonp` (`JsonTokenizer`, `ChampollionJsonParser`, `ChampollionJsonReader`,
  `ChampollionJsonNumber`).
- **Symptom**: `[1e99999999999]` parsed, then `getBigDecimal`, `getLong` and `getInt` threw a raw
  `NumberFormatException` (`Too many nonzero exponent digits`), so did JSON-B reading it into any numeric property, a
  `Map<String, Object>` or an `Object`; the object model (`JsonReader`, `getValue`) built a `JsonNumber` whose every
  use threw it. `hashCode()` of `100e2147483647` threw `ArithmeticException: Overflow` (`stripTrailingZeros` takes the
  scale below `Integer.MIN_VALUE`), which a `HashSet` of values or an `equals` of objects reaches.
- **Minimal reproduction**: `NumberRangeTest` (JSON-P), `MalformedNumbersTest` (JSON-B).
- **Cause**: the literal is valid JSON; `new BigDecimal` refuses an exponent past an `int` scale.
- **Fix**: `JsonTokenizer.currentBigDecimal` turns the `NumberFormatException` into a `JsonParsingException` with the
  location of the number. The object model converts a number whose exponent has ten digits or more (a test on the end
  of the literal, so that other numbers cost nothing more) when it reads it, and refuses it there; `ChampollionJsonReader`
  takes the parser's value instead of building its own. `getString()` still gives the text. `hashCode` divides such a
  number by `10^(2^30)` before dropping its zeros: numbers equal to it overflow alike, and hash alike.
- **Change of behaviour**: a document holding such a number fails, with a `JsonParsingException`, when its object
  model is read, where the failure came at the first use of the value. JSON-P TCK not run on this branch.

## BUG-20261210-106 — JSON-B: an application class keeps every `Jsonb` that wrote or read it alive

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`OwnedClassCache`, `RuntimeBindingRegistry`, `RuntimeReadRegistry`,
  `ChampollionJsonb`).
- **Symptom**: a class of a loader other than the JDK's and the application's (an application layer, a web
  application) kept, for each `Jsonb` that had written or read it, the writers and readers of its registries; an
  application that builds a `Jsonb` per request grew by one registry per request, never collected while the class
  lived. Found in review of BUG-20261210-104.
- **Minimal reproduction**: `JsonbPerRequestLeakTest.aJsonbPerRequestIsCollected`.
- **Cause**: `ComputedClassValue` (BUG-20261102-02) stores the value of such a class in the class, keyed weakly by the
  `ClassValue`; the values are lambdas over the registry, and the registry held the `ClassValue`: the weak key was
  reachable from its own value.
- **Fix**: `OwnedClassCache` reaches its `ComputedClassValue` weakly; `ChampollionJsonb` holds the caches of its
  registries (`classCaches()`). Once the `Jsonb` is dropped, the `ClassValue` is collected, and the class drops the
  stale values when it next stores one (the next `Jsonb` that touches it). A registry used after its `Jsonb` is gone
  (a context kept by a serializer) makes its cache again. Values of the JDK's and the application's classes stay in a
  map the cache owns, as before.

## BUG-20261210-105 — JSON-B: a `JsonbConfig` registration for a supertype wins over the codec of the type

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry.registeredFor`, `RuntimeReadRegistry`).
- **Symptom**: the open point of BUG-20261210-23: a serializer registered with `withSerializers` for `Object`
  replaced the masking `@JsonbTypeSerializer` of `Card`; a deserializer registered for `Object` replaced the validating
  `@JsonbTypeDeserializer` of `Order`. Same for adapters.
- **Minimal reproduction**: `InheritedTypeCodecsTest.aTypeCodecWinsOverASerializerTheConfigurationRegistersForASupertype`,
  `aTypeDeserializerWinsOverOneTheConfigurationRegistersForASupertype`.
- **Cause**: `writerFor` and `readerFor` took the first registration assignable from the type before looking at the
  type.
- **Fix**: a registration for the type itself still wins; one for a supertype is skipped when the type that declares
  the codec the value takes (BUG-20261210-104, the type itself on read) is not a supertype of the registered one. So
  `Object` gives way to `Card`'s serializer, while a registration for `Login` wins over the serializer `Login` inherits
  from `Credential`.
- **Change of behaviour**: under a configuration that registers a codec for a broad type, a type that declares or
  inherits its own is written and read by it. The JSON-B TCK has no type-level codec.

## BUG-20261210-104 — JSON-B: the codec of an interface or a superclass does not write a value of its own class

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Modules**: `champollion-jsonb` (`RuntimeBindingRegistry`, `StaticBindings`), `champollion-codegen-apt`
  (`RestBindings`).
- **Symptom**: the open point of BUG-20261210-23: `toJson(new Login())`, where `Login implements Credential` and
  `Credential` carries `@JsonbTypeSerializer(Hidden.class)`, wrote the password; so did a property typed `Login` or
  `Object`, an element of a `List<Object>`, a subclass of a class carrying a serializer, and a class implementing an
  interface carrying an adapter. The binding generated for a type a REST resource exchanges wrote such a `Login`
  property by its members.
- **Minimal reproduction**: `InheritedTypeCodecsTest`,
  `TypeLevelCodecBindingsTest.a_class_that_implements_an_interface_declaring_a_codec_keeps_the_runtime`.
- **Cause**: only the annotations of the class itself were read.
- **Fix**: `codecBearer` finds, once per class, the type whose `@JsonbTypeAdapter` or `@JsonbTypeSerializer` writes a
  concrete class: itself, its nearest superclass, then the closest of its interfaces (BUG-20261210-118). An interface or an abstract class
  takes its own only: the class of its value may declare a closer one. On read, nothing changes: a deserializer or an
  adapter of a supertype would build the supertype. The codec hands the value it writes back to the context without
  calling itself again (BUG-20261210-103). `StaticBindings` drops a generated binding of a type that declares or
  inherits a codec (one compiled by an earlier release), and `RestBindings` leaves to the runtime a class whose
  interface declares one, as it did for a superclass.
- **Change of behaviour**: such a class is written by the codec of its supertype wherever it appears, where it was
  written by its members unless written as the supertype. The JSON-B TCK has no type-level codec (checked on its
  3.0.0 classes).
- **Review of the hand-back** (two defects of earlier commits of this branch, never on `main`): an interface, an
  abstract class or a `@JsonbTypeInfo` base whose serializer wraps the value and hands it back, and a subclass that
  declares its own masking serializer: written as the supertype (a property, a `List` element, `toJson(v, Base.class)`),
  the value came out by its members, `{"w":{"wrapped":{"password":"pa55"}}}`, where `main` writes
  `{"wrapped":"hidden"}`: the hand-back took the codec of the class apart whatever serializer ran. And a `Sub` of a
  concrete class whose serializer wraps it, written as that class, lost the members of `Sub`. The hand-back now goes
  to the writer of the class of the value, and skips a serializer only when it is the one running
  (`SerializerCodec.writeHandedBack`). Tests in `InheritedTypeCodecsTest`:
  `aValueHandedBackByTheSerializerOfASupertypeGoesThroughTheSerializerOfItsClass`,
  `aSubclassHandedBackByTheSerializerOfItsSuperclassWritesItsOwnMembers`.
- **Third review** (two defects of the hand-back above, never on `main`): a `@JsonbTypeInfo` base with a wrapping
  serializer, and a serializer the configuration registers for a subtype: the hand-back went to the writer of the
  subtype below the `@JsonbTypeInfo`, which skipped the configuration, `{"wrapped":{"@type":"cat","password":"pa55"}}`
  where `main` writes `{"wrapped":"cfg-hidden"}` (fixed with BUG-20261210-117). And an interface with a wrapping
  serializer, implemented by `Account`, which carries its own `@JsonbTypeInfo`: an `Acc extends Account` written as the
  interface was wrapped twice, `{"wrapped":{"wrapped":{"@type":"acc",...}}}`. The hand-back now picks the writer by the
  class of the value: below a `@JsonbTypeInfo`, that of the subtype, else `writerFor`. Test:
  `aSerializerHandsBackAValueBelowATypeInfoOfItsClassOnce`.

## BUG-20261210-103 — JSON-B: a type-level serializer that hands its value back to the context calls itself

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry.guardedCodec`).
- **Symptom**: the last open point of BUG-20261210-23: `@JsonbTypeSerializer(Envelope.class) class Letter`, whose
  serializer writes `{"letter": <the letter>}` with `ctx.serialize("letter", letter, g)`, ended in a `JsonbException`
  (the `StackOverflowError` net of BUG-20261206-109). With BUG-20261210-104, the common serializer of an interface that
  wraps the value of a class implementing it would have done the same; written as the interface, it wrapped the value
  twice. The same held for a subtype below a `@JsonbTypeInfo` type that declares its serializer.
- **Minimal reproduction**: `InheritedTypeCodecsTest.aSerializerOfTheClassThatHandsTheValueBackWritesItsMembers`,
  `aSerializerThatHandsTheValueBackWritesItsMembersOnce`.
- **Cause**: the context writes a value by the writer of its class, which is the codec.
- **Fix**: each call of a type-level serializer is given a context of its own (`CodecSerializationContext`), which
  holds the instance being written: that very instance (by identity), handed back to it, is written by the writer of
  its class (below a `@JsonbTypeInfo`, the writer of its subtype, with its discriminators). When that writer is the
  same serializer, the serializer is skipped and the members of the class are written; when the class declares or
  inherits a closer codec, that codec writes it (BUG-20261210-104). Another instance, a member of the same class
  included, still goes through the serializer. Deserializers are unchanged: a deserializer that hands its value back
  still recurses. An adapter that returns the instance it adapts or a value holding it (`Map.of("w", value)`) still
  recurses, as does a serializer that hands the value back inside another value (`ctx.serialize(List.of(value), g)`),
  and a serializer registered in `JsonbConfig` that hands its value, or a value holding it, back to the context,
  wherever the value appears (as a supertype, as `Object`): all end in the `JsonbException` of BUG-20261206-109
  (since BUG-20261210-165, refused at once, with a message that names the codec).
- **Stack**: a first version bound the instance to a `ScopedValue` around each call of the serializer; the frames of
  `ScopedValue.where(...).run(...)` cut the deepest chain of such serializers (a `Box` written by a wrapping serializer,
  holding a `Box`...) to about 1,600 levels on a platform thread and 7,800 on a virtual thread, against 3,859 and 28,126
  without the guard (figures of the review). The context carries the marker with no frame of its own: a probe of the
  same chain, after warm-up, wrote 7,200 to 8,500 levels on a platform thread and on a virtual thread with the
  per-call context, against 3,200 to 5,100 with the `ScopedValue` (macOS, Temurin 25, default stack sizes, the
  surefire JVM of `champollion-jsonb`; the figures move with JIT state). With the hand-back through the writer of the
  class of the value (second review, BUG-20261210-104), which adds a frame per level, the same probe wrote 6,100 to
  6,800 levels. Past that, the `JsonbException` of BUG-20261206-109.

## BUG-20261210-102 — JSON-B: a member deserializer that recurses through its context costs depth x tokens

- **Date**: 2026-12-10
- **Status**: NOT REPRODUCED on `main` (branch `fix/champollion-jsonb-leftovers` adds the regression test).
- **Module**: `champollion-jsonb` (`DeserializerParser`).
- **Symptom**: reported in the review of an earlier fix: a `@JsonbTypeDeserializer` member whose deserializer calls
  `ctx.deserialize` on its own type added a `DepthTrackingParser` and a replaying parser per level; 1.6 MB nested
  1,000 levels took 5.3 s against 50 ms flat.
- **Minimal reproduction**: `RecursiveDeserializerCostTest` (a field deserializer, a deserializer of a `List` member
  that loops over the elements, a creator parameter deserializer, 450 and 220 levels): the wrappers each read goes
  through are as many for the deep body as for a flat one. A timing probe of 1.5 MB under 450 levels read in 5 to
  9 ms, as the same tokens flat.
- **Cause**: `DepthTrackingParser`, replaced by `DeserializerParser` in BUG-20261204-92, whose nested deserializers
  share the count of their document instead of wrapping its parser.
- **Fix**: none needed; the test guards it.

## BUG-20261210-101 — JSON-B: a customised `JsonbConfig` keeps the generated bindings found later through a type's class loader

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-leftovers`).
- **Module**: `champollion-jsonb` (`ChampollionJsonb`).
- **Symptom**: a `Jsonb` built with a configuration that changes the mapping (serializers, adapters, visibility, naming,
  order...) from loaders that held no generated binding still wrote a type of a later application layer by the
  binding its own class loader lists, past the configuration: `{"generated":9}` under `PropertyOrderStrategy.ANY`, a
  redacting serializer or a visibility strategy bypassed. `vidocq dev` after a hot reload, a `Jsonb` built in a parent
  layer.
- **Minimal reproduction**:
  `StaticBindingsLaterLayerTest.aCustomisedConfigurationIgnoresTheBindingsOfALaterLayer`.
- **Cause**: the constructor replaced the bindings by `StaticBindings.EMPTY` only when those found at construction
  (`view()`) were not empty; the lookup in later layers (BUG-20261102-01) stayed on.
- **Fix**: a customised configuration always takes `StaticBindings.EMPTY`, which looks in no later layer.

## BUG-20261210-65 — JSON-P: a JSON Patch costs its operations times the width of the containers they change

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-leftovers-2`).
- **Module**: `champollion-jsonp` (`ChampollionJsonPatch`, `ChampollionJsonPointer`, `PatchDrafts`, `PatchLimits`,
  `ChampollionJsonObject`, `ChampollionJsonArray`).
- **Symptom**: 50,000 operations `{"op":"add","path":"/x/-","value":0}` on an array of 100,000 values, a patch of
  1 to 2 MB, took about 200 s in the review of BUG-20261210-63, on every version; the review of this fix measured
  13 s for the 50,000 `add` alone on `main`, the time growing with the width of the array (BENCH-20261211-01).
- **Minimal reproduction**: the patch above, applied to `{"x":[100000 values]}`; `PatchCostTest`.
- **Cause**: the containers are immutable: an `add`, `replace` or `remove` copies the whole container it changes,
  and each container above it, so each operation costs the width of the containers on its path.
- **Fix**: within one `apply`, the first operation that changes a container copies it into a draft, a
  `ChampollionJsonObject` or `ChampollionJsonArray` over a `LinkedHashMap` or an `ArrayList` only the patch holds, and
  puts it in place of the container in its parent, a draft already; the operations after it change the draft in
  place. When `apply` returns, each draft is copied into an immutable container (`PatchDrafts.freeze`, its own stack,
  drafts only). A draft is in one place of the document only: the target and the values of the patch are never drafts,
  a `move` carries a draft whole, and a `copy` inserts a frozen copy of the drafts it copies, charged to the copy limit
  first. A draft never leaves `apply`, so it is told by its mutable members, with no set that would keep the drafts the
  document dropped. The target is never changed, a failing patch leaves it as it was, what the patch does not change
  is shared with the result as before, and the public `JsonPointer.add`, `replace` and `remove` still copy. The reported
  patch, with 20,000 `replace` into an object of 50,000 members, applies in 34 to 77 ms, against 40 to 43 s on `main`
  (BENCH-20261211-01); `addsToAWideArrayCopyItOnce` and
  `replacesAndRemovesInAWideObjectCopyItOnce` count the references copied (each container twice, 5,000 and 4,000
  copies of it before). A `copy` inserts an immutable copy, which the next operation that changes it copies again: one
  more copy per `copy` operation, which the copy limit bounds. `aPatchAppliesAsItsOperationsOneByOne` checks 10,000 random patches against their
  operations applied one by one through the public pointer: same result, same failures, the target unchanged.
- **Levels of a draft** (the nesting check of BUG-20261210-63): a container changed in place kept no levels, so a wide
  one changed then moved one level down was walked whole at each such move. The pointer now tells the patch the
  containers on its way down, before and after, and the values taken out and put in; the levels of each one are kept
  when they can be told without walking it (putting a value in never lowers them; taking one out lowers them only when
  it was the deepest, which a scalar never is), and forgotten otherwise (`KnownLevels.changed`).
  `aContainerChangedInPlaceIsNotWalkedAgain` counts one walk of the array where there were 200;
  `theLevelsKeptForAChangedContainerStillRefuseTooDeep` checks that a deep value copied into a container whose levels
  were kept still stops it going past the limit. `sweepsAreWeighedAsTheyCost` takes out the deepest member of its
  object at each round, so that its rounds still walk it.
- **Still costs its width**: inserting into, or removing from, the middle of an array moves the items after it
  (`ArrayList`, a memory move); a container a draft replaces and a container whose deepest child is taken out are
  walked again when the next check needs their levels, as before (narrowed by BUG-20261211-33: a container keeps its
  levels while another child is known to be as deep as the one taken out).
- **Not done**: a JSON Patch has no factory, so the nesting limit configured on a parser or reader factory does not
  reach it; the system property does (`configuration.adoc`).

## BUG-20261210-63 — JSON-P: a small JSON Patch builds a document deep enough to overflow the stack

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-protobuf-followups`).
- **Module**: `champollion-jsonp` (`ChampollionJsonPatch`, `ChampollionJsonPointer`, `PatchLimits`).
- **Symptom**: four operations `{"op":"copy","from":"","path":"<deepest member>/b"}`, in a patch of about 30 KB that
  is itself three levels deep, each copy the whole target into its own deepest member and double its depth: on a
  target of a few hundred levels, `JsonPatch.apply` threw `StackOverflowError` on the default stack, and so did
  `toString`, `equals`, `hashCode` and the writers on the result. The copy budget (BUG-20261206-107) did not stop it:
  the copied text stays small while the depth grows. An `add` or a `move` of a deep value into the bottom of another
  stacks levels the same way, and a pointer of thousands of tokens into a document built in memory overflowed on
  its own.
- **Minimal reproduction**: `PatchNestingLimitTest` (`copiesThatDoubleTheDepthAreRefusedPastTheLimit`,
  `aLongPointerMutatesWithoutRecursion` on a 256 KB stack).
- **Cause**: the nesting limit of BUG-20261206-109 covers text being parsed only; `mutateRecursive` recursed once
  per pointer token.
- **Fix**: `apply` refuses, with a `JsonException` naming the path and `io.vidocq.champollion.jsonp.maxNestingDepth`,
  an `add`, `replace`, `copy` or `move` whose insertion level (tokens of `path`) plus the levels of the value pass the
  limit, when the value sits deeper than it did at its source (the `from` level for a copy or a move, level 2 of the
  patch for an add or a replace). The levels of the value are counted without recursion and stop past the limit. So
  no patch makes a document deeper than the limit, or than it already was; what a document built deeper in memory
  holds may still move or be copied across it. The pointer walks down and rebuilds its containers in a loop.
- **Found in review**: the first version walked the whole value at each check. `{"a":{}, "x":[100000 x [0]]}` and a
  160 KB patch of 2,000 pairs `move /x -> /a/x`, `move /a/x -> /x` took 4.2 s per `apply`. The levels of each
  container walked are now kept for the `apply`, by identity (`PatchLimits.levels`): a moved value is the same
  instance, and a container rebuilt around it holds the same children, so each is walked once.
  `aValueMovedBackAndForthIsWalkedOnce` and `aContainerRebuiltAroundAWalkedValueDoesNotWalkItAgain` count the values
  visited (2,000,000 and 1,010,000 before, at most 10,000 now).
- **Found in the second review**: that cache kept every container it walked, so each version of a wide object
  rebuilt by an operation (`replace /w/k0`) and then walked (`move /w -> /a/w`) stayed alive until `apply` returned:
  1.8 GB live for a 10,000-member object and a 680 KB patch, `OutOfMemoryError` under `-Xmx256m`. The pointer now
  hands each container a mutation rebuilds (the root down to the one the last token changed) to the patch, which
  drops its count; a container shared through a copy is walked again at most once per copy, and copies are bounded.
  `theContainersAnOperationRebuildsAreForgotten` and
  `theContainersRebuiltUnderAMovedParentAreForgotten` count the containers kept after 300 rounds (2 and 3; 300 and
  more before). A scalar was also refused at a level past the limit of a document built deeper, where the first
  version accepted it: a scalar adds no level and is never refused (`aScalarIsNeverRefused`). A pointer took
  10,001 tokens where 10,000 is its limit (`aPointerHoldsTenThousandTokensAtMost`).
- **Found in the third review**: a container that a `remove` or a `replace` drops, alone, with an uncounted parent,
  or with the whole document (`replace ""`), is not rebuilt, so its count stayed. An object of 10,000 members under
  n keys plus `q:{}`, and n rounds `add /pi/x`, `move /pi -> /q/t`, `remove /q/t`: 133 MB kept for n = 300,
  `OutOfMemoryError` under `-Xmx256m` for n = 1,000. The cache (`PatchLimits.KnownLevels`) now also counts the
  values of the containers it walks, and once those walked since the last sweep pass what the last sweep weighed (a
  floor at least), it keeps only the containers the document holds, found by a walk by identity with its own stack.
  What it keeps beyond the document is at most what was walked since the last sweep plus what the document held
  then. Under `-Xmx256m`, the three shapes (remove, parent removed, whole document replaced) apply at n = 1,000 in
  220 to 300 ms; 2,000 pairs `move /x -> /a/x`, `move /a/x -> /x` over an array of 100,000 values take 3 to 12 ms.
  `aContainerRemovedFromTheDocumentIsForgotten`, `aContainerReplacedInTheDocumentIsForgotten`,
  `aContainerDroppedWithItsParentIsForgotten` and `aContainerDroppedWithTheWholeDocumentIsForgotten` count the
  containers kept after 300 rounds (at most 3; 300 before), with a floor of 1,024 values.
- **Found in the fourth review**: the sweep weighed each value it went through as one, like the walk that calls for
  it, but takes 40 to 100 ns per value (an identity set insert, cache misses) where a walk that finds a container
  in the cache takes 1 to 2 ns. 20,000 rounds `replace /w/0`, `move /w -> /a/w`, `move /a/w -> /w` over an array of
  10,000 values, in a document of a million empty arrays, swept 100 times: 6.5 s, against 0.57 s before the sweep;
  and the first sweep, after 1,024 values walked, went through the whole document for a patch of 2 KB (125 to
  168 ms). A sweep now weighs each container it goes through 32 values more than its children, and the floor is
  65,536 values: the same patch takes 1.7 s here, the three drop shapes are unchanged, and a patch that walks
  fewer values than the floor never sweeps. `aSmallPatchDoesNotSweepALargeDocument` and
  `sweepsAreWeighedAsTheyCost` count the sweeps (1 and 4 before, 0 and 1 now). The bound holds in values walked,
  up to that factor: in time, a sweep still costs a small factor more than the walks that call for it.
- **Open points, older than this bug**: an `add`, `replace` or `remove` rebuilds the whole container it changes, so
  a patch costs its operations times the width of the containers they change: 50,000 adds to an array of 100,000
  values, a patch of 1 to 2 MB, took about 200 s in the review, before this fix as after it (BUG-20261210-65, since
  fixed). `equalsByValue` (the `test` operation) recurses, as deep as the shallower of the two values: only a patch and
  a target both built in memory deeper than the limit can overflow it (BUG-20261210-162, since fixed). `abbreviate`
  recurses too, but each level adds a character to a message that stops at 100.
- **Limit used**: the system property, or the default. A JSON Patch has no factory, so a limit set on a parser or
  reader factory does not reach it; `configuration.adoc` says so.
- **Change of behaviour**: a patch whose result would nest past the limit is refused where it was applied (or
  overflowed). The JSON-P TCK API suite passed on this branch, 179/179.

## BUG-20261210-62 — Protobuf: parsers generated by `@ProtobufStatic` never check the wire type of a field

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-protobuf-followups`).
- **Module**: `champollion-protobuf-codegen` (`ProtobufStaticProcessor`).
- **Symptom**: a generated parser read each field as its type whatever the wire type of its tag: `08 05 'A' 'B' 'C'
  'D' 'E'` for a `string name = 1` read the VARINT tag as a string length, and the bytes after it as the name
  `"ABCDE"`; a FIXED64 where a FIXED32 is expected, or a LEN where a VARINT is, read some other number of bytes and
  took the rest for fields. The runtime binding refuses these, so two decoders of one schema disagreed on the same
  bytes: the field-smuggling class BUG-20261209-127 closed for map entries.
- **Minimal reproduction**: `ProtobufStaticProcessorTest.generated_parser_refuses_a_field_of_the_wrong_wire_type`
  (every field kind of `AllTypes`, every wrong wire type) and
  `generated_parser_does_not_read_a_varint_as_a_string_length`.
- **Cause**: the generated `case` called the reader of the field type without comparing `wt`.
- **Fix**: each `case` starts with `if (wt != WireFormat.WIRETYPE_<type>) throw
  MalformedProtobufException.invalidWireType(wt);`; a packable repeated field keeps the packed form (LEN) and
  checks the expanded one. Same rule and message as `RuntimeBinding.readInto`.
- **Map fields** (found in review, older than the wire type checks): for a `FieldType.MAP` component the processor
  emitted `name = /* MAP handled by runtime */null;` and never read the entry, so a record with a raw `Map`
  component compiled and read the entry's bytes as its own fields. The processor now refuses such a record with a
  compile error naming the component (`@ProtobufStatic does not support map fields: <name>`) and generates nothing
  for it; without `@ProtobufStatic`, the runtime binding reads it. Test:
  `ProtobufStaticProcessorTest.a_map_field_is_refused_at_compile_time`. The `.proto` parser of the codegen has no
  `map<K, V>` syntax, so no generated record carries one.
- **Change of behaviour**: bytes with a wrong wire type are refused where they were misread. Parsers generated by an
  earlier release keep the old behaviour until regenerated. A `@ProtobufStatic` record with a map field no longer
  compiles.

## BUG-20261210-61 — Protobuf JSON: a chain of `Any` through an application message is encoded again at every level

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-protobuf-followups`).
- **Module**: `champollion-protobuf` (`ProtobufJsonRuntime`).
- **Symptom**: the part of BUG-20261209-124 left open. `ProtobufJson.fromJson` of an `Any` holding a message with a
  `repeated Any` field (the `google.rpc.Status` details shape) holding the message again, 100 levels around a 256 KB
  `BytesValue`, allocated 32 MB for 358 KB of JSON (122 times the payload): each level encodes its record, which
  copies the encoded `Any` below it. The writer refuses the same chain built in memory (BUG-20261205-89).
- **Minimal reproduction**:
  `AnyChainJsonTest.a_long_chain_through_a_message_is_refused_before_it_copies_the_payload_at_every_level`.
- **Cause**: an `Any` field of a record must hold bytes, so the message is encoded once its `Any` fields are; nothing
  bounded the encodings.
- **Fix**: `fromJsonString` binds a counter (a `ScopedValue`) of the bytes encoded for `Any` values in the document.
  Each `Any` read measures what it and the `Any` nested in it encoded, and is refused with an `IOException`
  (`UncheckedIOException` from `ProtobufJson`) when that passes 16 times its own value, once the document has
  encoded 1 MiB in all: the writer's factor and floor, the floor counted per document. The same read now stops
  after 17 levels, 9.8 MB allocated, the parse included. Short chains through a message (8 levels around 256 KB),
  and 101 levels around 3 bytes, still read and write back unchanged.
- **Change of behaviour**: a document whose `Any` nest through messages more than about 16 levels around a large
  value is refused. A deep tree of small `Any` stays under the floor.

## BUG-20261210-28 — Codegen: a generated binding maps an interface, an abstract class or an enum past the adapter, serializer or deserializer the type declares

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-codegen-apt` (`RestBindings`, `JsonbStaticProcessor`).
- **Symptom**: the binding generated for a type a REST resource exchanges hands a property typed by an interface or an
  abstract class to the runtime by the class of its value, and writes an enum by its constants' names. With
  `@JsonbTypeSerializer(Hidden.class)` on the interface `Credential`, `record Account(String who, Credential
  credential)` was written `{"credential":{"password":"pa55"}}` by its binding, where the runtime writes
  `"hidden"`; an enum carrying `@JsonbTypeAdapter` was written `"ADMIN"` instead of the adapter's value, also by the
  binding of a `@JsonbStatic` record holding it.
- **Minimal reproduction**: `TypeLevelCodecBindingsTest`.
- **Cause**: `RestBindings.isDynamic` and `enumReason` looked at `@JsonbTypeInfo` and at the annotations of the enum
  constants only; `JsonbStaticProcessor` accepts every enum component.
- **Fix**: a property whose interface, abstract class or enum type declares one of the three annotations keeps the
  runtime, with a note naming the annotation, and the types that hold it with it. A `@JsonbStatic` record with such an
  enum component, alone or in a container, is a compile error. A concrete class or record declaring one was already
  left to the runtime.

## BUG-20261210-27 — JSON-B: a `@JsonbTypeInfo` subtype that declares its adapter, serializer or deserializer is mapped by its members

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`).
- **Symptom**: after the fixes of BUG-20261210-21 to -25, a subtype read or written through its `@JsonbTypeInfo` base
  still ignored the codec of its own class: `fromJson({"@type":"order","qty":-5,"approved":true}, Item.class)` with
  `@JsonbTypeDeserializer(StrictOrder.class)` on the subtype bound `-5` and `approved`, and `toJson(dog, Animal.class)`
  with `@JsonbTypeSerializer(MaskDog.class)` on `Dog extends Animal` wrote `"secret":"s3cr3t"`, also as a member typed
  `Animal` or `List<Animal>`. Records below an interface were affected on read.
- **Minimal reproduction**:
  `ClassLevelCustomisationsTest.a_subtype_that_declares_its_codec_is_mapped_by_it_below_its_type_info`,
  `a_subtype_of_a_class_base_that_declares_its_serializer_is_written_by_it`.
- **Cause**: the per-subtype writer and reader of the polymorphic dispatch did not call `declaredWriter` /
  `declaredReader` on the concrete class.
- **Fix**: the codec the concrete class declares writes the whole value, without the discriminators, and reads the
  object after them (the reader is given a parser that replays its `START_OBJECT`).
- **Change of behaviour**: such a subtype is written as its serializer or adapter writes it, without a discriminator;
  what it writes reads back through the subtype, not through the base, unless the serializer writes the discriminator
  itself.

## BUG-20261210-26 — Codegen: a `@JsonbStatic` record ignores the adapter, serializer or deserializer it declares

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-codegen-apt` (`JsonbStaticProcessor`).
- **Symptom**: a record annotated `@JsonbStatic` and `@JsonbTypeAdapter`, `@JsonbTypeSerializer` or
  `@JsonbTypeDeserializer` got a binding that wrote and read its components; the root path of `Jsonb` uses a
  generated binding before the runtime, so the annotation was never applied (a masking serializer leaked the value).
  The bindings of the types REST resources exchange were not affected: `RestBindings` leaves a class carrying one of
  these annotations to the runtime.
- **Minimal reproduction**:
  `JsonbStaticProcessorDiagnosticsTest.a_record_that_declares_its_serializer_adapter_or_deserializer_is_a_compile_error`.
- **Cause**: `processRecord` checked the components only, not the annotations of the record.
- **Fix**: such a record is a compile error that names the annotation and says to remove `@JsonbStatic`.
- **Change of behaviour**: a build that had both annotations on a record now fails, where it generated a binding that
  ignored the declared one.

## BUG-20261210-25 — JSON-B: `@JsonbTypeDeserializer` on a class is ignored

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry`).
- **Symptom**: a deserializer declared on the class itself was never called; the class was read by the default
  mapping, through every public setter and field. A deserializer meant to validate a value or to restrict the members
  a client sets was bypassed: `@JsonbTypeDeserializer(StrictOrder.class) class Order`, which refuses `qty < 0` and
  never sets `approved`, bound `{"qty":-5,"approved":true}` as `qty=-5, approved=true`.
- **Minimal reproduction**: `ClassLevelCustomisationsTest.a_class_deserializer_reads_the_class_as_the_root_and_as_a_member`.
- **Cause**: the annotation was looked up on members only (setters, fields, creator parameters), never on the type
  in `resolveClassNow`.
- **Fix**: `resolveClassNow` builds the reader of a type from its `@JsonbTypeAdapter` or `@JsonbTypeDeserializer`
  before any default mapping, polymorphism included; the deserializer gets the parser before the value, as one
  registered in `JsonbConfig`. A member's own annotation and a `JsonbConfig` registration still win.

## BUG-20261210-24 — JSON-B: `@JsonbTypeAdapter` on a class is ignored

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`).
- **Symptom**: `@JsonbTypeAdapter(TokenAdapter.class) class Token` was written `{"value":"secret-token"}` instead of
  the adapter's `"redacted"`, as the root and as a member, and read by its members without the adapter. The reference
  page promised "Adapter on a property or class".
- **Minimal reproduction**: `ClassLevelCustomisationsTest.a_class_adapter_writes_and_reads_the_class_wherever_it_appears`.
- **Cause**: the annotation was looked up on members only.
- **Fix**: `resolveClassNow` of both registries builds the adapter's writer and reader for a type that declares one,
  as for a member.

## BUG-20261210-23 — JSON-B: `@JsonbTypeSerializer` on a class or an interface is ignored

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`).
- **Symptom**: `@JsonbTypeSerializer(MaskCard.class) class Card` was written `{"number":"4111111111111111"}` as the
  root, as a member and as an element of a list, instead of the masked value; a serializer meant to hide a value
  leaked it.
- **Minimal reproduction**:
  `ClassLevelCustomisationsTest.a_class_serializer_writes_the_class_as_the_root_as_a_member_and_as_an_element`,
  `an_interface_serializer_writes_the_members_the_interface_types`.
- **Cause**: the annotation was looked up on members only; a member typed by an interface was always written by the
  class of its value.
- **Fix**: `resolveClassNow` builds the serializer's writer for a type that declares one; a member typed by an
  interface that declares an adapter or a serializer is written by it.
- **Still open** (all three fixed since: BUG-20261210-104, BUG-20261210-105, BUG-20261210-103):
  - The annotation of a superclass or an interface does not apply to a value written by its own class:
    `toJson(new Login())`, where `Login implements Credential` and `Credential` carries
    `@JsonbTypeSerializer(Hidden.class)`, writes the password; so does a member typed `Object` or by the class. Only a
    value written as the annotated type (its declared type, or the type given to `toJson`) gets it. Applying the
    supertype's serializer to every subclass would make the common serializer that hands a subclass value to
    `ctx.serialize` call itself until the stack overflows, and a deserializer of a supertype cannot build the
    subclass; the specification names the type. Annotate the class, or write the value as the interface.
  - A serializer, deserializer or adapter registered in `JsonbConfig` for the type or any supertype of it wins over
    the annotation of the type: a serializer registered for `Object` replaces a masking `@JsonbTypeSerializer`. Kept
    as it was: the specification does not order the two, and the configuration is the application's own choice.
  - A serializer of a type that hands a value of that type to its context recurses until the stack overflows (a
    `JsonbException`).

## BUG-20261210-22 — JSON-B: a `@JsonbTypeInfo` subtype is written past the visibility strategy and without the customisations of its properties

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-jsonb` (`RuntimeBindingRegistry`).
- **Symptom**: a class below a `@JsonbTypeInfo` type was written by its own code path: the visibility strategy
  (`JsonbConfig` or `@JsonbVisibility`) did not hide its members, and the `@JsonbTypeAdapter`, `@JsonbTypeSerializer`,
  `@JsonbDateFormat`, `@JsonbNumberFormat` and inherited `@JsonbNillable` of its properties were not applied: a
  property behind a masking serializer was written in clear. The same class without the `@JsonbTypeInfo` parent was
  written correctly. The properties were rebuilt at every write.
- **Minimal reproduction**:
  `PolymorphicSubtypeMembersTest.a_subtype_writes_the_members_of_the_same_bean_without_a_type_info`,
  `a_visibility_strategy_hides_the_members_of_a_subtype_too`.
- **Cause**: `polymorphicWriter` used `propertiesFromPojo`, a reduced copy of `resolvePojo` that only skipped hidden
  getters and transient fields.
- **Fix**: the properties of a subtype bean are those `resolvePojo` builds (`pojoProperties`), computed once per class
  in a `ClassValue`; the polymorphic writer writes them after its discriminators. Records were not affected.

## BUG-20261210-21 — JSON-B: a `@JsonbTypeInfo` subtype is read through hidden setters and fields (mass assignment)

- **Date**: 2026-12-10
- **Status**: FIXED (branch `fix/champollion-jsonb-typeinfo`).
- **Module**: `champollion-jsonb` (`RuntimeReadRegistry`).
- **Symptom**: a bean below a `@JsonbTypeInfo` type was read through every public setter and every public field:
  `{"@type":"user","name":"eve","admin":true,"role":"root","pin":"9999"}` read as the base or as the subtype set a
  property whose getter and setter are `@JsonbTransient` (`admin`), one whose field is `@JsonbTransient` (`role`) and
  one whose field is `transient` (`pin`), and a visibility strategy hid nothing. The same class without the
  `@JsonbTypeInfo` parent set none of them. The setters were looked up again at every read.
- **Minimal reproduction**: `PolymorphicSubtypeMembersTest.a_subtype_reads_only_the_members_the_same_bean_reads`,
  `a_visibility_strategy_hides_the_members_of_a_subtype_too`.
- **Cause**: `readMembersOnly` used `subtypeWriters`, which took every public one-argument setter and public field
  without the checks of `resolvePojo` (`isHiddenSetter`, transient getters, visibility, member adapters and formats).
- **Fix**: the members of a subtype bean are those `resolvePojo` reads (`beanWriters`); the reader of each subtype
  (bean, creator or record) is built once per class in a `ClassValue` and reads the members after the
  discriminators.

## BUG-20261209-127 — Protobuf: a failed nested parse keeps its depth and limit, map entries ignore wire types

- **Date**: 2026-12-09
- **Status**: FIXED (branch `fix/champollion-protobuf-limits`).
- **Modules**: `champollion-protobuf` (`RuntimeBinding`), `champollion-protobuf-codegen` (`ProtobufStaticProcessor`).
- **Symptom**:
  1. When an embedded message failed to parse, neither the recursion depth nor the limit it had pushed was given
     back: a caller that caught the failure and read on from the same stream (length-delimited messages, a tolerant
     reader) had a recursion limit shrunk by every level it left, and the limit of the innermost message. A failure
     50 levels down made the next message, a chain at the limit, fail with "too many levels of nesting"; a failure in
     a map value left the depth at 21. Same in the `readNested` the processor generates, and for packed repeated
     fields.
  2. `RuntimeBinding.readMapEntry` read the key (field 1) and the value (field 2) of an entry as their types whatever
     their wire types: a VARINT read as a string length took the bytes after it for the string (`08 01 10 02 'A' 'B'`
     read as `{1: "AB"}`), and a message value sent as a VARINT 0 read as an empty message.
- **Minimal reproduction**: `FailedNestedParseTest`; `ProtobufStaticProcessorTest.a_failed_nested_parse_gives_back_its_depth`.
- **Cause**: `incrementRecursionDepth`/`decrementRecursionDepth` and `pushLimit`/`popLimit` paired without
  `finally`; no wire type check in map entries.
- **Fix**: every embedded message, map entry and packed field gives back its depth and limit in a `finally`, in the
  runtime and in the generated parser (`incrementRecursionDepth` counts before it refuses, so the decrement is in the
  same `finally`). The key and value of a map entry must have the wire type of their type, as an ordinary field:
  another one throws `MalformedProtobufException` ("invalid wire type"). protobuf-java skips such a key or value as
  unknown instead; the reflective runtime already refuses a wrong wire type on an ordinary field, and the map entry
  follows it.
- **Change of behaviour**: a map entry whose key or value has another wire type than its type is refused, where it
  was read. Parsers generated by an earlier release keep working; regenerate them for the `finally`.

## BUG-20261209-126 — Protobuf JSON: content after the document is accepted, a non-string `@type` throws `ClassCastException`

- **Date**: 2026-12-09
- **Status**: FIXED (branch `fix/champollion-protobuf-limits`).
- **Module**: `champollion-protobuf` (`ProtobufJsonRuntime`).
- **Symptom**: `ProtobufJson.fromJson(Point.class, "{\"x\":1} x")` returned `Point(1)`: the reader stopped after the
  first value and never looked at the rest (`{...} {...}`, `{...}]`, `1 2` for a `Value` alike). An `Any` whose
  `@type` is a number, `null`, a boolean, an object or an array threw `ClassCastException` (from
  `JsonObject.getString`) instead of the `UncheckedIOException` of every other malformed `Any`.
- **Minimal reproduction**: `JsonDocumentShapeTest`.
- **Cause**: `fromJsonString` returned as soon as the message was read; `readAnyFromObject` called `getString` on a
  member of any type.
- **Fix**: after the message, the parser must be at the end of the input (white space allowed); anything else, a
  syntax error there included, is an `IOException` ("Unexpected content after the JSON document"). `@type` is
  checked to be a JSON string before it is read.
- **Change of behaviour**: such documents are refused where they were read, or failed with another exception.

## BUG-20261209-125 — Protobuf: `Protobuf.parser` runs a `ServiceLoader` lookup at every call

- **Date**: 2026-12-09
- **Status**: FIXED (branch `fix/champollion-protobuf-limits`).
- **Module**: `champollion-protobuf` (`Protobuf`).
- **Symptom**: `Protobuf.parser(Class)` created a `ServiceLoader` and instantiated every `ParserProvider` at each
  call, uncached. The parser `@ProtobufStatic` generates calls it for every embedded message it reads, so a message
  made of many empty embedded messages (2 bytes each) cost one lookup per 2 bytes; `ProtobufJsonRuntime` and
  `Any.unpack` call it per value too. The lookup used the context class loader alone: a static parser the record's
  own class loader lists was not found from a context that does not see it.
- **Minimal reproduction**: `ParserLookupTest` (two calls returned two parsers);
  `ProtobufStaticProcessorTest.the_static_parser_is_found_in_the_class_loader_of_its_type` (the runtime parser was
  returned for a generated record loaded by a class loader the context does not see). No test measures the cost of
  a call.
- **Cause**: no cache in `Protobuf.parser`.
- **Fix**: the parser of a class is looked up once, in a `ClassValue` (the entry dies with the class of a discarded
  application layer, as in BUG-20261102-02): the providers of the context class loader first, as before, then those
  of the class loader of the type, else the reflective runtime, whose answer is kept too. The generated parsers keep
  calling `Protobuf.parser` for a nested message, which is now a `ClassValue` read; referencing the nested type's
  `$$Parser` directly would tie the generated code to a parser the nested type's own build may not have generated.
- **Change of behaviour**: the parser of a class no longer changes with the context class loader of later calls; a
  static parser in the record's own class loader is used where the runtime parser was.

## BUG-20261209-124 — Protobuf JSON: an `Any` holding an `Any` is encoded again at every level it is read

- **Date**: 2026-12-09
- **Status**: FIXED (branch `fix/champollion-protobuf-limits`); the part left *Still open* below is BUG-20261210-61.
- **Module**: `champollion-protobuf` (`ProtobufJsonRuntime`).
- **Symptom**: reported as an unbounded unwrapping of `Any` inside `Any`, with a copy of the payload per level, on
  write (binary to JSON) and on read. The depth and the write side were fixed in the meantime (BUG-20261204-10:
  100 levels on read; BUG-20261205-89: 100 levels and a budget of unpacked bytes on write); their tests reproduce the
  reported shapes (1,000 and 20,000 levels, a 2 MB payload under 98 `Any`) and pass. What remained: `fromJson` of
  an `Any` chain at the limit encoded each level on its own (`Protobuf.toByteArray` of the inner `Any`), copying the
  payload once per level: a 356 KB document of 100 `Any` around a 256 KB `BytesValue` allocated 31 MB, 120 times
  the payload. `google.protobuf.Any` is always registered, so no application type is needed.
- **Minimal reproduction**: `AnyChainJsonTest.reading_a_chain_does_not_copy_the_payload_at_every_level`.
- **Cause**: `wktAnyValue` returned the encoded bytes of the inner `Any`, which the outer level wrapped by encoding
  again.
- **Fix**: an `Any` read from JSON is kept as its parts until the top of the chain (`AnyParts`: the type URL, the
  innermost payload, the type URLs of the `Any` wrapped around it), and the chain is encoded once into one array of
  its exact size, as the binary encoder writes it (empty type URL or value left out). The same document now
  allocates 5.5 MB, the parse included. `AnyChainJsonTest` checks the bytes against the chain built message by
  message, and the JSON written back, at 1 to 101 levels, with empty and opaque inner `Any`.
- **Not changed**: the JSON writer still parses `any.value()` on a stream of its own; its path depth (BUG-20261205-89)
  bounds the recursion, and making the stream inherit the depth would refuse, for a `Value` nested in lists, a depth
  the JSON reader accepts (the binary format counts two levels per list, JSON one). The JSON nesting limit of
  `champollion-jsonp` (500) is above the 200 JSON levels the reader already allows inside an `Any`: it adds nothing
  here.
- **Still open** (reproduced in review): a chain through an application message (a message holding an `Any` that
  holds the message again) is still encoded per level, `Protobuf.toByteArray` of each record: 100 levels around a
  256 KB payload, through a message with a repeated `Any` field, allocate 32 MB. At most 100 levels, and each copy is
  dropped once the level above holds it, so the allocation grows with the depth times the payload and the live
  memory does not. Suggested fix: a budget on the bytes the reader re-encodes along one path, as the writer's
  (BUG-20261205-89): 16 times the outermost value, with a floor of 1 MiB. Fixed as BUG-20261210-61.

## BUG-20261209-123 — Protobuf: the stream decoder allocates the length a peer declares, and has no size limit

- **Date**: 2026-12-09
- **Status**: FIXED (branch `fix/champollion-protobuf-limits`).
- **Module**: `champollion-protobuf` (`CodedInputStream`, `MalformedProtobufException`).
- **Symptom**: `Parser.parseFrom(InputStream)` allocated `new byte[size]` for a length-delimited field as soon as it
  read the length, before any byte of the value: a 6-byte message declaring 256 MiB allocated 256 MiB, then failed as
  truncated. The array decoder checks the bytes present first; the stream decoder cannot, and had no limit on the
  bytes it reads in all (`getBytesUntilLimit()` is `Integer.MAX_VALUE` at the top level). It was reached from string
  and bytes fields, from `skipField` (an unknown field was copied even when nothing recorded it) and from unknown
  groups. Past 2 GiB read, its position counter would also wrap.
- **Minimal reproduction**: `StreamDecoderMemoryTest`. Before the fix, four 5-byte messages declaring 48 MiB allocated
  1 GiB; a stream had no size limit.
- **Cause**: `StreamDecoder.readRawBytes` sized its array from the declared length; no total bound.
- **Fix**: a value longer than the buffer is read in chunks of 4 KiB straight from the stream and joined at the end,
  so memory grows with the bytes received (as protobuf-java does above its buffer size); a value within the buffer
  size is allocated at once. A stream decoder reads 64 MiB at most (`CodedInputStream.DEFAULT_SIZE_LIMIT`, the
  former default of protobuf-java): a length that would pass it is refused before it is read, and a stream that goes
  on past it is refused when the reader gets there (one byte is read to tell its end from more), with a
  `MalformedProtobufException` ("size limit"). `CodedInputStream.setSizeLimit(int)` (new) sets it for one stream, the
  system property `io.vidocq.champollion.protobuf.maxStreamSize` for the streams created after it (a positive
  decimal integer; any other value is ignored). `skipField` skips an unknown length-delimited field with
  `skipRawBytes` when no recorder is given.
- **Second defect, found while fixing**: `pushLimit` added the declared length to the position before comparing it
  with the current limit. A length near `Integer.MAX_VALUE` wrapped the sum to a negative limit, accepted: the
  embedded message read as empty, its limit was popped, and the bytes it claimed were read as fields of the enclosing
  message, from an array and from a stream (`a_length_that_overflows_the_position_is_truncated_not_an_empty_message`:
  a message whose nested length wraps set the outer `flag` from the nested bytes). protobuf-java refuses it. Both
  decoders now compare the length with what is left before the limit, and fail as truncated.
- **Found in review**:
  - a caller reading many length-delimited messages through one decoder had no way to bound each message rather than
    the whole stream: `resetSizeCounter()` (new, as in protobuf-java) restarts the count from the current position. It
    is refused with an `IllegalStateException` inside a pushed limit (measured from where the count started), and does
    nothing on a decoder over an array. The stream decoder computes what is left before its limits in `long`, as the
    count is negative after a reset. Test: `reset_size_counter_restarts_the_count_between_messages`.
  - `CodedInputStream.newInstance(byte[], offset, length)` checked `offset + length > data.length`: the sum wrapped
    for a length near `Integer.MAX_VALUE`, and a slice past the array was accepted. It now compares the length with
    what the array has after the offset. Test: `an_array_slice_past_the_array_is_refused_even_when_the_sum_overflows`.
- **Change of behaviour**: a message read from an `InputStream` larger than 64 MiB is refused unless the limit is
  raised. Reading a large value from a stream costs about twice its size while it is read (chunks, then the joined
  array), where it cost its size. New API: `setSizeLimit`, `resetSizeCounter`, `DEFAULT_SIZE_LIMIT`,
  `SIZE_LIMIT_PROPERTY`; no break.

## BUG-20261206-109 — JSON: no nesting depth limit, a deep body ends in StackOverflowError

- **Date**: 2026-12-06
- **Status**: FIXED.
- **Modules**: `champollion-jsonp` (`ChampollionJsonParser`, `ChampollionJsonProvider`, new `NestingLimits`); every
  reader above the parser is bounded through it. `champollion-jsonb` (`ChampollionJsonb`: the stack overflow net).
  Both modules are compiled with `-XDstringConcat=inline`.
- **Symptom**: the parser follows any depth (one bit per open container), but the readers above it recurse once per
  level: `getValue()` / `getObject()` / `getArray()`, the JSON-B runtime readers (`RuntimeReadRegistry`, records,
  beans, `Object`, `List`, `Map`, `JsonValue`), the bindings generated for REST resource types (`RestBindingEmitter`)
  and for `@JsonbStatic` records (`JsonbStaticProcessor`). A body of a few hundred kilobytes nesting a record 20,000
  levels deep ended in `StackOverflowError` on a virtual thread. `JsonReader.read()` builds iteratively and read a
  document a million levels deep, which every later `toString`, writer, `equals` or `hashCode` then overflowed on.
- **Minimal reproduction**: `DeepBodyBindingsTest` (champollion-codegen-apt: generated, `@JsonbStatic` and runtime
  readers, 40,000 levels), `JsonbNestingLimitsTest` (champollion-jsonb, 100,000 levels), `NestingLimitsTest`
  (champollion-jsonp). With the limit lifted, the first two fail with `StackOverflowError`.
- **Cause**: no bound on the nesting depth of a parsed document.
- **Fix**: the parser refuses to open an object or an array beyond 500 levels with a `JsonParsingException` naming the
  property `io.vidocq.champollion.jsonp.maxNestingDepth` and the location. The system property is read when a parser
  is created and at each `reset`, so the parser a `Jsonb` keeps follows it; it is read as a decimal number, and a
  value that is no positive decimal integer is ignored. The same name is a property of `Json.createParserFactory` and
  `Json.createReaderFactory` (listed by `getConfigInUse()`); there, a value that is no positive integer is refused with
  an `IllegalArgumentException`.
  - *Default*: a first version took the 1,000 of Parsson and Jackson. On a stack of 1 MB (the default of a Linux
    x86_64 JVM, and of its virtual threads), a review found a record with an `Optional` component read or written at
    1,000 levels overflowing, a polymorphic `@JsonbTypeInfo` type with an `Optional` field written overflowing beyond
    about 921 levels, and a plain record at 1,000 levels with 1 % of the stack to spare. At 500 each of these shapes,
    read and written back, uses a little more than half of 1 MB: `JsonbNestingLimitsTest` and `DeepBodyBindingsTest`
    run them at the limit on a platform thread of a 1 MB stack, whatever the host.
  - *Safety net*: `ChampollionJsonb.readValue` and `writeValue`, which every `fromJson` and `toJson` goes through,
    turn a `StackOverflowError` into a `JsonbException` (constant message, the error as cause): an object graph built
    in memory has no limit, and the property may be raised past what the stack holds.
  - *Error messages linked at the bottom of the stack*: a refusal is raised at the deepest point of the readers. In
    the review, with `-Xss1m`, when it was the first parse error of the JVM, the `invokedynamic` string concatenation of
    the parser's message (`ChampollionJsonParser.parsing`) overflowed in its bootstrap; the JVM records that failure
    for the call site, and from then on every parse error, a plain syntax error too, threw `BootstrapMethodError`
    (cause `StringConcatException`) instead of `JsonParsingException`. `champollion-jsonp` and `champollion-jsonb` are
    now compiled with `-XDstringConcat=inline`: no string concatenation of theirs bootstraps anything.
    `FirstParseErrorOnADeepStackTest` checks the class files of both modules (red on the earlier build: 32 classes), and
    sweeps the first refusal of a fresh JVM (own surefire execution, `-Xss1m`) across the edge of the stack; that sweep
    did not reproduce the poisoning on macOS aarch64 with the earlier build, the scan is the check that holds.
- **Change of behaviour**: a document nesting more than 500 objects and arrays is refused where it was read (by
  `JsonReader`, by the event API, and by JSON-B up to the depth its stack held). JSON-B gives the parser's
  `JsonParsingException` as is, or as the cause of a `JsonbException` where a property reader wraps it. A `fromJson`
  or `toJson` that overflows the stack throws a `JsonbException` instead of a `StackOverflowError`.
- **Still open**:
  - the limit applies to text that is parsed. A structure built in memory (builders, `JsonPointer.add`, `JsonPatch`)
    is not checked; `toString()`, `equals()`, `hashCode()` and the JSON-P writers recurse on it and may overflow on a
    structure much deeper than the limit (read only).
  - `JsonPatch.apply` itself overflows (`ChampollionJsonPointer.mutateRecursive`, one call per pointer token, up to
    10,000 tokens): reproduced in review with a 30 KB patch of four `copy` operations from `""` into the deepest path,
    on the default 2 MB stack. It predates this entry.
  - lambdas and method references first run in an error path deep in the readers still bootstrap an `invokedynamic`
    there; only string concatenation is compiled without one. Generated bindings are compiled by the application's
    own build, with its own string concatenation strategy.

## BUG-20261206-107 — JSON-P: a JSON Patch `copy` makes a kilobyte patch name a document of billions of values

- **Date** : 2026-12-06
- **Statut** : FIXED.
- **Module touché** : `champollion-jsonp` (`ChampollionJsonPatch`, new `PatchLimits`).
- **Symptôme** : `copy` inserts its value by reference, with no bound. On `{"z":[0]}`, n operations
  `{"op":"copy","from":"/z","path":"/z/-"}` each double the text of `/z` and apply in under a millisecond, but every
  later traversal (`toString`, a writer, `equals`, `hashCode`) visits all of it: 262,149 characters for n = 16 (a
  641-byte patch), 16,777,221 for n = 22 (881 bytes), about 17 GB for n = 32 (1.3 KB). A failing `test` also wrote
  both whole values into its exception message, so a `test` on such a value built all that text.
- **Reproduction minimale** : `PatchCopyLimitTest` (`aPatchThatDoublesAnArrayAgainAndAgainIsRefused`,
  `aFailingTestShortensLongValuesInItsMessage`).
- **Cause** : no bound on what the `copy` operations of one `apply` insert; `toString()` of both values in the `test`
  failure message.
- **Correction** : the values the copies of one `apply` insert are summed, each weighed by the length of its compact
  JSON text (strings and keys without their escapes), measured by an iterative walk that stops at the limit; beyond
  1,000,000 characters the patch is refused with a `JsonException` naming the system property
  `io.vidocq.champollion.jsonp.maxPatchCopySize`, which raises it. The property is read as a decimal number
  (`Long.parseLong`, not `Long.getLong`, which reads `010` as 8 and `0x10` as 16); a value that is no positive
  decimal integer is ignored. `add`, `replace` and `test` are not counted: their value is in the patch and costs its
  own text; `move` removes what it inserts. The `test` failure message keeps 100 characters of each value and of the
  path, one less when the cut would split a surrogate pair; an unknown operation name is cut the same way.
- **Change of behaviour** : a patch whose copies insert more than a million characters of JSON in one `apply` is
  refused, where it applied. The `test` failure message is unchanged for short values.
- **Reste ouvert** : each `add`, `copy`, `move` or `remove` copies the container it changes (the values are
  immutable), so a patch of many operations on one large array costs the product of their number and the array's
  size. That cost is bounded by the size of the patch and of the document, not amplified by `copy`.

## BUG-20261205-103 — Codegen: a generated REST binding exposes a property another class of the hierarchy hides

- **Opening date**: 2026-12-05
- **Status**: FIXED (pull request of `fix/champollion-hidden-properties`)

### Symptom

The `<Type>$$Binding` generated for the types REST resources exchange, used first under the default configuration,
wrote and read properties the runtime hides when the hiding member sits on another class of the hierarchy than the
members the binding models. The processor emitted no note.

### Minimal reproduction

`HiddenPropertiesBindingsTest`, each type compared with the runtime mapping of the same classes:

- `Restricted extends Account` overrides `getRole()`/`setRole()` with `@JsonbTransient`: the binding wrote
  `{"name":"bob","role":"admin"}` and read `role`; the runtime writes `{"name":"bob"}` and ignores it.
- `Exposed extends Holder`, `Holder` declaring `transient String pin` and `@JsonbTransient String secret`, `Exposed`
  their public accessors: the binding wrote and read both.
- `Shadow extends PublicBase`, a protected `getCode()` over the public field `code` of `PublicBase`: the binding
  wrote and read `code`, which the non-public getter hides at run time.
- `Keyed`, a public static field `key` and public `getKey()`/`setKey()`: the runtime hides the property (its
  underlying field is static), the binding ignored static fields and wrote it.

### Cause

`RestBindings.classProperties` models one class at a time: `levelProperties` pairs accessors with a field of the same
class only and skips static fields, a class whose members are all transient contributes nothing to the duplicate
check, and a non-public accessor counts only against a public field of its own class. The runtime decides over the
whole hierarchy (`findFieldByName` walks the superclasses, the most specific accessor and the methods it overrides).

### Fix

`hiddenAcrossHierarchy` runs before the classes are modelled: a property whose members (field of any visibility,
getter or setter of any visibility) sit on several classes, one of which hides or customises it (a `transient` field,
a non-public accessor, any JSON-B annotation), or a property a static field names, leaves the type to the runtime with
a note saying why. A property spread over a hierarchy that hides and customises nothing (a private field in a
superclass, public accessors in a subclass) keeps its binding. A type that kept a binding with a JSON-B annotation on
a superclass's private field now keeps the runtime, which honours that annotation (the binding ignored it).
Tests, red before the fix: `HiddenPropertiesBindingsTest` (`accessorsASubclassOverridesAsTransientAreHidden`,
`accessorsOverATransientFieldOfASuperclassAreHidden`, `aPublicFieldOfASuperclassANonPublicGetterHidesIsHidden`,
`accessorsOverAStaticFieldAreHidden`).

---

## BUG-20261205-102 — JSON-B: `@JsonbTransient` on an overridden or implemented accessor is lost

- **Opening date**: 2026-12-05
- **Status**: FIXED (pull request of `fix/champollion-hidden-properties`)

### Symptom

A getter or setter marked `@JsonbTransient` in a superclass or an interface exposed its property again as soon as a
subclass overrode it, or a class implemented it, without repeating the annotation. `@JsonbProperty` and the formats
were already inherited that way (BUG-20261029-02); `@JsonbTransient` was not, so a property the application hides was
written and read.

### Minimal reproduction

```java
class TBase { public String name = "n"; @JsonbTransient public String getToken() { ... } public void setToken(String t) { ... } }
class TSub extends TBase { @Override public String getToken() { return "sub-token"; } }
jsonb.toJson(new TSub());                 // {"name":"n","token":"sub-token"}; TBase alone: {"name":"n"}
jsonb.fromJson("{\"token\":\"x\"}", TSub.class); // token set to "x"

interface Secretive { @JsonbTransient String getSecret(); }
class WithSecret implements Secretive { public String name = "n"; public String getSecret() { return "iface-secret"; } }
jsonb.toJson(new WithSecret());           // {"name":"n","secret":"iface-secret"}
```

The setter side did the same (`@JsonbTransient` setter overridden without it: the property was read), so did the
setters applied after a `@JsonbCreator`, the polymorphic writer (`@JsonbTypeInfo`), and a record whose accessor
implements a `@JsonbTransient` interface method (`interface HasPin { @JsonbTransient String pin(); }`).

### Cause

`RuntimeBindingRegistry.hidesProperty`, `RuntimeReadRegistry.isHiddenSetter`, `addSetterWriters` (the getter check),
`extraSetterProperty` and both `isJsonbTransient(RecordComponent)` looked for the annotation on the most specific
declaration only, where the other customisations go through `overriddenWith`. The polymorphic writer
(`propertiesFromPojo`) checked only the method's own annotation and none of the other hiding rules.

### Fix

`RuntimeBindingRegistry.isTransientAccessor` looks the annotation up with `overriddenWith` (the method, then the
methods it overrides along the superclasses, then the interface methods it implements), and every check above uses
it. The polymorphic writer applies `hidesProperty`, so it also hides a getter over a transient, static or
`@JsonbTransient` field, as the plain writer does. The code generated at build
follows: `JsonbStaticProcessor` treats a record component whose accessor implements a `@JsonbTransient` interface
method as transient, and `RestBindings` leaves to the runtime a record whose accessor implements an annotated
interface method (classes already were). JSON-B 3.0 says nothing on annotations of overridden methods; §4.1.1 says a
`@JsonbTransient` JavaBean property must not be processed, and Champollion already treats an override as the same
property for the other annotations.

Behaviour change: an override cannot make visible a property its superclass or interface marks `@JsonbTransient`.
Tests, red before the fix: `InheritedTransientTest` (7), `HiddenPropertiesBindingsTest.aRecordAccessorThatImplements…`
and `aStaticRecordAccessorThatImplements…`.

### Second defect, found in review: the lookup missed generic and inherited declarations, and hid too much

The first fix looked for the overridden declaration by its exact erased signature, from the method's declaring class:

- `interface HasRole<T> { @JsonbTransient void setRole(T r); }` implemented by `Member.setRole(String)`: `role` was
  read (the interface method erases to `setRole(Object)`);
- `CEntity<ID> { @JsonbTransient void setId(ID id) }`, overridden by `setId(Long)` in a class read through a
  `@JsonbCreator`: `id` was set after the creator;
- `class Sub extends PlainBase implements Secretive`, `getSecret()` inherited from `PlainBase` implementing the
  transient `Secretive.getSecret()` in `Sub` only: `secret` was written and read;
- a regression: a static `@JsonbTransient` interface method, and a package-private `@JsonbTransient` method of a
  superclass in another package, hid a public getter of the same name that does not override them.

Older defects of the same family, reproduced at the same time:

- a type read through a `@JsonbCreator` applied a setter after it although its getter was `@JsonbTransient`, or its
  field `transient` or static (`extraSetterProperty` only checked a `@JsonbTransient` field);
- a transient getter dropped its setter on read without hiding the property, so a public field of the same name, or a
  non-public one a `@JsonbVisibility` strategy shows, was read instead.

Fix: `overriddenWith(type, m, annotation)` walks from the bound type (its superclasses, then its interfaces and theirs)
and matches a declaration by name, number of parameters and parameter types `m`'s are assignable to; it skips static
and private declarations, and package-private ones of another package. A transient getter puts its property in the
hidden properties of the reader, so no setter, public field or field a visibility strategy shows reads it, and the
setters and public fields applied after a `@JsonbCreator` follow the hidden properties of the plain reader. The
generated bindings already agreed with the runtime for these shapes (they leave a type with an annotated interface
method, or partly transient members, to the runtime); `HiddenPropertiesBindingsTest` now checks each of them against
the runtime.

Behaviour change: an overload whose parameter types are assignable to those of a `@JsonbTransient` method of the
hierarchy (same name and arity) names the same bean property and is hidden too. A public field whose getter is
`@JsonbTransient` is no longer read. Tests, red before this fix: 9 of `InheritedTransientTest`
(`an_implementation_of_a_generic_transient_interface_setter_is_not_read`,
`an_override_of_a_generic_transient_setter_is_not_read_after_a_creator`,
`an_inherited_implementation_of_a_transient_interface_getter_is_hidden`,
`a_static_transient_interface_method_does_not_hide_an_instance_getter`,
`a_package_private_transient_method_of_another_package_does_not_hide_a_public_getter`,
`a_transient_getter_hides_the_setter_applied_after_a_creator`, `a_transient_field_hides_the_setter_applied_after_a_creator`,
`a_visibility_strategy_does_not_read_the_field_of_a_transient_getter`,
`a_public_field_is_not_read_when_its_getter_is_transient`).

### Still open: the other annotations are not looked up as widely (found in review, not fixed here)

`@JsonbProperty` and the formats still go through `overriddenWith(m, annotation)`, which walks from the class that
declares the accessor rather than from the bound type, and the read side looks for a format on the setter only:

- a `@JsonbProperty` on an interface getter that a class implements through a getter inherited from its superclass
  is not applied: the property is written under its plain name;
- a `@JsonbNumberFormat` on a generic interface setter is not applied on read by the class that implements it with a
  concrete type.

Neither exposes a hidden property. The generated bindings leave a type with an annotated interface method to the
runtime, so they agree with it.

---

## BUG-20261205-89 — Protobuf: writing nested `Any` payloads as JSON recurses without a bound

- **Opening date**: 2026-12-05
- **Status**: FIXED (pull request of `fix/champollion-protobuf-recursion`)

### Symptom

`ProtobufJson.toJson` of a message holding an `Any` whose value holds an `Any`, and so on, throws a
`StackOverflowError` once the chain is a few thousand levels deep. Parsing such a message from the wire is cheap and
passes the recursion limit: the value of an `Any` is a `bytes` field, never parsed by the binary reader. The JSON
writer unpacks each value on a new stream whose depth starts at 0, and recurses into it with no bound.

### Minimal reproduction

```java
// 20,000 Any nested in one another's value, about 900 KB
Any deep = Protobuf.parser(Any.class).parseFrom(nestedAnyBytes(20_000));
ProtobufJson.toJson(deep); // StackOverflowError
```

### Cause

`ProtobufJsonRuntime.writeAny` parsed `Any.value` and wrote the result through `writeWktAsValue` or
`writeMessageBody`, which reached `writeAny` again for the next `Any`, without counting levels. The JSON reader bounds
the same chain at 100 levels (BUG-20261204-10); the writer had no counterpart.

### Fix

The writer counts levels as the reader does: a message held by a field is one level down, an `Any` and the message it
flattens are one level, the `value` of a well-known type in an `Any` is one level down. An `Any` more than
`CodedInputStream.DEFAULT_RECURSION_LIMIT` (100) levels below the top one fails with an `UncheckedIOException`
("too many levels of nesting"). A chain of 100 messages each holding the next in an `Any` round-trips, as long as
it stays within the memory budget below. Tests, red before the fix: `NestingDepthTest.Json.writing_*`.

### Second defect, found in review: the copies multiply the memory

Bounding the depth left the memory: each level parses the value of its `Any`, which copies every level below it, and
all those copies stay live until the innermost level is written. A 2.1 MB wire message of 99 `Any` nested in one
another, the payload at the bottom, kept about 200 MB live while it was written.

The writer now also counts the bytes of `Any` values it unpacks along the path from the top message: at most 16 times
the value of the outermost `Any` of the path, or 1 MiB if that is more. Past it, writing fails with an
`UncheckedIOException` ("would unpack more than … bytes of nested Any values"), as for the depth. A large payload in a
few `Any` still round-trips, and so do the chains of the tests above. Tests, red before the fix:
`NestingDepthTest.Json.writing_an_any_chain_that_copies_a_large_payload_at_every_level_is_rejected`; green before and
after: `writing_a_large_payload_in_a_few_any_round_trips`.

---

## BUG-20261205-88 — Protobuf: an unknown group recurses without a limit, and its fields become fields of the message

- **Opening date**: 2026-12-05
- **Status**: FIXED (pull request of `fix/champollion-protobuf-recursion`)

### Symptom

Two defects of the binary reader on a group (wire types 3 and 4) of a field number the message does not know:

1. `CodedInputStream.skipGroup` and `skipField` called each other once per nested group, with no depth counter: a
   few hundred kilobytes of START_GROUP tags threw a `StackOverflowError` instead of a `MalformedProtobufException`,
   from a record parsed by the runtime, from a parser `@ProtobufStatic` generated, or from `skipField` itself.
2. The fields inside an unknown group were recorded in the `UnknownFieldSet` under their own numbers, as if they were
   fields of the message, and written back after the known fields. A peer that validates a message and forwards it
   forwarded a different one: `name = "alice"` followed by group 99 holding `1: "admin"` read `name = "alice"`, then,
   once written and read again, `name = "admin"`.

### Minimal reproduction

```java
record Known(@ProtobufField(number = 1, type = FieldType.STRING) String name, UnknownFieldSet unknownFields)
        implements Message {}
// 0A 05 "alice" | 9B 06 (group 99) | 0A 05 "admin" | 9C 06 (end of group 99)
Known first = Protobuf.parser(Known.class).parseFrom(bytes);                // name = alice
Known second = Protobuf.parser(Known.class).parseFrom(first.toByteArray()); // name = admin
Protobuf.parser(Known.class).parseFrom(nestedStartGroups(100_000));        // StackOverflowError
```

### Cause

`skipGroup` skipped the fields of a group with `skipField(tag, recorder)`, the same call a message uses for its own
unknown fields: a nested group recursed through it, and every field of the group went to the recorder of the message.
`UnknownFieldSet` had no entry for a group at all.

### Fix

`skipGroup` reads a group in one loop, keeping the field numbers of the groups open inside it in an array, and refuses
a group that opens past the recursion limit of the stream, counted after the messages that hold it (100 by default,
`setRecursionLimit` raises it), as protobuf-java does since its fix of the same defect. The recorder gets the group as
one entry of its own field number, its content re-encoded: `UnknownFieldRecorder.recordGroup` (a default method that
drops it, so a recorder of an application still compiles), `UnknownFieldSet.Field.groups()`, and `UnknownFieldSet`
writes it back as a group, between its own tags. Tests, red before the fix: `UnknownGroupTest`; the assertion of
`CodedStreamsRoundTripTest.skip_field_records_every_wire_type_and_skips_groups` that recorded the field of a group
under its own number now expects the group.

### Second defect, found in review: the public builder writes back any content

`UnknownFieldSet.Builder.recordGroup` is public and kept its content unchecked, and `Field.groups()` handed out the
arrays the set writes back. A content holding a stray END_GROUP tag, recorded by hand or written into the array
`groups()` returned, closed the group early when the set was written back, and the fields after it read as fields of
the message: the same smuggling.

`recordGroup` now copies the content and refuses, with an `IllegalArgumentException`, a field number out of range or a
content that is not a sequence of complete fields with balanced groups. The parser records what it has just read
through a package-private method, without checking it again. `groups()` returns copies. Tests, red before the fix:
`UnknownGroupTest.a_group_recorded_by_hand_must_be_balanced`, `a_balanced_group_recorded_by_hand_is_written_back`,
`the_groups_handed_out_are_copies`.

---

## BUG-20261205-92 — JSON-B: a creator parameter reads its `@JsonbDateFormat` in the locale of the machine

- **Opening date**: 2026-12-05
- **Status**: FIXED (pull request of `fix/doc-agent-bugs`)

### Symptom

A `@JsonbCreator` parameter annotated `@JsonbDateFormat("d MMMM yyyy")`, without a `locale` and without
`JsonbConfig.withLocale`, cannot read what a field with the same annotation writes when the machine's locale is not
English-like: `"27 Sep 1822"` fails with a `DateTimeParseException` on a French machine. A field, a property and a
record component use `Locale.ROOT` there, which does not depend on the machine (BUG-20261204-94).

### Minimal reproduction

```java
Locale.setDefault(Locale.FRANCE);
JsonbBuilder.create().fromJson("{\"day\":\"27 Sep 1822\"}", Created.class); // DateTimeParseException
```

### Cause

`RuntimeReadRegistry.dateReaderForParam` passed `Locale.getDefault()` to `RuntimeBindingRegistry.formatLocale` as the
fallback when the configuration has no locale, where every other member passes the configuration's locale, `ROOT`
when it has none.

### Fix

`dateReaderForParam` passes the configuration's locale, as the other members do. Test, red before the fix:
`JsonbConfigLocaleTest.withoutALocaleACreatorParameterDoesNotDependOnTheMachine`.

---

## BUG-20261204-90 — JSON-B: a `PropertyNamingStrategy` object is ignored

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`ChampollionJsonb`, `RuntimeBindingRegistry`, `RuntimeReadRegistry`)
- **Symptôme** : `new JsonbConfig().withPropertyNamingStrategy(String::toUpperCase)` still writes and reads
  `firstSeenYear`. Seen on 0.5.0 and 0.4.0.
- **Reproduction minimale** : `NamingStrategyObjectTest`; `RestBindingsConfigTest` with a generated binding.
- **Cause** : the configured value was kept as its `toString()`, then compared with the predefined names: an object
  matched none of them and fell to "unchanged". Two places did not apply a predefined strategy either: the name of a
  `@JsonbCreator` parameter without `@JsonbProperty`, and the members of a polymorphic class on read (which ignored
  `@JsonbProperty` too), so what the strategy had written was not read back.
- **Correction** : `PropertyNames` holds the names of a configuration, from a predefined strategy or from the
  application's object (JSON-B 3.0 §4.1.3), and every property gets its name there. A name is still computed once, when
  the writer or the reader of its class is built; a `Jsonb` with a strategy does not use the generated bindings, as before.
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-91 — JSON-B: `CASE_INSENSITIVE` reads the exact names only

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`PropertyNames`, `RuntimeReadRegistry`)
- **Symptôme** : under `PropertyNamingStrategy.CASE_INSENSITIVE`, `{"FIRSTSEENYEAR":"1822"}` leaves `firstSeenYear` null.
- **Reproduction minimale** : `CaseInsensitiveNamesTest`; `RestBindingsConfigTest` with a generated binding.
- **Cause** : the strategy was the identity on both sides; the readers look a member up in a `HashMap`.
- **Correction** : under this strategy only, the members of a class, a record or a creator are kept in a map that
  answers the exact name first, then the name whatever its case ("Deserialization will be case insensitive", Javadoc of
  the constant). Names given by `@JsonbProperty` match whatever their case too, as in Yasson. The other configurations
  keep their `HashMap`.
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-95 — JSON-B: an unknown naming strategy name is ignored without a message

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`PropertyNames`)
- **Symptôme** : `withPropertyNamingStrategy("BOGUS")`, a typing mistake for instance, leaves every name unchanged.
- **Reproduction minimale** : `UnknownNamingStrategyTest`.
- **Cause** : the switch on the predefined names answered the Java name by default.
- **Correction** : `JsonbBuilder.build()` throws a `JsonbException` that names the value and the known strategies, as
  Yasson does. A value that is neither a string nor a `PropertyNamingStrategy` is refused the same way.
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-96 — JSON-B: `jsonb.fail-on-unknown-properties` has no effect on records

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`RuntimeReadRegistry`)
- **Symptôme** : with the property set to `true`, `{"nope":1}` is refused for a class and accepted for a record, and for
  the concrete type of a polymorphic value, class or record.
- **Reproduction minimale** : `UnknownPropertyOfRecordTest`.
- **Cause** : the loops reading a record and a polymorphic class skipped an unknown member without asking the
  configuration.
- **Correction** : both call `skipUnknown`, as the loops of a class and of a creator do. The default stays the
  must-ignore policy of JSON-B 3.0 §3.18.
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-97 — JSON-B: the error of a missing creator parameter names `arg1`, not the JSON name

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`RuntimeReadRegistry`)
- **Symptôme** : with `withCreatorParametersRequired(true)`, a document without `first-seen` fails with
  `Missing required @JsonbCreator parameter 'arg1'` when the class is compiled without `-parameters`.
- **Reproduction minimale** : `MissingCreatorParameterTest`.
- **Cause** : the message took the Java name of the parameter.
- **Correction** : it takes the JSON name the parameter is read from (`@JsonbProperty`, else the Java name under the
  naming strategy).
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-94 — JSON-B: `JsonbConfig.withLocale` is not applied to `@JsonbNumberFormat`

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`)
- **Symptôme** : under `withLocale(Locale.FRANCE)`, `@JsonbNumberFormat("#,##0.00")` writes `1,234.50`. The same holds for
  `@JsonbDateFormat("d MMMM yyyy")`. The format of `withDateFormat(format, locale)` is written with its locale, and read
  with the machine's one into a record component or a public field.
- **Reproduction minimale** : `JsonbConfigLocaleTest`.
- **Cause** : an annotation without `locale` took `Locale.ROOT` (`Locale.getDefault()` on a creator parameter) whatever the
  configuration; the reader of the global date format was built without a locale.
- **Correction** : the configured locale is the default one of both annotations (JSON-B 3.0 §4.8: "default locale can be
  customized globally using `withDateFormat` and `withLocale`"), on write and on read, creator parameters included; the
  locale of an annotation wins. Without a configured locale nothing changes: the formats do not depend on the machine.
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-93 — JSON-B: `JsonbConfig.withEncoding` is ignored

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`ChampollionJsonb`)
- **Symptôme** : under `withEncoding("UTF-16")`, `toJson(object, stream)` writes UTF-8; under `withEncoding("ISO-8859-1")`,
  an ISO-8859-1 stream is read as UTF-8 and `é` comes out as `U+FFFD`.
- **Reproduction minimale** : `JsonbEncodingTest`; `RestBindingsConfigTest` with a generated binding.
- **Cause** : the property was never read.
- **Correction** : a stream is written in the configured encoding. A stream is read in it "if the encoding cannot be
  detected automatically" (Javadoc of `withEncoding`): a byte order mark, or the zero bytes of UTF-16 and UTF-32 (JSON-B
  3.0 §3.1, RFC 4627 §3), win over it, and a text with neither is not in UTF-16 nor UTF-32, so it is UTF-8 when one of
  them is configured. Yasson decodes every stream with the configured encoding. A name Java does not know is a
  `JsonbException` when the `Jsonb` is created. Without the property, or with `UTF-8`, the code paths are the same as before.
- **Reste ouvert** : a character the encoding does not have is written as `?`, as `java.io.OutputStreamWriter` and Yasson do.
- **Vérification** : the tests above, red before the fix and green after; full runs in BUG-20261204-92.

## BUG-20261204-92 — JSON-B: a `JsonbDeserializer` that does not read its whole value breaks the document

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-jsonb-config` (Vidocq/vidocq#946)
- **Module touché** : `champollion-jsonb` (`DeserializerParser`, `RuntimeReadRegistry`),
  `champollion-codegen-apt` (`RestBindingEmitter`)
- **Symptôme** : a deserializer that never reads the parser fails with `Expected KEY_NAME, got VALUE_STRING` when it is
  registered with `withDeserializers` or set on a creator parameter. On an annotated property whose value is an object,
  read by the runtime or by a generated binding, it is worse: the members of the unread object are read as members of the
  enclosing bean, and the ones that follow are lost. Registered with `withDeserializers`, the loop of the
  `JsonbDeserializer` Javadoc (`while (parser.hasNext())`) reads the rest of the document and fails with
  `NoSuchElementException`.
- **Reproduction minimale** : `UnreadValueDeserializerTest` (runtime) and `RestBindingsConfigTest` (generated binding).
- **Cause** : the deserializer was given the parser of the document, and whatever it left unread stayed there.
- **Correction** : `DeserializerParser`, the parser given to every deserializer, stands for one value: its `hasNext()`
  is false once the value is read, `next()` then throws `NoSuchElementException`, and what is left of the value when the
  deserializer returns is skipped, the whole value when it read nothing. A registered deserializer still gets its parser
  before the value, but a call that reads a value without `next()` (`getString()`, `getObject()`...) reads that value:
  it gave the name of the member, which would now be taken for the value without an error. It replaces the
  `DepthTrackingParser` of annotated properties. A deserializer called inside the value of another shares its count
  instead of wrapping it: the parsers of nested deserializers no longer pile up (open point of BUG-20261204-09). Without
  a user deserializer, nothing changes in what is executed.
- **Reste ouvert** : a generated binding compiled before this fix calls the deserializer directly: it has to be compiled
  again. A deserializer that takes `getArrayStream()` or `getObjectStream()` must read the stream to its end.
- **Vérification** : the tests above, red before the fix and green after; Champollion modules (JSON-B 413, Codegen APT
  93, architecture 47 tests), Cassini Core 783 and Client 216, Cyrano Core 290, 0 failures; JSON-B TCK 3.0 on the jars
  of the branch: 295 tests, 0 failures, 5 skipped.

## BUG-20261204-09 — JSON-B: every level of nested arrays wraps the parser again, so a token costs its depth

- **Date** : 2026-12-04
- **Statut** : FIXED on `fix/champollion-nested-arrays`
- **Module touché** : `champollion-jsonb` (`PrimedJsonParser`, `RuntimeReadRegistry`: `collectionReader`,
  `collectArray`, `readDynamicArray`, `readMembersOnly`; `ChampollionDeserializationContext`). The bindings generated
  by `champollion-codegen-apt` (REST bindings and `@JsonbStatic`) are fixed through `PrimedJsonParser`, with no
  change to the code they generate: bindings already compiled are fixed too.
- **Symptôme** : reading an array element wrapped the current parser in a new parser giving back the element's first
  event, whose delegate was the wrapper of the enclosing array. Under `n` nested arrays every `next()`,
  `getString()`, `skipObject()`... went through `n` wrappers, so a body nesting a few thousand arrays and then
  carrying many tokens cost depth x tokens of CPU, on a virtual thread that pins its carrier while it computes.
  Reached by any target typed `Object`, `Map<String, Object>`, `List<Object>`, `Object[]`, a type variable, an
  abstract class, and by a type holding a collection of itself (`record Node(String name, List<Node> children)`),
  read by the runtime or by a generated binding.
- **Reproduction minimale** : `NestedArraysCostTest` (runtime) and `NestedBindingsCostTest` (generated bindings).
  Each reads the same tokens flat and under 1,000 (arrays) or 400 (objects) levels, from a source that gives one
  character per read and counts the parser wrappers on the stack at each read; no timing. Before the fix, a read went
  through 1,000 or 400 wrappers deep against 1 or 2 shallow (8 failures).
- **Cause** : three wrapper classes doing the same thing (`PrimedJsonParser`, the runtime's private `PrimedParser`,
  `ReplayJsonParser`), each wrapping whatever parser it was given, wrappers included.
- **Correction** : `PrimedJsonParser` is the only one left. Its constructor never wraps a `PrimedJsonParser` whose
  event has been given back, since that one forwards every call unchanged: it wraps its delegate instead, so a read
  goes through one wrapper at most, whatever the depth. It now answers `currentEvent()` as the two others did (it
  threw `UnsupportedOperationException`, JSON-P's default). An untyped array element is read with no wrapper at all:
  `dynamicValue` takes the event already read.
- **Reste ouvert** : no limit on the nesting depth itself (the recursion of the readers grows with it); a user
  `JsonbDeserializer` that calls `DeserializationContext.deserialize` for a member holding its own type still adds
  one `DepthTrackingParser` per level, which cannot be skipped since it counts the structures (fixed since:
  BUG-20261204-92).
- **Vérification** : the two test classes, red before the fix and green after; Champollion modules verify (JSON-P 742,
  JSON-B 338, Codegen APT 87 tests, 0 failures); JSON-B TCK 3.0: 295 tests, 0 failures, 5 skipped.

## BUG-20261204-10 — Protobuf: a singular embedded message escapes the recursion limit and is copied at each level

- **Date** : 2026-12-04
- **Statut** : FIXED.
- **Module touché** : `champollion-protobuf` (`RuntimeBinding`, `ProtobufJsonRuntime`).
- **Symptôme** : the reflective binary reader buffered each singular MESSAGE field (`readRawBytes`, then a
  `ByteArrayOutputStream`, then `toByteArray()`) and parsed it at the end of the enclosing message on a new
  `CodedInputStream`, whose depth started at 0. The recursion limit (100) applied to repeated and map fields only, so
  a chain of singular messages was bounded by the stack alone, and each level held copies of the rest of the
  message. `google.protobuf.Value` / `Struct` / `ListValue` always take this path and contain one another through
  singular fields. A static parser whose nested type is not `@ProtobufStatic` reached the same code. The JSON reader
  had no depth bound at all (deep `[[[…]]]` or `{"a":{"a":…}}` read as a `Value`: `StackOverflowError`). It
  buffered the object of each `Any` with `JsonParser.getObject()`, which recurses once per JSON level without a
  bound (an `Any` of a `Value` followed by 50,000 `[`: `StackOverflowError`), then read the message it holds by
  writing its members back to a string and parsing it again: the rest of the document was copied at each `Any`
  level.
- **Reproduction minimale** : `NestingDepthTest` (protobuf), `ProtobufStaticProcessorTest`
  `a_nested_runtime_message_counts_against_the_recursion_limit` (codegen). Before the fix: a chain of 101, and of
  1000, singular messages parsed; a `Value` nested 51 times in lists (102 levels) parsed; 131 KB nested 50 levels
  allocated 19.9 MB (150 times its size); a JSON array or object nested 20,000 deep, and an `Any` nesting 50,000
  levels (in its `value`, in an unknown member, or `Any` in `Any`), threw `StackOverflowError`.
- **Cause** : the proto3 merge of a singular message that occurs twice was done by concatenating the bytes of its
  occurrences and parsing them once at the end, on a stream of their own.
- **Correction** : a singular message field is read in place, under `pushLimit` and `incrementRecursionDepth`, into
  a state of its own kept by the enclosing message until it is built; a later occurrence of the field reads on into
  the same state, which is the merge proto3 defines (parsing the concatenation), without buffering. A `oneof`
  sibling drops that state. The JSON reader counts the nesting of objects and arrays read as messages (message,
  `Struct`, `ListValue`, `Any`) and refuses past 100 levels below the top (`IOException`, an
  `UncheckedIOException` from `ProtobufJson.fromJson`). An `Any` and the message it holds are one object, so one
  level, as in protobuf-java-util (100 hops of a message holding an `Any` that holds it again are accepted); the
  `value` of a well-known type is one level further down. The object of an `Any` is built from the document by
  `ProtobufJsonRuntime` itself, checking each object and array as it starts, at most 200 JSON levels (twice the
  limit: an array of a repeated field or the object of a map is a JSON level that is no message level); the
  message it holds is then read from that object, through `JsonParserFactory.createParser(JsonObject)`, and an
  `Any` nested in it takes its part of the object without building it again.
- **Change of behaviour** : a binary message nested more than 100 levels, counting singular fields now, throws
  `MalformedProtobufException`; `CodedInputStream.setRecursionLimit` raises it. A `Value` nested in lists counts two
  levels per list, as in protobuf-java. A map value counts one level, where protobuf-java counts two (the entry,
  then the value). JSON nested more than 100 levels is refused (fixed limit). No API change; parsers generated by an
  earlier release call the same `CodedInputStream` methods and keep working.
- **Still open** : in the binary format, an unknown field of the group wire type (`START_GROUP`) is skipped by
  `CodedInputStream.skipField` → `skipGroup` → `skipField`, one stack frame pair per nested group and no depth
  limit: nested unknown groups still recurse without a bound (read only, not fixed here).
- **Vérification** : the new tests, red before the fix (9 failures in `NestingDepthTest`, 1 in the codegen test; the
  4 `Any` tests of the second commit failed on the first one: 3 `StackOverflowError`, and 100 hops refused);
  `champollion-protobuf` 486 tests, codegen 118, maven plugin 10, architecture tests 47, 0 failures;
  `champollion-protobuf-tck` (standalone) unit tests 8, 0 failures. The Google `conformance_test_runner` was not
  available on the machine: the conformance suite itself was not run.

## BUG-20261203-18 — Numbers of an untrusted document cost unbounded CPU and heap

- **Date** : 2026-12-03
- **Statut** : FIXED.
- **Module touché** : `champollion-jsonp` (`JsonReaderTokenizer`, `JsonStringTokenizer`, `ChampollionJsonNumber`,
  the parser and reader factories), `champollion-jsonb` (`RuntimeReadRegistry`, the formatted number writer),
  `champollion-protobuf` (`ProtobufJsonRuntime`).
- **Symptôme** : (1) a number literal had no length limit, and `new BigDecimal(text)` grows faster than the length;
  (2) a short literal with a huge exponent was expanded into all its digits by `JsonNumber.bigIntegerValue()` /
  `bigIntegerValueExact()`, by JSON-B reading a `BigInteger`, by a `@JsonbNumberFormat` writing such a `BigDecimal`
  back, and by the integer fields of the proto3 JSON mapping with a negative exponent (`1e-1000000000`) or the
  exponent `1e2147483647`, which the existing digit check let through.
- **Reproduction minimale** : `NumberLimitsTest`, `JsonbNumberLimitsTest`, `JsonNumberLimitsTest` (protobuf).
  Measured on Java 25 (Temurin 25+36), single thread, in a scratch program: `new BigDecimal` of 100,000 digits
  102 ms, 400,000 digits 1.6 s, 1,600,000 digits 26 s; `toBigIntegerExact()` of `1e10000000` 0.8 s; a `DecimalFormat`
  of `1e10000000` returns 13 million characters.
- **Cause** : no bound on the text of a number, nor on the scale before an expansion.
- **Correction** : `NumberLimits`. A number longer than 1000 characters is refused by both tokenizers, while it
  accumulates; a JSON string converted to a number has the same bound. A scale beyond 1,000, on either side, is
  not expanded; `bigIntegerValue()` answers zero for a number below one in magnitude without expanding it. A first
  default of 100,000 (that of Parsson) was rejected in review: 20,000 elements `1e99999` (160 KB) read into a
  `List<BigInteger>` cost 15 s of CPU and about 800 MB of heap (reviewer's measure). System properties `io.vidocq.champollion.jsonp.maxNumberLength` and `.maxBigIntegerScale`; the length
  is a property of the JSON-P parser and reader factories too. `champollion-protobuf` declares the two names and
  defaults again: it depends on the public JSON-P API only (architecture rules).
- **Change of behaviour** : reading a `BigInteger` from a number with a fraction now throws `JsonbException`, with
  the `ArithmeticException` as its cause, instead of the bare `ArithmeticException`.
- **Vérification** : the three test classes, red before the fix (17, 9 and 8 failures). Champollion modules verify;
  JSON-P TCK 2.1: 179 + 18 tests, 0 failures; JSON-B TCK 3.0: 295 tests, 0 failures, 5 skipped.

## BUG-20261127-91 — Protobuf: an enum whose constants have a body cannot be written

- **Date** : 2026-11-27
- **Statut** : FIXED on `refactor/champollion-errorprone`
- **Module touché** : `champollion-protobuf` — `RuntimeBinding` (`writeScalarNoTag`, `isDefault`, the size
  computations), `ProtobufJsonRuntime.isDefault`
- **Symptôme** : writing a message whose `ENUM` field holds a constant with a body (`HIGH { ... }`), as JSON or on the
  wire, throws `IllegalArgumentException: class ...Level$2 is not an enum`. Found by Error Prone (`GetClassOnEnum`,
  Vidocq/vidocq#832).
- **Reproduction minimale** : `EnumConstantWithBodyTest`: `ProtobufJson.toJson(new Reading(Level.HIGH))`, where
  `enum Level { LOW { ... }, HIGH { ... } }`.
- **Cause** : the runtime looked the `EnumValueMap` up by `value.getClass()`, which is the constant's anonymous subclass
  for a constant with a body; `EnumValueMap.build` refuses a class that is not an enum.
- **Correction** : `EnumValueMap.forConstant(Enum<?>)` looks the map up by `getDeclaringClass()`; every write path of
  the runtime uses it.

## BUG-20261127-90 — JSON-P: a `true`, `false` or `null` value of another implementation is not read as one

- **Date** : 2026-11-27
- **Statut** : FIXED on `refactor/champollion-errorprone`
- **Module touché** : `champollion-jsonp` — `ChampollionJsonArray.getBoolean/isNull`,
  `ChampollionJsonObject.getBoolean/isNull`, `ChampollionJsonMergePatch`
- **Symptôme** : a `JsonValue` whose `getValueType()` is `TRUE`, `FALSE` or `NULL` but which is not the
  `JsonValue.TRUE`/`FALSE`/`NULL` constant (another implementation, added through `JsonArrayBuilder.add(JsonValue)`)
  makes `getBoolean` throw `ClassCastException`, `isNull` answer `false`, and a merge patch keep the member it should
  remove. Found by Error Prone (`ReferenceEquality`, Vidocq/vidocq#832).
- **Reproduction minimale** : `ForeignLiteralValuesTest`: `new ChampollionJsonArrayBuilder().add(() ->
  JsonValue.ValueType.TRUE).build().getBoolean(0)`.
- **Cause** : the three classes compared the value with the constants by identity.
- **Correction** : they read the value type instead.

## BUG-20261127-84 — Codegen: the `.proto` parser skips a `oneof` block with its fields

- **Date** : 2026-11-27
- **Statut** : FIXED on `fix/champollion-proto-oneof`
- **Module touché** : `champollion-protobuf-codegen` — `ProtoParser` (`case "oneof" -> skipBlock(); // M2.1 : ignore oneof`)
- **Symptôme** : the fields declared inside a `oneof` are missing from the resolved `Descriptor` and from the generated
  record: no error, no warning. Found by Humboldt (Vidocq/vidocq#830), whose test decodes OTLP/protobuf with the
  official opentelemetry-proto files: `AnyValue` came out with no field at all, `Metric` without `gauge`/`sum`/
  `histogram`, `NumberDataPoint` without `as_double`/`as_int`.
- **Reproduction minimale** : `SchemaResolver.resolveAll(List.of(ProtoParser.parse("a.proto", "syntax = \"proto3\";
  message A { oneof v { string s = 1; int64 i = 2; } }")))` → `A` has no field.
- **Cause** : `oneof` support was left for later at M2.1; the block is skipped rather than refused.
- **Contournement** (until the fix) : Humboldt's test (`OtlpProtoSchema.withoutOneofBlocks`) lifts the members to plain fields before
  parsing; on the wire a `oneof` member is an ordinary field.
- **Correction** : `ProtoParser.parseOneof` reads each member as a field of the message that names its block
  (`FieldDecl.oneofName`; a label on a member is refused). `SchemaResolver` gives a member `Cardinality.EXPLICIT` and
  `FieldDescriptor.containingOneof`, and refuses two fields with one number. `JavaEmitter` makes a member a boxed
  component with `explicitPresence = true, oneofGroup = "<oneof>"`, adds a compact constructor that refuses two
  members set and a `<Name>Case` enum with its `<name>Case()` method. The parser `ProtobufStaticProcessor` generates
  clears the other members after reading one (last wins on the wire, as `RuntimeBinding` already did).
  `Descriptors.forRecord` fills `containingOneof` from `oneofGroup`. Tests: `OneofCodegenTest` (scalar, message,
  enum and string members; reflective and static parsers), `ProtoParserTest`, `OneofJsonDuplicateTest`. Humboldt's
  workaround (`withoutOneofBlocks`, `ONEOF_MEMBERS`) is removed: its test reads the official files unchanged.

## BUG-20261123-57 — The TCK scripts install the branch into the shared `~/.m2`

- **Date** : 2026-11-23 (same bug in Foy, Peano, Ibarra, Bodoni, Cassini, Mansart, Kerckhoffs and Noether)
- **Statut** : FIXED in `8fc6307a8`
- **Module touché** : `run-official-tck-jsonp-2.1.sh`, `run-official-tck-jsonb-3.0.sh`,
  `run-official-conformance-protobuf.sh`, `champollion-tck/pom.xml`
- **Symptôme** : the JSON-P and JSON-B scripts ran `./mvnw -ntp install -DskipTests` (or `mvn -ntp install
  -DskipTests`), then the TCK, and the Protobuf conformance script `mvn -ntp install -DskipTests -q`, on the default
  local repository, `~/.m2/repository`, which every build and session of the machine shares: a run from a branch
  replaced the published Champollion snapshot there for every other build.
- **Reproduction minimale** : `OfficialTckScriptTest` (`champollion-tck`, `-Ptck`): each script, copied next to a
  `mvnw` and a `mvn` that log their arguments, made its Maven calls without `-Dmaven.repo.local`.
- **Cause** : the scripts predate the workspace rule "never install into `~/.m2` from a branch build".
- **Correction** : every Maven call of the three scripts takes
  `-Dmaven.repo.local=<Champollion folder>/.tck-repository -Dmaven.repo.local.tail=$HOME/.m2/repository`
  (`TCK_LOCAL_REPOSITORY` moves the first); `install-tck.sh` still installs the released TCK jars into `~/.m2`,
  found through the tail. The signature tests read the API jars from `target/signature-api/` (copied by
  `maven-dependency-plugin`) instead of a fixed `~/.m2` path. `champollion-tck` gets a `script-tests` profile, active
  by default, that brings JUnit Jupiter for its own test; the official profiles do not compile it. `.tck-repository/`
  is git-ignored.
- **Follow-up (2026-11-28, branch `build/tck-install-local-repository`)**: `install-tck.sh` wrote the TCK jars into
  `~/.m2` itself, the last write there a local run made. It now installs them into the same `.tck-repository/`
  (`TCK_LOCAL_REPOSITORY`), with `~/.m2/repository` as the tail, and checks each ZIP against the SHA-256 Eclipse
  publishes; the run scripts look for the TCK jar in both repositories, so a TCK an older install left in `~/.m2`
  still counts. Test: `OfficialTckScriptTest` (the install on fake bundles served from `file://` URLs).

## BUG-20261121-02 — Codegen: an incremental build reorders the bindings files, and `vidocq dev` restarts the application at a save that changed nothing

- **Date** : 2026-11-21
- **Statut** : FIXED on `fix/champollion-sorted-bindings`
- **Module touché** : `champollion-codegen-apt` — `JsonbStaticProcessor.writeServicesFile` / `readExistingServices`
- **Symptôme** : in `vidocq dev` on the tutorial's step 11, saving a comment in `BookResource.java` logs
  `layer swap: META-INF/champollion/rest-bindings changed` and restarts the application layer, instead of
  "nothing reloaded". Three incremental builds of the same tree: the first writes
  `DuplicateIsbnMapper$Problem` before `LoanRefusedMapper$Problem`, the next two the other way round.
- **Reproduction minimale** : `JsonbStaticProcessorDiagnosticsTest.an_incremental_build_lists_the_bindings_by_name`:
  compile `Beta` and a resource returning `BetaView`, then, in the same output, `Alpha` and a resource returning
  `AlphaView`. Both `META-INF/services/io.vidocq.champollion.jsonb.spi.JsonbBinding` and
  `META-INF/champollion/rest-bindings` list `Beta…` first.
- **Cause** : both files were written in insertion order: the entries kept from the previous build first, then those
  of this compilation. Their order followed the history of the compilations, not the sources.
- **Correction** : both are written sorted by name (`TreeSet`, `TreeMap`); a full and an incremental build of the
  same sources write the same bytes. Found with BUG-20261121-01 (Vauban), which made the frozen synthetic beans
  change the same way.

## BUG-20260611-01 — JSON-B runtime: nested-POJO field aborts the enclosing object read inside a collection element

- **Date** : 2026-06-11
- **Statut** : FIXED (PR #3 — escape hatch restricted to user-deserializer readers)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.readObjectAndApply`
- **Symptôme** : `JsonbException: Expected object, got KEY_NAME` when deserializing
  `List<Order>` (via a parameterized `Type`) where `Order` has a nested-POJO
  field (`shipping: Address`) followed by more properties (`total`, `priority`).
  The same `Order` deserialized as the root value works. This is why the
  JSON-B read LARGE benchmark was historically `(n/c)` in `BENCH.md`.
- **Reproduction minimale** :
  ```java
  Type t = new TypeReference<List<Workloads.Order>>(){}.getType(); // jackson TypeReference or any ParameterizedType
  jsonb.fromJson(Workloads.largeJson(1), t); // throws "Expected object, got KEY_NAME"
  ```
- **Hypothèse de cause** : after a member is read, `readObjectAndApply` does
  `if (p.currentEvent() == Event.END_OBJECT) break;` (escape hatch for custom
  `JsonbDeserializer`s that consume up to the parent's END_OBJECT). A plain
  nested-POJO member also leaves `currentEvent() == END_OBJECT` (its own),
  so the enclosing object read breaks early; the unread keys (`total`...) then
  surface as `KEY_NAME` where the collection expects the next `START_OBJECT`.
  The guard cannot distinguish "child consumed its own END_OBJECT" from
  "custom deserializer overran into the parent's END_OBJECT" — it needs depth
  tracking (e.g. compare parser depth before/after `w.apply`) instead of the
  bare event-type check.
- **Investigations** :
  - 2026-06-11 : reproduced on `main` (pre-P12) and on the P12 lazy-tokenizer
    branch — identical failure, NOT a P12 regression (verified by stashing).
    Found while extending the JSON-B read benchmark coverage to LARGE.
  - 2026-06-11 : root cause confirmed, and the bug is WORSE than the original
    symptom: the root case silently drops every property following a
    nested-POJO member (`Order.total`/`priority` read back as `0.0`/`false`,
    no exception). Fix: `BindingReader.UserDeserializer` marker on the readers
    built from `@JsonbTypeDeserializer`; `readObjectAndApply` applies the
    `currentEvent()==END_OBJECT` early-exit only to those (internal readers
    consume exactly their value by contract). Regression tests in
    `JsonbNestedPojoRegressionTest` (root + collection + greedy-deserializer
    escape hatch). Validated: full reactor green, JSON-B TCK 289/295
    (reference score).

---

## BUG-20261026-01 — JSON-B: the `@JsonbStatic` bindings of a Vidocq application are never used

- **Date** : 2026-10-26
- **Statut** : FIXED (branch `fix/jsonb-static-bindings-app-layer`, Vidocq/vidocq#382)
- **Module touché** : `champollion-jsonb` — `ChampollionJsonbBuilder.buildChampollion`, `StaticBindings.fromServiceLoader`, `RuntimeBindingRegistry.resolveClass`
- **Symptôme** : in a Vidocq application whose records are annotated `@JsonbStatic` (with
  `champollion-codegen-apt` on the annotation processor path), the build generates `Todo$$Binding` and lists it in
  `META-INF/services/io.vidocq.champollion.jsonb.spi.JsonbBinding`, but at runtime every response still goes through
  `ChampollionJsonb.toJson` → `RuntimeBindingRegistry.resolveRecord` / `collectionWriter` / `dynamicWriter` (about
  20 % of the CPU samples at 40 000 req/s, measured on 0.4.0-RC1 by the benchmark session, BENCH-20261026-01).
  No generated binding frame appears.
- **Reproduction minimale** : `StaticBindingsClassLoaderTest` — a loader that is a child of Champollion's and
  carries the services file; the thread's context class loader is that child. Before the fix the binding view is
  empty.
- **Cause** : the services files were read through `ChampollionJsonbBuilder.class.getClassLoader()` only. In a
  Vidocq application Champollion sits in the parent layer (the application class loader) and the application's
  classes and `META-INF/services` in the application layer, a child loader that the parent cannot see. A
  `provides ... JsonbBinding` clause in the application's `module-info.java` changes nothing, because the lookup
  never reaches that layer.
- **Investigations** :
  - 2026-10-26 : on a request thread of a Vidocq application (`vidocq dev`, 0.4.0-RC1) the context class loader is
    the application layer's `VaubanClassLoader`, the very loader of the application's records, while Champollion's
    loader is the JDK application class loader. So the context class loader reaches the bindings.
  - 2026-10-26 : fix = `StaticBindings.fromServiceLoader` takes several loaders, in order, a loader given twice or
    `null` counting once, and the builder passes its own loader then the thread's context class loader. Red then
    green on `StaticBindingsClassLoaderTest`; the 514 tests of the reactor pass.
  - 2026-10-26 : the benchmark session (JFR at 30 000 req/s on the PR's first commit) showed the profile
    unchanged, so the lookup was only the first of two causes. **Second cause**: the static binding was consulted at
    the root only, by the raw class of the value. A `List<Todo>` (what a JAX-RS method returns) has the raw class
    `List`, and its elements, map values and nested members are written by `RuntimeBindingRegistry`, which never read
    `StaticBindings`: so `resolveRecord`, `collectionWriter` and `dynamicWriter` stayed on the hot path.
    Fix: `RuntimeBindingRegistry.resolveClass` asks `StaticBindings` first, as the root does, and every per-class writer
    is cached by `ClassValue`. Tests first in `JsonbStaticBindingTest.BelowTheRoot` (list element, map value, record
    component, `Object`-typed element red; a type with no binding stays on the runtime, green).
  - A binding is looked up by the exact `Class`: with a type loaded twice (the application module is in the boot layer
    and in the application layer of a packaged run) a binding of one copy is never applied to the other. The binding
    found through the application layer's loader names the application layer's `Todo`, the one Cassini writes.
  - Not covered: reading. `RuntimeReadRegistry` does not consult `StaticBindings` either, so the elements of a
    `List<Todo>` request body are still read by the runtime; a root-typed body (`TodoInput`) uses its binding.
  - Like the root before it, a static binding ignores the `JsonbConfig` (naming strategy, null values, date format):
    it now ignores it below the root too.
  - Open follow-up, not part of this fix: Cassini keeps its default `Jsonb` in a static holder
    (`CassiniJsonbReaderWriter.DefaultJsonb`) created on the first request. After an in-JVM dev reload the holder
    still carries the bindings of the first application layer: the reloaded records are other `Class` objects, so
    the lookup misses and falls back to the runtime registry (correct, slower), and the first layer stays reachable.
    To be tracked on the Cassini side.

## BUG-20261027-01 — Protobuf: a map value of enum type is decoded by ordinal, encoded by `@ProtoEnumValue`

- **Date** : 2026-10-27
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf` — `RuntimeBinding.readScalarTyped` (ENUM case)
- **Symptôme** : a map whose values are an enum with explicit `@ProtoEnumValue` numbers round-trips wrong: the writer emits the declared number, the reader looks the number up as an ordinal. A value declared `-1` comes back as `null`.
- **Reproduction minimale** : a message with `Map<String, Status>` where `Status` has `@ProtoEnumValue(-1) UNKNOWN`; encode `{"a": UNKNOWN}`, decode it.
- **Hypothèse de cause** : the map value reader uses `values()[n]` instead of the `@ProtoEnumValue` lookup the field reader uses.
- **Investigations** :
  - 2026-10-28 : reproduced by `MapEnumValueTest` (declared numbers -1 and 10 read back as `null`, and the number 1,
    which no constant declares, read back as the constant of ordinal 1). Fix: the map value reader uses
    `EnumValueMap.byValue`, like the field reader. Regression test: `MapEnumValueTest`.

## BUG-20261027-02 — JSON-B: the "date with offset only" fallback can never parse

- **Date** : 2026-10-27
- **Statut** : FIXED (branch `test/jsonb-coverage`)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.parseAsZonedDateTime`
- **Symptôme** : `"2020-01-02+01:00"` or `"2020-01-02Z"` read into a `Calendar` (or a `Calendar`/`Date` member with the
  default `@JsonbDateFormat`) is rejected with a `DateTimeParseException`. That is the very form the writer uses for a
  calendar at midnight (`ISO_OFFSET_DATE`, JSON-B 3.0 §3.5.1), so such a calendar did not round-trip.
- **Reproduction minimale** : `jsonb.fromJson("\"2020-01-02+01:00\"", Calendar.class)`; or write
  `GregorianCalendar.from(ZonedDateTime.of(2020, 1, 2, 0, 0, 0, 0, ZoneId.of("Europe/Paris")))` and read it back.
- **Cause** : the fallback built `s + "T00:00:00" + last 6 chars`, appending the offset after a string that already
  ends with it, so the result was never a valid date-time; and a `Z` offset is one character, not six.
- **Investigations** :
  - 2026-10-28 : fix = parse with `DateTimeFormatter.ISO_OFFSET_DATE` and take the start of that day at that offset.
    Red then green on `CalendarDateWithOffsetRegressionTest` (numeric offset, `Z`, midnight round trip).

## BUG-20261027-03 — APT: the generated static binding of a `List<Float>` does not compile

- **Date** : 2026-10-27
- **Statut** : FIXED 2838b5d (fix/list-float-binding, Vidocq/champollion#87)
- **Module touché** : `champollion-codegen-apt` — `JsonbStaticProcessor` (list element reading, `readLeaf`)
- **Symptôme** : a `@JsonbStatic` record with a `List<Float>` component makes the annotation processor emit code that fails to compile.
- **Reproduction minimale** : `@JsonbStatic record Sample(List<Float> values) {}` compiled with the processor.
- **Hypothèse de cause** : `readLeaf` returns a `double` for `Float` elements, which the generated code adds to a `List<Float>` without a narrowing conversion.
- **Investigations** :
  - 2026-11-07 : confirmed — the same applied to `Optional<Float>` and `Map<String, Float>`. `readLeaf` now reads a `Float` with `getBigDecimal().floatValue()`. Test `CodegenContainersTest.boxed_float_elements_round_trip_in_list_optional_and_map`.

## BUG-20261027-04 — Protobuf JSON: `UInt64Value` is written signed

- **Date** : 2026-10-27
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf` — `ProtobufJsonRuntime`, the JSON writer and reader of `Wrappers.UInt64Value` and `Wrappers.UInt32Value`, at top level and as a field
- **Symptôme** : a value above `Long.MAX_VALUE` is written as a negative number.
- **Reproduction minimale** : write a `UInt64Value` holding `-1L` (2^64 - 1 unsigned): the JSON says `"-1"`, the proto3 JSON mapping expects `"18446744073709551615"`.
- **Hypothèse de cause** : the writer uses `Long.toString` instead of `Long.toUnsignedString`.
- **Investigations** :
  - 2026-10-28 : confirmed by `WrapperJsonMappingTest`, and the same holds for `UInt32Value` (`-1` instead of
    `4294967295`). The reader had the mirror defect: `"18446744073709551615"` and `4294967295` were rejected
    (signed parsing), and a negative value was accepted. Fix: the wrapper writers share one switch that writes
    `Long.toUnsignedString` / `Integer.toUnsignedLong`, and the readers use the unsigned range checks of the
    `uint64` / `uint32` fields. Regression tests: `WrapperJsonMappingTest.uint64_*` and `uint32_*`.

## BUG-20261027-05 — Protobuf: `BytesValue` compares and prints the array, not the bytes

- **Date** : 2026-10-27
- **Statut** : FIXED (fix/sonar-overall-reliability-security, Sonar S6218)
- **Module touché** : `champollion-protobuf` — `wkt.Wrappers.BytesValue` (and `wkt.Any.toString`)
- **Symptôme** : two `BytesValue` holding the same bytes are not equal and hash differently; `toString` prints `[B@…`. `Any` already compared its bytes but printed the array identity.
- **Reproduction minimale** : `new BytesValue(new byte[]{1}).equals(new BytesValue(new byte[]{1}))` is `false`.
- **Hypothèse de cause** : a record with a `byte[]` component inherits the array's identity `equals`/`hashCode`/`toString`. Fixed by overriding them with `Arrays`.

## BUG-20261028-01 — JSON-B: a null `JsonStructure` member cannot be read

- **Date** : 2026-10-28
- **Statut** : FIXED (quality/sonar-zero)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.Builtins.lookup` (JSON-P types)
- **Symptôme** : a JSON `null` read into a member of type `JsonStructure` fails with
  `JsonbException: Failed to instantiate record ...: argument type mismatch` (cause: `ClassCastException`,
  `JsonValueImpl` cannot be cast to `JsonStructure`).
- **Reproduction minimale** : `record R(JsonStructure s) {}`, `jsonb.fromJson("{\"s\":null}", R.class)`.
- **Hypothèse de cause** : the reader shared by `JsonStructure` and `JsonValue` returns `JsonValue.NULL` for a JSON
  `null`. That is right for `JsonValue` but `JsonValue.NULL` is not a `JsonStructure`; the `JsonStructure` reader
  should return `null`, like the `JsonObject` and `JsonArray` ones.
- **Investigations** :
  - 2026-10-28 : not fixed with the coverage tests: `Builtins.lookup` has a cognitive complexity of 188, so touching
    it brings Sonar's S3776 back as a new issue; the fix wants that method split by family of types first.
  - 2026-10-28 : once `Builtins.lookup` was split by family, fix = `JsonStructure` shares the reader of `JsonString`
    and `JsonNumber` (null for a JSON `null`); only `JsonValue` reads it as `JsonValue.NULL`. Red then green.
- **Regression test** : `JsonbBuiltinTypesTest.jsonp_values_read_explicit_nulls`.

## BUG-20261028-02 — JSON-B: an untyped integer beyond the `long` range throws `ArithmeticException`

- **Date** : 2026-10-28
- **Statut** : FIXED (branch `test/jsonb-coverage`)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.dynamicValue`
- **Symptôme** : `jsonb.fromJson("123456789012345678901234567890", Object.class)` (or such a number inside a raw
  `List`/`Map`) fails with `java.lang.ArithmeticException: BigInteger out of long range`, not even a
  `JsonbException`. Integers outside the `int` range but inside the `long` one already read as a `BigInteger`.
- **Reproduction minimale** : `UntypedBigIntegerRegressionTest`.
- **Cause** : to decide between `Integer` and `BigInteger`, the reader converted the value with `longValueExact()`,
  which throws for anything wider than 64 bits.
- **Investigations** :
  - 2026-10-28 : fix = compare the bit length of the `BigInteger` with `Integer.SIZE`: an `Integer` when it fits, a
    `BigInteger` of any size otherwise (same results as before inside the `long` range). Red then green on
    `UntypedBigIntegerRegressionTest`, including both `int` boundaries.

## BUG-20261028-03 — JSON-B: a date pattern breaks reading a `Duration` or `Period` bean property

- **Date** : 2026-10-28
- **Statut** : FIXED (branch `test/jsonb-coverage`)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.dateReaderFor`
- **Symptôme** : with `JsonbConfig.withDateFormat(...)`, or a `@JsonbDateFormat` on the property, a bean with a
  `Duration` or `Period` setter fails to read with `Setter argument mismatch ... got java.lang.String`. The writer
  leaves these types in their ISO 8601 form whatever the pattern, so the reader could not read back what it wrote.
- **Reproduction minimale** : `DurationWithDateFormatRegressionTest` (config pattern, property pattern).
- **Cause** : the bean reader built a pattern-based date reader for every "date-like" type, `Duration` and `Period`
  included; that reader has no case for them and returned the raw string (or failed on a pattern that is not a
  `DateTimeFormatter` one).
- **Investigations** :
  - 2026-10-28 : fix = no date reader for `Duration` / `Period` (the built-in ISO reader applies), as on the writer
    side. The setter / getter / field lookup moved to `dateFormatMember` to keep `dateReaderFor` under Sonar's
    complexity threshold. Red then green on `DurationWithDateFormatRegressionTest`.

## BUG-20261028-04 — JSON-B: a visibility strategy cannot make a private field without accessor visible

- **Date** : 2026-10-28
- **Statut** : FIXED (quality/sonar-zero)
- **Module touché** : `champollion-jsonb` — `RuntimeBindingRegistry.resolvePojo` (and the bean reader)
- **Symptôme** : with `JsonbConfig.withPropertyVisibilityStrategy(s)` where `s.isVisible(Field)` returns `true`, a
  private field that has no getter is not written (and not read); only public fields and getters are candidates.
- **Reproduction minimale** : a bean with `private String hidden = "h"` and no accessor, a strategy whose
  `isVisible(Field)` is always `true`: `toJson` gives `{}` instead of `{"hidden":"h"}`
  (`JsonbConfigVariantsTest.a_visibility_strategy_from_the_config` leaves that member unasserted).
- **Hypothèse de cause** : the strategy only filters the properties found by the default discovery (public fields
  and getters); JSON-B 3.0 §4.6.1 lets the strategy decide for every field and method.
- **Investigations** :
  - 2026-10-28 : not fixed with the coverage tests: the discovery lives in `resolvePojo`, a method well above Sonar's
    complexity threshold, which must be split first.
  - 2026-10-28 : write side fixed once `resolvePojo` was split: when a strategy applies, the non-public instance
    fields of the hierarchy that no getter or public field covers (most specific declaration first, not static,
    transient, `@JsonbTransient` nor hidden by a non-public getter, and only if they can be made accessible) are
    offered to the strategy with the public members. Red then green on
    `VisibilityStrategyPrivateFieldRegressionTest`; `JsonbConfigVariantsTest.a_visibility_strategy_from_the_config`
    now asserts the private member on write.
  - 2026-10-28 : read side fixed in `RuntimeReadRegistry.applyVisibility`: when a strategy applies, the non-public,
    non-final instance fields of the hierarchy that no setter or public field covers are offered to it as
    `FieldSetter`s before the visibility filter. Red then green on the three read tests of
    `VisibilityStrategyPrivateFieldRegressionTest` (regression test for both sides).

## BUG-20261028-05 — JSON-B: the properties after a member read by a `JsonbDeserializer` are dropped

- **Date** : 2026-10-28
- **Statut** : FIXED (quality/sonar-zero)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.readObjectAndApply` (escape hatch of BUG-20260611-01)
- **Symptôme** : in a bean, a property with `@JsonbTypeDeserializer` whose deserializer reads an object value exactly
  (from its `START_OBJECT` to its own `END_OBJECT`, the usual pattern) ends the reading of the enclosing object: the
  properties that follow it in the document are silently left at their defaults.
- **Reproduction minimale** : `JsonbSerializersAndAdaptersTest.Annotated` read from
  `{"publicShape":{"size":5},"shape":{"size":1}}`: `shape` stays `null`.
- **Hypothèse de cause** : after a user deserializer, the bean reader stops when `currentEvent() == END_OBJECT`, to
  accept the TCK deserializers that consume the parent's `END_OBJECT`; it cannot tell that case from a deserializer
  that consumed only its own object. It needs depth tracking (count the starts and ends the deserializer consumes).
- **Investigations** :
  - 2026-10-28 : not fixed with the coverage tests: `readObjectAndApply` is above Sonar's complexity threshold and the
    fix touches the TCK-sensitive escape hatch; the tests read such a property last.
  - 2026-10-28 : once `readObjectAndApply` was split, fix = depth tracking. The deserializer of a bean member gets
    a `DepthTrackingParser` that counts the structures it opens and closes (`next()`, `getObject()`, `getArray()`,
    `getValue()`, `skipObject()`, `skipArray()`); the bean stops only when that count goes below zero, i.e. when the
    deserializer consumed the bean's own `END_OBJECT` (the TCK `AnimalListDeserializer` pattern). Red then green.
- **Regression test** : `UserDeserializerMemberRegressionTest`, and
  `JsonbSerializersAndAdaptersTest.per_property_serializer_deserializer_and_adapter` (the repro above).

## BUG-20261028-06 — JSON-B: an `@JsonbSubtype` that is not a subtype is accepted on read

- **Date** : 2026-10-28
- **Statut** : FIXED (quality/sonar-zero)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.polymorphicReader`
- **Symptôme** : `@JsonbTypeInfo(key = "@t", value = @JsonbSubtype(alias = "z", type = NotAPet.class))` on
  `interface Animal`, `NotAPet` not implementing it: `toJson(..., Animal.class)` is rejected (JSON-B 3.0 §4.8), but
  `fromJson("{\"@t\":\"z\"}", Animal.class)` returns a `NotAPet`, which the caller then fails to cast.
- **Reproduction minimale** : `JsonbGetterDiscoveryTest.an_alias_that_is_not_a_subtype_is_rejected` (write side only).
- **Hypothèse de cause** : the reader validates each subtype with `validateTypeInfo(sub.type(), info)`; the bearer of
  the annotation is looked up from the subtype, is not found when the subtype does not implement it, and the
  assignability check is skipped. It should validate from the annotated type.
- **Investigations** :
  - 2026-10-28 : not fixed with the coverage tests: `polymorphicReader` and `validateTypeInfo` are both above Sonar's
    complexity threshold.
  - 2026-10-28 : once `polymorphicReader` was split, fix = it also validates the `@JsonbTypeInfo` from the type being
    read, whose bearer is always found, as the writer does from the concrete type; `validateTypeInfo` is unchanged.
    Red then green.
- **Regression test** : `JsonbGetterDiscoveryTest.an_alias_that_is_not_a_subtype_is_rejected` (now both sides).

## BUG-20261028-11 — Protobuf: the stream encoder under-counts the bytes it has written

- **Date** : 2026-10-28
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf` — `CodedOutputStream.StreamEncoder.writeRawBytes`
- **Symptôme** : `getTotalBytesWritten()` of a `CodedOutputStream` over an `OutputStream` returns less than the bytes
  actually written once a block larger than the free space of its buffer is written.
- **Reproduction minimale** : `CodedOutputStream.newInstance(out, 4)`, `writeRawByte(0)`, `writeRawBytes(12 bytes)`,
  `flush()`: 13 bytes reach `out`, `getTotalBytesWritten()` says 10.
- **Cause** : when the block does not fit, the first chunk fills the end of the buffer and is flushed, but only the
  remainder was added to the counter.
- **Regression test** : `CodedStreamsRoundTripTest.stream_encoder_counts_every_byte_written`.

## BUG-20261028-12 — Protobuf JSON: a map value of a well-known type cannot be read back

- **Date** : 2026-10-28
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf` — `ProtobufJsonRuntime.readMapValue` (MESSAGE case)
- **Symptôme** : a `map<string, google.protobuf.Timestamp>` (or any other well-known type as the map value) is written
  in the well-known type's JSON form, `{"k":"1970-01-01T00:00:01Z"}`, but reading that JSON fails with
  `IOException: Expected message object`.
- **Reproduction minimale** : `ProtobufJson.fromJson(Values.class, "{\"times\":{\"k\":\"1970-01-01T00:00:01Z\"}}")`
  where `times` is `@ProtobufField(type = MAP, mapValue = MESSAGE) Map<String, Timestamp>`.
- **Cause** : the writer goes through the well-known type mapping for map values, the reader only accepted a JSON
  object and parsed it field by field.
- **Regression test** : `MapJsonTest.well_known_type_values_are_read_from_their_json_form`.

## BUG-20261028-13 — Protobuf JSON: a nested message loses its maps and writes its unknown enum numbers twice

- **Date** : 2026-10-28
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf` — `ProtobufJsonRuntime.writeMessageBody`
- **Symptôme** : in the JSON of a message nested in another one (or flattened in an `Any`), (1) a map field is
  silently dropped, (2) an explicit-presence field holding its default value is dropped, (3) the unknown enum
  numbers kept in the nested `UnknownFieldSet` are written as a second member of the same name after the other
  fields, `{"roles":["ADMIN"],"login":"x","role":7,"roles":[9]}`, instead of `{"role":7,"roles":["ADMIN",9],...}`.
  The top-level message was written correctly in all three cases.
- **Reproduction minimale** : `ProtobufJson.toJson(new Config(new Settings(Map.of("k", "v"), 0)))` gives
  `{"settings":{}}`; see `NestedMessageJsonTest`.
- **Cause** : nested messages went through a second field loop, `writeMessageBody`, that predates map fields,
  explicit presence and the unknown-enum merge of the top-level writer (its scalar switch has no MAP case).
- **Fix** : `writeMessage` opens the object and delegates to `writeMessageBody`, which now runs the top-level field
  loop, so both levels share one writer.
- **Regression test** : `NestedMessageJsonTest`.

## BUG-20261028-14 — Protobuf APT: the static parser decodes an enum by ordinal, not by `@ProtoEnumValue`

- **Date** : 2026-10-28
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf-codegen` — `ProtobufStaticProcessor` (the enum read it generates)
- **Symptôme** : with `@ProtobufStatic`, an enum field whose constants declare `@ProtoEnumValue` numbers reads back
  wrong: the writer emits the declared number, the generated parser indexes `values()` with it, so a declared
  number reads as `null` or as another constant.
- **Reproduction minimale** : `enum Status { @ProtoEnumValue(0) NONE, @ProtoEnumValue(7) ACTIVE }` in a
  `@ProtobufStatic` record: encode `ACTIVE`, parse with the generated `$$Parser`: `null`.
- **Cause** : the generated `lookupEnumOrNull(values, ordinal)` helper predates `@ProtoEnumValue`, which the
  runtime binding honours through `EnumValueMap`.
- **Fix** : the processor emits one decoder per enum type, a switch from the declared number (or the ordinal when
  none is declared) to the constant, computed at compile time; unknown numbers still read as `null`.
- **Regression test** : `ProtobufStaticProcessorTest.generated_parser_decodes_enums_by_their_declared_number`.

## BUG-20261028-15 — Protobuf codegen: an unterminated block comment leaks its last character as a token

- **Date** : 2026-10-28
- **Statut** : FIXED (test/protobuf-coverage)
- **Module touché** : `champollion-protobuf-codegen` — `internal.ProtoLexer.skipWhitespaceAndComments`
- **Symptôme** : a `.proto` file ending inside a `/* ...` comment is not rejected; the last character of the comment
  is lexed as a token, so `/* tail }` closes the enclosing message and the file parses.
- **Reproduction minimale** : `new ProtoLexer("message M {}\n/* tail }").tokenize()` yields an `RBRACE` token after the
  message instead of an error.
- **Cause** : the comment loop stops one character before the end of the input when no `*/` is found, and the
  closing step is skipped without reporting anything, leaving that character to the tokenizer.
- **Fix** : the block comment skip moves to its own method and reports an unterminated comment, as protoc does.
- **Regression test** : `ProtoGrammarEdgeTest.an_unterminated_block_comment_is_rejected`.

## BUG-20261028-16 — JSON-P: `skipObject()` / `skipArray()` do nothing inside a container

- **Date** : 2026-10-28
- **Statut** : FIXED 48b53a1 (fix/jsonp-skip-in-container, Vidocq/champollion#88)
- **Module touché** : `champollion-jsonp` — `ChampollionJsonParser.skipUntilCloseOf`, `JsonValueParser.skipObject` /
  `skipArray`
- **Symptôme** : both parsers skip only when the current event is `START_OBJECT` / `START_ARRAY`. The JSON-P 2.1
  javadoc says the parser is advanced to the `END_OBJECT` (`END_ARRAY`) of the enclosing container whenever it is in
  object (array) context, i.e. anywhere between the container's start and its end.
- **Reproduction minimale** : parser over `{"a":1,"b":{"c":2},"d":3}`, `next()` twice (`START_OBJECT`, `KEY_NAME`),
  `skipObject()`, `next()` returns `VALUE_NUMBER` instead of the spec's position after the skip (`END_OBJECT` is the
  current event, `hasNext()` is false).
- **Hypothèse de cause** : `skipUntilCloseOf` returns at once unless `lastEvent` is the opening event; it should
  use the parser's nesting state (`nestBits` / `depth`), taking the look-ahead of a previous `hasNext()` into
  account. The in-memory `JsonValueParser` has the same shortcut.
- **Investigations** :
  - 2026-10-28 : reproduced with `ChampollionJsonParser` (jshell). Not fixed in the Sonar clean-up branch: it changes
    parser behaviour checked by the JSON-P TCK and the JSON-B deserializer escape hatch, so it wants its own change.
  - 2026-11-07 : fixed in both parsers. `ChampollionJsonParser` derives the innermost consumed container from `depth` /
    `nestBits`, undoing a pending `hasNext()` look-ahead; `JsonValueParser` looks at its top frame. A skip of the other
    kind, or outside any container, stays a no-op. Two tests that pinned the old behaviour (`JsonValueParserTest`,
    `ParserValueAccessTest`) now follow the javadoc; new `SkipInContainerTest` covers both parsers.

## BUG-20261029-01 — JSON-B: a generated binding ignored the `JsonbConfig`

- **Date** : 2026-10-29
- **Statut** : FIXED 2026-10-29 (branch `fix/static-binding-config`, generated-code audit)
- **Module touché** : `champollion-jsonb` — `ChampollionJsonb` (static-first lookup at the root, and below it through
  `RuntimeBindingRegistry.resolveClass`)
- **Symptôme** : a type with a generated `$$Binding` (`@JsonbStatic`) was always written and read by it, whatever the
  `JsonbConfig`. With `withNullValues(true)`, `new Person(null, "Hugo")` gave `{"lastName":"Hugo"}` instead of
  `{"firstName":null,"lastName":"Hugo"}`; with `LOWER_CASE_WITH_UNDERSCORES`, `firstName` instead of `first_name`.
  The same type without a generated binding honoured both.
- **Reproduction minimale** : `JsonbStaticBindingTest.ConfigurationAware` (`champollion-jsonb`).
- **Hypothèse de cause** : the generated code implements the default mapping, and the lookup consulted it before any
  configuration.
- **Investigations** :
  - 2026-10-29 : found by the generated-code audit. Fix: `ChampollionJsonb` drops the generated bindings when the
    configuration sets anything they do not implement (null values, naming/order/visibility strategy, date format,
    locale, binary strategy, adapters, serializers, deserializers, strict I-JSON, required creator parameters,
    `jsonb.fail-on-unknown-properties`); formatting and encoding keep them. Documented in `concepts.adoc`.

## BUG-20261029-02 — JSON-B runtime mapping: inherited accessors chosen by their least specific declaration

- **Date** : 2026-10-29
- **Statut** : FIXED 2026-10-29 (branch `fix/inherited-accessors`, generated-code audit)
- **Module touché** : `champollion-jsonb` — `RuntimeBindingRegistry.discoverGetters`, `RuntimeReadRegistry.discoverSetters`,
  `jsonbNameFromMethod`, `annotatedMember`
- **Symptôme** :
  - `Base { protected String getName() }` and `Sub extends Base { @Override public String getName() }`: `toJson(new
    Sub())` gave `{}`. The protected declaration hid the property although the override is public; the setter side
    did the same (`fromJson` left the property unset).
  - A getter inherited from an interface `default` method was never written.
  - `@JsonbProperty("full_name")` (or `@JsonbDateFormat`, `@JsonbNumberFormat`) on an overridden getter was lost when
    the override did not repeat it.
- **Reproduction minimale** : `JsonbGetterDiscoveryTest` (`a_public_override_of_a_protected_getter_is_written`,
  `a_public_override_of_a_protected_setter_is_read`, `a_default_getter_of_an_interface_is_written`,
  `an_override_keeps_the_property_name_of_the_overridden_getter`).
- **Hypothèse de cause** : the discovery walked `getDeclaredMethods()` up the superclasses and judged every
  declaration, overridden or not; interfaces were never walked; annotations were read on the most specific method only.
- **Investigations** :
  - 2026-10-29 : found by the generated-code audit. Fix: `accessorCandidates` keeps each signature's most specific
    declaration along the superclasses, then the interfaces' default methods; an interface's default getter sorts with
    the first class that implements it. `overriddenWith` finds an annotation on the nearest overridden method when
    the override does not carry it.

## BUG-20261029-03 — Static processor: nested records crash javac, quoted or duplicate names, stale services entries

- **Date** : 2026-10-29
- **Statut** : FIXED (fix/static-processor-robustness)
- **Module touché** : `champollion-codegen-apt` — `JsonbStaticProcessor`; `champollion-jsonb` — `internal.StaticBindings`
- **Symptôme** :
  - a `@JsonbStatic` record nested in a class makes the processor throw a `ClassCastException` out of javac
    (`getEnclosingElement()` cast to `PackageElement`) instead of reporting an error;
  - a `@JsonbProperty` name containing `"` or `\` is written unescaped into a `case` label, so the generated source
    does not compile; two components with the same JSON name give a duplicate `case` label, again in generated code;
  - an incremental build keeps the services entry of a record that lost `@JsonbStatic` (or was deleted), and
    `ServiceLoader` then fails on the missing class, which made `StaticBindings.fromServiceLoader` throw and disable
    every static binding of the loader.
- **Reproduction minimale** : `JsonbStaticProcessorDiagnosticsTest` (4 cases) and
  `StaticBindingsClassLoaderTest.aStaleServiceEntryIsSkipped`.
- **Cause** : unchecked cast, raw string concatenation of the JSON name in the generated switch, the services file
  merged with its previous content without checking the entries, and a `ServiceLoader` loop with no per-provider
  error handling.
- **Fix** : a nested record is a compile error ("top-level"); the labels go through the literal escaper; a duplicate
  JSON name is a compile error naming both components; the processor drops entries whose record is gone or no
  longer `@JsonbStatic`; `fromServiceLoader` skips (and logs at WARNING) a provider that fails to load.
- **Regression tests** : see reproduction. JSON-B TCK 295/0/5 in runtime and `--static` modes.

## BUG-20261029-04 — JSON-B adapters are never CDI beans when CDI lives in the application's class loader

- **Date** : 2026-10-29
- **Statut** : FIXED (fix/cdi-resolver-loader)
- **Module touché** : `champollion-jsonb` — `internal.CdiResolver`
- **Symptôme** : an `@ApplicationScoped` adapter, serializer or deserializer is instantiated with `new` instead of
  being looked up in the CDI container (JSON-B 3.0 §5) when the CDI API is visible to the application's class loader
  but not to Champollion's, as in a Vidocq application where the container sits in the application layer. A CDI
  lookup that failed for another reason than a missing container was also dropped without a trace.
- **Reproduction minimale** : `CdiResolverTest.aBeanIsResolvedThroughTheCdiApiItsOwnClassLoaderSees`: a loader that
  defines a minimal CDI API and a scoped bean, a child of the platform loader.
- **Cause** : the CDI handles were resolved once, in a static initializer, with the single-argument `Class.forName`,
  so through Champollion's own class loader.
- **Fix** : the handles are resolved from the bean class's loader, once per class (`ClassValue`). A missing
  container still falls back silently; any other CDI failure is logged at WARNING before the no-argument fallback.
- **Regression tests** : `CdiResolverTest` (5 cases). JSON-B TCK 295/0/5 in runtime and `--static` modes.

## BUG-20261029-05 — JSON-B: a property typed by a type variable a subclass binds is read as a generic value

- **Date** : 2026-10-29
- **Statut** : FIXED (fix/type-variables)
- **Module touché** : `champollion-jsonb` — `internal.RuntimeReadRegistry`
- **Symptôme** : with `class Base<T> { public T value; public List<T> items; }` and
  `class Dto extends Base<Address> {}`, `fromJson(json, Dto.class)` fills `value` and the elements of `items` with
  `LinkedHashMap`s instead of `Address` instances (JSON-B 3.0 §3.11); the caller then fails with a
  `ClassCastException` far from the cause. Setters typed by `T` behave the same.
- **Reproduction minimale** : `JsonbTypeVariableTest` (3 cases).
- **Cause** : the readers were built from the member's own generic type; a `TypeVariable` fell back to the dynamic
  reader, which maps a JSON object to a `Map`.
- **Fix** : `GenericTypes.resolve` substitutes the variables the bound class's superclasses and interfaces bind
  (passed on through intermediate classes too) inside the member's type, for fields, setters and polymorphic
  subtypes. Writing was not affected: it follows the runtime class of each value.
- **Regression tests** : `JsonbTypeVariableTest`, `GenericTypesTest`. JSON-B TCK 295/0/5 in runtime and `--static`
  modes.

## BUG-20261029-06 — Static bindings: a JSON null container throws, `@JsonbNillable` only works on a String

- **Date** : 2026-10-29
- **Statut** : FIXED (fix/static-nulls)
- **Module touché** : `champollion-codegen-apt` — `JsonbStaticProcessor`
- **Symptôme** : with a `@JsonbStatic` record, `{"list":null}` for a `List`, `Map` or array component threw
  `IllegalStateException: Expected START_ARRAY` (or `START_OBJECT`) where the runtime binding reads `null`; and
  `@JsonbNillable` on a null `List`, `Map`, array, enum or nested record wrote nothing where the runtime binding writes
  `null` (JSON-B 3.0 §3.14.1, §4.3).
- **Reproduction minimale** : `DifferentialBindingTest.a_json_null_container_reads_as_null`,
  `nillable_writes_null_for_every_component_type`.
- **Cause** : the generated reads of containers expected their opening event unconditionally, and the generator
  emitted the `@JsonbNillable` `else` branch for `String` components only.
- **Fix** : a JSON `null` sets a container component to `null`; every non-`Optional` component honours
  `@JsonbNillable`.
- **Regression tests** : see reproduction. JSON-B TCK 295/0/5 in runtime and `--static` modes.

## BUG-20261029-07 — JSON-B: a `Jsonb` called again while it reads lost the enclosing read

- **Date** : 2026-10-29
- **Statut** : FIXED 2026-10-29 (branch `fix/reentrant-parser-pool`, generated-code audit)
- **Module touché** : `champollion-jsonb` — `ChampollionJsonb` (P9 parser pool, `fromJson(String)` and
  `fromJson(Reader)`)
- **Symptôme** : an adapter (or deserializer) that reads its own JSON with the same `Jsonb` instance, on the same
  thread, made the enclosing read fail with `NoSuchElementException: No more JSON events`. The properties after the
  adapted one were never read.
- **Reproduction minimale** : `ChampollionJsonbReentrancyTest` (`champollion-jsonb`): a `Shape` whose `origin` goes
  through a `JsonbAdapter<Point, String>` that calls `jsonb.fromJson(json, Point.class)`.
- **Hypothèse de cause** : the pool kept one parser per thread in a `ThreadLocal`. The nested read took the same
  parser and `reset` it onto the adapter's string while the enclosing read was still using it. The `ThreadLocal`
  also broke architecture constraint 4, and on virtual threads (one read per thread) it never reused a parser.
- **Investigations** :
  - 2026-10-29 : found while auditing the `ThreadLocal` noted by the generated-code audit. Fix: a single slot
    (`AtomicReference`). A read takes the parser out and puts it back when it is done, so a nested or concurrent
    read finds the slot empty and uses a parser of its own.

## BUG-20261029-09 — JSON-B runtime mapping: "Recursive update" reading a parameterized type made of parameterized types

- **Date** : 2026-10-29
- **Statut** : FIXED 2026-10-29 (branch `fix/nested-parameterized-reader-recursion`)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.typeCache` (`readerFor`, `readerForGeneric`)
- **Symptôme** : `fromJson(json, List<Order>)`, where `Order` has a `List<Item>` member, sometimes failed with
  `IllegalStateException: Recursive update` from `ConcurrentHashMap.computeIfAbsent`. Seen in the
  `JsonbReadBenchStatic` LARGE benchmark (`List<Order>`): it failed in one JVM run and passed in the next.
- **Reproduction minimale** : `NestedParameterizedReaderTest` (`champollion-jsonb`): a record with about forty
  parameterized members read as `List<Wide>` fails on every run before the fix.
- **Hypothèse de cause** : the reader of a parameterized type was built inside `typeCache.computeIfAbsent`, and
  building it resolves the readers of its members, parameterized ones included, through the same map. A nested
  `computeIfAbsent` on a `ConcurrentHashMap` throws when the inner key falls in the bin the outer one is computing.
  Since BUG-20261029-08 the keys are the types themselves, whose hash codes are identity hash codes: whether two
  keys share a bin changes from one JVM run to the next. With the former keys (type names, stable hashes) the
  benchmark's pair did not collide, but the code had the same flaw.
- **Investigations** :
  - 2026-10-29 : fix: the reader is built outside the map and published with `putIfAbsent`; two threads may build
    the same reader, the first one stored is kept. The write side builds its parameterized writers without a map.

## BUG-20261029-08 — JSON-B runtime mapping: parameterized types of the same name shared one reader

- **Date** : 2026-10-29
- **Statut** : FIXED 2026-10-29 (branch `fix/type-cache-identity`, generated-code audit item 11)
- **Module touché** : `champollion-jsonb` — `RuntimeReadRegistry.typeCache` (`readerFor`, `readerForGeneric`)
- **Symptôme** : `List<Item>` was read with the reader built for the first `List<Item>` met, even when this `Item` came
  from another class loader. The list then held instances of the other loader's `Item`. A layered runtime (one
  class loader per application) is affected when two applications bind same-named classes with one `Jsonb`.
- **Reproduction minimale** : `JsonbTypeIdentityTest` (`champollion-jsonb`): a loader defines its own copy of `Item`,
  and `fromJson(.., List<copy>)` returned the original `Item`.
- **Hypothèse de cause** : the cache of parameterized-type readers was keyed by `Type.getTypeName()`, which also built
  a string on every read.
- **Investigations** :
  - 2026-10-29 : fix: the key is the type itself when the JDK made it (its `equals` compares the types it is made
    of), and a value with the same parts otherwise, so that a `ParameterizedType` a caller builds on each call
    without `equals` does not grow the cache.

## BUG-20261031-01 — JSON-B: a type whose package is not opened fails with no word about the module

- **Date** : 2026-10-31
- **Statut** : FIXED 2026-10-31 (branch `fix/jsonb-access-cause`)
- **Module touché** : `champollion-jsonb` — `RuntimeBindingRegistry.readProperty`, the constructors, setters and
  fields of `RuntimeReadRegistry`
- **Symptôme** : the Vidocq tutorial returned a `Book` from a REST resource whose package the application module did
  not open: `GET` answered 500 `JsonbException: Failed to read property author`, `POST` 500
  `JsonbException: ctor failed for class com.example.lib.book.Book`. Neither message named the module access problem,
  which only showed deep in the cause.
- **Reproduction minimale** : `AccessFailuresTest` (`champollion-jsonb`): an `IllegalAccessException` on a type of a
  package its module opens to nobody.
- **Hypothèse de cause** : the reflective binding wrapped every failure in the same message, whatever the cause.
- **Investigations** :
  - 2026-10-31 : fix: `AccessFailures.wrap` adds, when the cause chain holds an `IllegalAccessException` or an
    `InaccessibleObjectException` and the type's named module does not open its package to Champollion,
    `: module M does not open package P to io.vidocq.champollion.jsonb — add `opens P;` to its module-info.java`.
    Reported by the vidocq-tutorial session (finding R3); Vidocq's `vidocq:check-module-info` now reports the same
    packages at build time (Vidocq BUG-20261031-04).

## BUG-20261101-01 — JSON-B runtime: a record holding an `Optional` of itself overflows the stack

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-pojo-hierarchy`): wider than reported — any type holding
  itself through a member (`Optional<Entry>`, `List<Node>`, `Map<String, Tree>`, a class's `List<Person>`) overflowed,
  on write and on read. Both registries now keep the set of classes whose writer/reader is being built; a member whose
  type names one of them gets a writer/reader resolved at its first use (`memberWriter`, `memberReader`,
  `GenericTypes.mentionsAny`). No `ThreadLocal`: the set is shared, a class another thread is building only makes a
  member lazy for nothing. `SelfReferencingTypesTest` (3, red before).
- **Module touché** : `champollion-jsonb` — `RuntimeBindingRegistry.resolveRecord` → `writerFor` → `parameterizedWriter`
- **Symptôme** : `toJson` of `record Entry(..., Optional<Entry> next)` throws `StackOverflowError`
  (`typeInfoOfDirectParents` / `findTypeInfo` / `resolveClass` repeated): resolving the writer of `Entry` resolves the
  writer of `Optional<Entry>` eagerly, which resolves `Entry` again before the first resolution is cached.
- **Reproduction minimale** : found by `RestBindingsTest` (`champollion-codegen-apt`) while comparing a generated binding
  with the runtime; the test now uses a non-recursive type and checks the recursive one
  (`aSelfReferencingRecordRoundTrips`) on the generated binding alone, which handles it.
- **Hypothèse de cause** : the writer of a component is resolved when the record's writer is built, not at first use;
  a self-reference needs a lazy (or placeholder) writer, as `ClassValue` does not guard re-entrant computation.

## BUG-20261101-02 — JSON-B: the types a Vidocq REST resource exchanges are bound by reflection, and need `opens`

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-build-time-bindings`)
- **Module touché** : `champollion-codegen-apt` (`JsonbStaticProcessor`, new `RestBindings`, `RestBindingEmitter`),
  `champollion-jsonb` (`JsonbLeaf`, `LeafCodecs`, `RuntimeReadRegistry`)
- **Symptôme** : the processor generated bindings for `@JsonbStatic` records only; nothing marks the DTOs of a Vidocq
  application, so JSON-B bound them by reflection at run time, and their packages had to be opened to Champollion
  (Vidocq BUG-20261030-24, BUG-20261031-04, champollion BUG-20261031-01).
- **Correctif** : the processor also reads the JAX-RS resources of the compilation (`@Path` classes, their resource
  methods' return types and entity parameters, through collections, maps, optionals and `CompletionStage`), follows the
  types their properties hold, and generates a binding for each record and final Object-rooted class whose mapping it
  can reproduce: properties from components, public getters/setters or public fields, `@JsonbProperty`,
  `@JsonbTransient`, `@JsonbNillable`, enums, collections, `Map<String, V>`, `Optional`, the native types (through the
  new exported `JsonbLeaf`, the runtime's own codecs), and the bindings of the types they hold. A type outside that
  (non-final class, a superclass, another JSON-B annotation, an array…) keeps the runtime mapping, with a compiler note
  saying why. The read side of the runtime now uses a generated binding below the root too, as the write side did.
  Processor option `champollion.jsonb.rest=false` turns it off.
- **Vérification** : `RestBindingsTest` compares each generated binding with the runtime (same JSON text, equal
  objects read back) on records, final classes with accessors or public fields, nested and cross-package types, every
  native type, nulls; `JsonbStaticBindingTest` (reads below the root), `JsonbLeafTest`.

## BUG-20261101-03 — JSON-B: the generated bindings skipped non-final classes and classes with a superclass

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-pojo-hierarchy`)
- **Module touché** : `champollion-codegen-apt` (`RestBindings`)
- **Symptôme** : BUG-20261101-02 generated bindings for records and final Object-rooted classes only; the classic DTO
  (`class Product extends BaseEntity`, getters and setters) kept the reflective mapping and its package's `opens`.
- **Correctif** : any concrete class with a no-argument constructor gets a binding, its inherited properties included
  (each class of the hierarchy from the top down, lexicographically within a class — the runtime's order); a
  non-public accessor is ignored as JSON-B's default visibility does, unless it hides a public field; a property
  declared on several classes of the hierarchy, or an interface default getter, keeps the runtime. The subclasses of a
  reached class compiled with it get their own binding. Checked against the runtime first: Champollion maps a value
  by its **declared** type (a `SpecialProduct` under `Product` is written with `Product`'s properties, at the root and
  as a member), so the binding of the declared type needs no check of the instance's class.
- **Vérification** : `RestBindingsTest` (POJO hierarchy written and read as the runtime, a subclass under its declared
  type and as the root, a public accessor inherited from a private class, an overridden getter and an abstract class
  kept on the runtime with their note).

## BUG-20261101-05 — APT: the generated bindings missed the JSON-B annotations of a package or a superclass

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-formats-creators`)
- **Module touché** : `champollion-codegen-apt` (`RestBindings`)
- **Symptôme** : the processor looked only at the class itself for type-level JSON-B annotations. A `package-info`
  carrying `@JsonbNillable`, `@JsonbDateFormat` or `@JsonbVisibility`, or a superclass carrying one, changed what the
  runtime wrote, but the generated binding ignored it: the two diverged.
- **Repro minimal** : `@JsonbNillable package shop;` + `record Book(String note)` returned by a resource: the runtime
  writes `{"note":null}`, the binding `{}`.
- **Cause** : `classAnnotations` checked `type.getAnnotationMirrors()` only.
- **Correctif** : every class of the hierarchy and their packages are checked; `@JsonbNillable`, `@JsonbDateFormat`
  and `@JsonbNumberFormat` there are implemented (they apply to the properties, in the runtime's lookup order), any
  other JSON-B annotation keeps the runtime mapping with a note. An annotated interface method a getter implements
  keeps the runtime too. `@JsonbNillable(false)` and `@JsonbProperty(nillable = true)` on a member are honoured.
- **Vérification** : `RestBindingsCustomisationsTest` (package `@JsonbNillable`/`@JsonbDateFormat`, package
  `@JsonbVisibility`, superclass `@JsonbPropertyOrder`, annotated interface method).

## BUG-20261101-06 — JSON-B: record components and public fields ignored part of the format annotations

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-formats-creators`)
- **Module touché** : `champollion-jsonb` (`RuntimeBindingRegistry`, `RuntimeReadRegistry`)
- **Symptôme** : a record component took `@JsonbDateFormat` from its accessor only: not from the record type or its
  package, and `@JsonbNumberFormat` not at all; its read ignored the format's locale; `@JsonbNillable` on the record
  type or package was ignored. A public field without a setter was written with its format but read without it.
- **Repro minimal** : `@JsonbDateFormat("dd/MM/yyyy") record Dated(LocalDate on)` writes `{"on":"1862-04-03"}`;
  `record Priced(@JsonbNumberFormat("#0.00") BigDecimal amount)` writes `{"amount":1.50}`; a class with
  `@JsonbDateFormat("dd/MM/yyyy") public LocalDate on;` cannot read back what it writes.
- **Cause** : records had their own date writer and reader (`customDateWriter`/`customDateReader`), and the field
  reader skipped the format lookup.
- **Correctif** : a record component goes through the bean lookup (accessor or field, then the type chain, then the
  packages) for both formats and nillability; the field reader applies the formats.
- **Vérification** : `RecordCustomisationsTest`; JSON-B 3.0 TCK unchanged (295 run, 0 failures, 0 errors, 5 skipped).

## BUG-20261101-07 — JSON-B: a `@JsonbNumberFormat` was shared across threads

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-formats-creators`)
- **Module touché** : `champollion-jsonb`
- **Symptôme** : concurrent writes or reads of a property under `@JsonbNumberFormat` could produce or parse wrong
  numbers.
- **Repro minimal** : 2,000 virtual threads writing and reading a bean whose `double` getter carries
  `@JsonbNumberFormat("#,##0.00")`: some round trips give another number.
- **Cause** : the writer and the reader built one `DecimalFormat` per property and used it from every thread;
  `DecimalFormat` is not thread-safe.
- **Correctif** : each write and read formats with its own copy (`clone()`) of the prepared format.
- **Vérification** : `RecordCustomisationsTest.aNumberFormatIsSafeAcrossThreads` (red before, green after).

## BUG-20261101-08 — JSON-B: a JSON `null` for a primitive `@JsonbCreator` parameter leaked an `IllegalArgumentException`

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-creators-adapters`)
- **Module touché** : `champollion-jsonb` (`RuntimeReadRegistry.invokeCreator`)
- **Symptôme** : `fromJson("{\"number\":null}", Account.class)` with `@JsonbCreator Account(@JsonbProperty("number")
  long number)` threw a raw `IllegalArgumentException` instead of a `JsonbException`.
- **Cause** : the reflective call of the creator wrapped `ReflectiveOperationException` only; passing `null` for a
  primitive parameter fails with `IllegalArgumentException`.
- **Correctif** : that exception is wrapped too.
- **Vérification** : `CreatorParametersTest`; found by the differential test of the generated creators.

## BUG-20261101-09 — APT: a class's static `@JsonbCreator` factory was ignored by its generated binding

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-creators-adapters`)
- **Module touché** : `champollion-codegen-apt` (`RestBindings`)
- **Symptôme** : a class with a public no-argument constructor and a static `@JsonbCreator` factory got a binding that
  read through `new T()` and the setters, while the runtime reads through the factory.
- **Cause** : the static methods were skipped before the creator check, which only looked at the constructors and
  instance methods.
- **Correctif** : constructors and static factories carrying `@JsonbCreator` are both found; the binding calls the
  creator (or the type keeps the runtime, with a note, when it cannot).
- **Vérification** : `RestBindingsCustomisationsTest.aCreatorFactoryWinsOverTheNoArgumentConstructor`.

## BUG-20261101-10 — APT: a record implementing a `@JsonbTypeInfo` interface lost its discriminator

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-serializers-polymorphism`)
- **Module touché** : `champollion-codegen-apt` (`RestBindings`)
- **Symptôme** : `record Circle(double radius) implements Shape`, with `@JsonbTypeInfo` on `Shape`, returned by a
  resource: the runtime writes `{"@type":"circle","radius":1.5}`, but the binding generated for `Circle` wrote
  `{"radius":1.5}` and, being static, replaced the runtime's mapping.
- **Cause** : the type-level annotations were looked for on the class and its superclasses only; a record's
  `@JsonbTypeInfo` comes from the interfaces it implements.
- **Correctif** : the processor builds the runtime's `@JsonbTypeInfo` chain (interfaces included). A record listed by
  its `@JsonbSubtype` writes and checks its discriminator; a class with such a chain keeps the runtime.
- **Vérification** : `RestBindingsCustomisationsTest` (`Circle` alone, and through the sealed `Shape`).

## BUG-20261101-13 — JSON-B: eight threads write less than one

- **Date** : 2026-11-01
- **Statut** : CLOSED 2026-11-02 — not reproducible, a measurement artifact
- **Module touché** : none
- **Symptôme** : `JsonbRestBindingBench.write_generated_adapters` with 20 lines wrote 1.48–1.52 ops/µs on one
  thread and 0.715–0.721 ops/µs in total on eight (BENCH-20261101-02).
- **Repro minimal** :
  ```bash
  java -jar champollion-bench/target/benchmarks.jar 'JsonbRestBindingBench.write_generated_adapters' -f 1 -wi 3 -w 2s -i 5 -r 2s -t 1 -p lines=20
  java -jar champollion-bench/target/benchmarks.jar 'JsonbRestBindingBench.write_generated_adapters' -f 1 -wi 3 -w 2s -i 5 -r 2s -t 8 -p lines=20
  ```
- **Investigation** : the same commands on the commit BENCH-20261101-02 measured (feab6af) give 1.60 → 9.71 ops/µs
  (6.1× on 8 threads, M5 Max), and the same on `main`. JMH `-prof stack` at 8 threads: 89.6 % RUNNABLE, all in
  serialization code (`WriterSink.append`, `GeneratorSink.appendLong`, the generated `write`), no BLOCKED thread.
  `-prof gc`: 5928 B/op whatever the thread count. On a quiet reference host (BENCH-20261102-01, macuntu, 6 cores),
  platform and virtual threads scale up to the cores and stay flat beyond.
- **Cause** : the original `-f 1` runs were taken while other builds loaded the Mac: CPU starvation, not contention.
- **Correctif** : none in code. Benchmarks are now taken with the pinned protocol of BENCH-20261102-01 (`-f 2`,
  warm-ups, a quiet host, load recorded before and after).

## BUG-20261101-11 — JSON-B: `@JsonbPropertyOrder` on a record was ignored

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-bindings-response-entities`)
- **Module touché** : `champollion-jsonb` (`RuntimeBindingRegistry`)
- **Symptôme** : `@JsonbPropertyOrder({"c", "a"}) record Ordered(String a, String b, String c)` was written
  `{"a":…,"b":…,"c":…}`: the record path never applied the annotation.
- **Cause** : `resolveRecord` and `propertiesFromRecord` built the components in declaration order and stopped
  there; `applyPropertyOrder` only ran for beans.
- **Correctif** : the components the annotation names come first, in its order, the others in their declaration
  order. JSON-B 3.1's TCK checks it (`RecordPropertyOrderTest.testCustomPropertyOrderOnRecord`, see
  `docs/tck-proposals.md`).
- **Vérification** : `RecordCustomisationsTest.aPropertyOrderOnARecordPutsItsComponentsFirst`; the generated
  binding does the same (`RestBindingsCustomisationsTest`).

## BUG-20261101-12 — JSON-B: CDI adapters were kept forever, and shared across containers

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `feat/jsonb-cdi-instances`)
- **Module touché** : `champollion-jsonb` (`CdiResolver`, the registries), new `champollion-jsonb-cdi`
- **Symptôme** : an adapter, serializer or deserializer resolved from CDI was resolved once per property, when the
  `Jsonb` built its mapping, and kept for the life of that `Jsonb`: a `@Dependent` one was never destroyed, and a
  `Jsonb` shared across containers (Cassini's is JVM-wide) went on using the first container's instance after it
  stopped.
- **Repro minimal** : one `Jsonb`, two Weld containers one after the other, a `@Dependent` adapter with a
  `@PreDestroy`: the second container gets the first one's instance, never destroyed.
- **Cause** : `CdiResolver.resolve` returned `CDI.current().select(type).get()`, captured by the writer and the reader.
- **Correctif** : the writers and readers ask, on each call, the registry `champollion-jsonb-cdi` installs per
  container (instances destroyed when it stops); without one, the instance obtained from `CDI.current()` is kept
  through its `Instance.Handle` and destroyed when the `Jsonb` closes.
- **Vérification** : `JsonbCdiRegistryTest` (two containers in one JVM, a `@Dependent` adapter destroyed on
  shutdown, the runtime's path, the `Jsonb` closing without the registry); `champollion-it-weld` and
  `champollion-it-openliberty` (the registry serves on Weld and on Liberty).

## BUG-20261101-14 — JSON-B CDI: Vauban could not create the registry of `champollion-jsonb-cdi` on the module path

- **Date** : 2026-11-01
- **Statut** : FIXED 2026-11-01 (branch `fix/jsonb-cdi-vauban-components`)
- **Module touché** : `champollion-jsonb-cdi` (`pom.xml`, `module-info.java`)
- **Symptôme** : a Vidocq application started on the original jar, not on the copy `vidocq:generate` enriched (the
  Vidocq examples' `@VidocqTest`, which did not bind `vidocq:test-path`), failed at start: `Cannot reflectively access
  io.vidocq.champollion.jsonb.cdi.JsonbCdiRegistry on the module path`, from the registry's `Startup` observer
  (vidocq#474, `vidocq-runtime-cassini-rest-example`).
- **Repro minimal** : `vidocq-runtime-cassini-rest-example` with `champollion-jsonb-cdi` in the REST bundle,
  `./mvnw -pl vidocq-runtime-examples/vidocq-runtime-external-rest-lib,vidocq-runtime-examples/vidocq-runtime-cassini-rest-example package`.
- **Cause** : the jar shipped no Vauban components, so Vauban fell back to reflection on a package that is not open.
- **Correctif** : the Vauban processor runs when the module compiles, as for `mansart-data-cdi` (mansart#68): the jar
  ships its `_VaubanComponents` (`provides io.vidocq.vauban.api.VaubanComponentProvider`), and opens nothing.
  `vauban-api` is a plain dependency: optional, Weld's reflective discovery could not load `_VaubanComponents` and
  gave up the registry (`champollion-it-weld`); with CDI exclusions, the declaration won Maven's mediation in a Vidocq
  codegen bundle and stripped the CDI API from the processor path.
- **Vérification** : `JsonbCdiModuleTest` (provides the components, opens nothing); `TodoResourceTest` of the example;
  `champollion-it-weld` and `champollion-it-openliberty` unchanged.

## BUG-20261102-01 — JSON-B: after a `vidocq dev` hot reload, the entities of the new layer are bound by reflection and need `opens`

- **Date** : 2026-11-02
- **Statut** : FIXED 2026-11-02 (branch `fix/hot-reload-static-bindings`). Reported by the vidocq-tutorial session
  (tutorial step 11).
- **Module touché** : `champollion-jsonb` — `StaticBindings`
- **Symptôme** : `GET /books` answers 200 with no `opens` on the entity package; after one `vidocq dev` hot reload it
  answers 500, `JsonbException: Failed to read property author: module … does not open package … to
  io.vidocq.champollion.jsonb`. A cold restart is fine. `Book$$Binding.class` exists in `target/classes`.
- **Reproduction minimale** : `vidocq create --name hrapp -x cassini-rest`, a public POJO `Book` with private fields
  and getters in a package `book` that the module does not open, a `@Path` resource returning `List<Book>`;
  `vidocq dev`, `GET /books` (200), touch the resource, wait for "Hot reload - restarting on a fresh application layer",
  `GET /books` (500). Reproduced end to end on the 0.4.0-SNAPSHOT of 2026-11-02.
- **Cause** : the `Jsonb` that Cassini serves requests with (`CassiniJsonbReaderWriter.DefaultJsonb`) is created once
  per JVM, in the parent layer, and outlives the application layer. `StaticBindings.fromServiceLoader` read the
  `META-INF/services/…JsonbBinding` files of the loaders it saw when the `Jsonb` was built (the library's and the
  context class loader's) and indexed the bindings by `Class`. A hot reload boots a fresh application layer under the
  same library: its `Book` is a new `Class` defined by a new loader, absent from that index, so `staticBindings.get`
  answered `null` and the runtime registries mapped the type through reflection. Whether the first layer was found at
  all depended on the context class loader of the thread that built the `Jsonb`.
- **Correctif** : an index made from `ServiceLoader` also answers for a type it does not hold: it reads, once, the
  services files of the type's own class loader and of the context class loader (unless the index was made from
  them), and keeps the answer in a `ClassValue`, that is with the class itself, so that the hit and the miss cost one
  lookup per class and a discarded layer stays collectable. The per-loader index is held through a weak reference.
  The reflective fallback is unchanged.
- **Vérification** : `StaticBindingsLaterLayerTest` (3: a layer booted after the `Jsonb`, a type without binding
  keeps the runtime mapping, a discarded layer is collected; red before); the TCK JSON-B 3.0 (295, 5 skipped as
  before); end to end on the tutorial-like app above: three hot reloads, `GET /books` 200 each time, no `opens`
  written to the module-info.

## BUG-20261102-02 — JSON-B: a `Jsonb` kept every application layer a `vidocq dev` hot reload discarded

- **Date** : 2026-11-02
- **Statut** : FIXED 2026-11-02 (branch `fix/jsonb-layer-leak`). Found by the static audit of the hot-reload leak (item 25
  of Vidocq/vidocq-workspace#40): 15 reloads of the audit app left 16 live `VaubanClassLoader`s; JFR `path-to-gc-roots`
  named the chain after Cassini and Cyrano had released their own statics (cassini#114, cyrano#64).
- **Module touché** : `champollion-jsonb` — `ComputedClassValue` (used by `RuntimeBindingRegistry.cache`,
  `RuntimeReadRegistry.classCache` and `StaticBindings.later`); `champollion-protobuf` — four static `Class` maps.
- **Symptôme** : memory grows by one application layer (~0.8 MB in the audit app) per hot reload; the old classes,
  their loader and the generated bindings stay reachable although nothing of the application refers to them.
- **Reproduction minimale** : `JsonbLayerLeakTest` — a layer defined by a child loader with a services file listing a
  generated binding, a `Jsonb` built under it, `toJson` of the entity, of a `List.of(e, e, e)` and of a `Map` holding
  it, the layer closed and dropped, `System.gc()`: the layer is still reachable.
- **Cause** : the registries cache a writer or reader per class in a per-instance `ClassValue`. For a class the JVM
  never discards (`ImmutableCollections$ListN`, `MapN`, …) the entry lives in the class for good; its value (the writer
  of the collection) is a lambda over the registry, and the registry reaches the `ClassValue` that is the weak key of
  the entry in that class: a weak key held by its own value is never cleared. The registry holds the generated
  bindings of the layer it was built for (`staticBindings.byType`), hence the layer's classes and loader. The audit
  heap dump could not show it: the chain ends in a "Class Loader Data" root. The static `ConcurrentHashMap<Class<?>, …>`
  caches of the Protobuf runtime (`Descriptors`, `EnumValueMap`, `RuntimeBinding`, `ProtobufJsonRuntime`) held the
  classes of the message records strongly.
- **Correctif** : `ComputedClassValue` keeps the value of a class of the bootstrap, platform or application loader in
  a map the cache owns (collected with the registry) and any other class's value in a `ClassValue`, in the class
  itself, as before. The four Protobuf maps became `ClassValue`s. The reflective fallback and the champollion#82
  later-layer lookup are unchanged.
- **Vérification** : `JsonbLayerLeakTest` (2; the first is red on `main`: a dropped `Jsonb` keeps its layer alive; the
  second guards a `Jsonb` kept across layers); unit tests of the reactor (`mvn test`: jsonb 693, protobuf 448, …);
  TCK JSON-B 3.0 `all` and `all --static`: 295 tests, 5 skipped as before; BENCH-20261102-02 (no measurable change).
  The loader count of the audit app after a hot-reload series is reported on the pull request.

## BUG-20261117-03 — TCK: the runners tested the last 0.3.0 snapshot, not the code of the reactor

- **Date** : 2026-11-17
- **Statut** : FIXED 2026-11-17 (branch `fix/tck-runner-tests-the-reactor`). Found when the producer job of
  champollion#98 failed in its TCK step: the first pull request to change code since the snapshot repository moved.
- **Module touché** : `champollion-tck/pom.xml` (official JSON-P 2.1 and JSON-B 3.0 TCK);
  `champollion-protobuf-tck/pom.xml` (Protobuf conformance wrapper, outside the reactor).
- **Symptôme** : two, for one cause.
  - From 2026-08-30 to 2026-11-17 each run of the official TCK, on a pull request or by hand, tested
    `champollion-jsonp` and `champollion-jsonb` `0.3.0-SNAPSHOT` (build `0.3.0-20260830.134029-19`, the last snapshot
    before the 0.3.0 release), not the `0.4.0-SNAPSHOT` the scripts had just installed. The two CDI tests of the
    JSON-B suite ran on the `vauban-core` of that line too. Seven entries of this file quote a TCK run as a proof
    (BUG-20261029-03 to -06, BUG-20261101-06, BUG-20261102-01 and -02): each of those runs was a run of that jar, and
    proved nothing about the change it is quoted for.
  - Since the `io.vidocq` snapshots are read from `maven.vidocq.dev` (2026-11-12), CI no longer takes them from the
    Sonatype snapshot repository, where the `0.3.0-SNAPSHOT` jars still are. `pr-validate / producer` fails on every
    pull request that changes code: `Could not find artifact io.vidocq.champollion:champollion-jsonp:jar:0.3.0-SNAPSHOT`
    (champollion#98, run 897).
- **Reproduction minimale** : on `main`, after `./mvnw -ntp install -DskipTests`:
  ```
  ./mvnw -ntp -Ptck,jsonp-tck -pl champollion-tck dependency:list -DincludeGroupIds=io.vidocq.champollion
  ```
  lists `champollion-jsonp:jar:0.3.0-SNAPSHOT` and `champollion-jsonb:jar:0.3.0-SNAPSHOT`, next to
  `champollion-api:jar:0.4.0-SNAPSHOT`. Where the old snapshot can still be downloaded, the suite then passes.
- **Cause** : the runner wrote the version of the implementation in a property of its own (`champollion.version`) and
  the version of `vauban-core` as a literal. The version bump after the 0.3.0 release (933d9cb, 2026-08-30) moved the
  runner's parent to `0.4.0-SNAPSHOT` and left both. The Protobuf wrapper has no parent: its own version and the two
  it names stayed behind the same way. Nothing failed while the old snapshot could be downloaded, so the gate stayed
  green on a jar nobody was changing.
- **Correctif** : `champollion-tck` declares `champollion-jsonp` and `champollion-jsonb` without a version, like the
  other modules of the reactor: `champollion-parent` manages them at `${project.version}`. `vauban-core` follows a
  `vauban.version` property, as in `champollion-jsonb-cdi`. `champollion-protobuf-tck` is on `0.4.0-SNAPSHOT`, and its
  runtime and code generator follow `${project.version}`: one line to change at the next bump.
- **Vérification** : on a private Maven repository, the reactor of this branch installed without tests, then the three
  suites as the scripts run them (`-Ptck,<profile> -pl champollion-tck test`).
  - `dependency:list` names `0.4.0-SNAPSHOT` for the three Champollion modules and for Vauban; the two tested jars
    have the SHA-256 of the ones in `target/`.
  - JSON-P 179 tests, pluggability 18, JSON-B 295 with 5 skipped, 0 failures. This is the first run of the official
    TCK on the code written since 2026-08-30, and it passes.
  - The Protobuf wrapper resolves `0.4.0-SNAPSHOT` and compiles against it. Google's `conformance_test_runner` is not
    on the machine: the conformance suite was not run. Four of the wrapper's eight unit tests fail before and after
    this change (BUG-20261117-04).

## BUG-20261117-04 — Protobuf conformance wrapper: four of its eight unit tests fail, and nothing runs them

- **Date** : 2026-11-17
- **Statut** : FIXED 2026-11-17 (branch `fix/protobuf-wrapper-tests`). Found while checking BUG-20261117-03.
- **Module touché** : `champollion-protobuf-tck` — `ConformanceRunnerTest` (tests only);
  `run-official-conformance-protobuf.sh`.
- **Symptôme** : `mvn -f champollion-protobuf-tck/pom.xml test` gives `Tests run: 8, Failures: 4`:
  `Messages.response_roundtrip_lost_null_distinction`, `Pipe.single_skipped_request_yields_skipped_response`,
  `Pipe.known_type_json_output` and `Pipe.known_type_protobuf_roundtrip`, each with `expected: <> but was: <null>`.
  The same four fail against `0.3.0-SNAPSHOT` and against `0.4.0-SNAPSHOT`.
- **Reproduction minimale** : the command above, after an install of the reactor.
- **Cause** : the tests expect a field absent from the wire to come back as the Java default (`""`). The fields of
  `ConformanceResponse` declare `explicitPresence = true` since 5e83642 (2026-05-22), and the runtime returns `null`
  for an absent field with explicit presence (`RuntimeBinding.defaultFor`, c93c7bb, same day): the tests were not
  changed with it. `run-official-conformance-protobuf.sh` built the wrapper with `-DskipTests`, and the module is
  outside the reactor, so no build ever ran them. The runtime is right: the eight fields are the members of the
  `oneof result`, and the runner writes only the member it set because the others are `null`.
- **Correctif** : the four tests state the behaviour of an explicit-presence field (`assertNull` on the unset
  members); `response_roundtrip_lost_null_distinction` is now `response_roundtrip_keeps_unset_members_null`. The
  script builds the wrapper with its tests, so a red wrapper stops the run before any conformance report.
- **Vérification** : on a private Maven repository (the script's Maven calls pointed at it with `MAVEN_ARGS`).
  - The script with the tests switched on and the old expectations: it stops at the wrapper's build,
    `Tests run: 8, Failures: 4`, exit 1.
  - With the fixed tests: `Tests run: 8, Failures: 0`; the script goes on to its degraded mode (Google's
    `conformance_test_runner` is not on the machine) and exits 0.
  - The conformance suite itself was not run, for the same reason.
- **Investigations** :
  - 2026-11-17 : the four failures reproduced on a private repository with `main`'s POM (0.3.0-SNAPSHOT) and with the
    fixed one (0.4.0-SNAPSHOT): they do not come from the version the wrapper tested.

## BUG-20261117-01 — Protobuf: a message type registered for `Any` kept the application layer that registered it

- **Date** : 2026-11-17
- **Statut** : FIXED 2026-11-17 (branch `fix/type-registry-layer-leak`). Latent leak listed by the layer audit
  (Vidocq/vidocq#631): the one strong `Class` map the fix of BUG-20261102-02 left in `champollion-protobuf`.
- **Module touché** : `champollion-protobuf` — `wkt.TypeRegistry`.
- **Symptôme** : an application that registers its message types (`TypeRegistry.register`) keeps the layer a
  `vidocq dev` hot reload discarded reachable until the next layer registers a type under each of the same names; a
  type the next layer no longer registers (renamed, removed) keeps its layer for good. Until then `lookup`, hence
  `Any.unpack()` and the JSON mapping of `Any`, answers with a class of the discarded layer. Not seen in the
  applications measured so far: none registers a type.
- **Reproduction minimale** : `TypeRegistryTest.aDiscardedLayerThatRegisteredAMessageTypeIsCollectable` — a layer
  defined by a child loader registers its own copy of a message type, the layer is dropped, `System.gc()`: the layer
  is still reachable.
- **Cause** : `TypeRegistry.BY_FULL_NAME`, a static `ConcurrentHashMap<String, Class<?>>` of the library, which
  outlives every application layer, held each registered class strongly.
- **Correctif** : the map holds each type through a `WeakReference`. A class is held by its class loader, so a type
  stays registered as long as its layer lives; once the layer is gone, `lookup` returns `null` and drops the entry.
- **Vérification** : `TypeRegistryTest` (3; the first is red on `main`; the second guards a type of a live layer
  across a collection; the third guards the replacement by a later layer of the same name); the reactor with
  `-Pquality verify`.

## BUG-20261117-02 — JSON-B CDI: an adapter whose class has a bounded type variable is created with `new`, without its injections

- **Date** : 2026-11-17
- **Statut** : FIXED on `fix/bean-class-lookup`. Found by the audit of the lookups by raw class made for
  Vidocq/vauban#335 (Vidocq/vidocq#652). The ticket expected the case once #335 is merged: it is there today, on Weld
  and on the Vauban of `main` (455067f5).
- **Module touché** : `champollion-jsonb-cdi` (`JsonbCdiRegistry`)
- **Symptôme** : an adapter, serializer or deserializer `BoundedAdapter<T extends Number>` annotated `@Dependent` is a
  bean. The registry does not serve it: the generated bindings and the runtime create it with its no-argument
  constructor. Its injected fields are `null`, its `@PostConstruct` and `@PreDestroy` methods never run, and nothing
  says so.
- **Reproduction minimale** : `JsonbCdiRegistryTest.aBoundedGenericAdapterIsServedAndDestroyedByItsContainer`
  (`injected by the container ==> expected: <<x>> but was: <x>`) and
  `theRuntimeUsesTheBoundedGenericAdapterOfTheRunningContainer` (`expected: <{"name":"<n>"}> but was: <{"name":"n"}>`).
- **Cause** : `JsonbCdiRegistry` asked `beans.select(type)`. The raw class of a bean whose class has a bounded type
  variable is not a type that bean can be looked up by (CDI 4.1 section 5.2.4). The lookup is unsatisfied, and the
  registry answers that the class is no bean.
- **Correctif** : when the lookup by type finds no bean and the class has type variables, the registry takes the bean
  of that class among the container's beans that have `@Default`: the one whose bean class is the class and that has,
  among its bean types, the class with its own type variables (`X<T>`, the type of the bean of a generic class, CDI
  4.1 section 2.2.1). That type tells it from a producer the class declares, of `X<Integer>` for example: such a
  producer is never served for `X`, even when the bean of `X` is `@Typed` away from it (`BeanContainer.getBeans`,
  `resolve`, `getReference`). The qualifiers of the lookup do not change. Two beans of the class with that type are
  ambiguous, as two beans of a type are: the class is created with `new`. The registry makes the handle of that bean
  itself, because `Instance.select` refuses a required type with a type variable (CDI 4.1 section 5.6.1,
  `IllegalArgumentException`): it creates the instance once, at its first use, and destroys it with `Bean.destroy`
  when the container stops, where it destroys the others. `CreationalContext.release()` alone is specified to destroy
  the dependents of an instance only. The beans are walked once per class, and only for a class with type variables:
  the answer is kept. Once the container stops, the registry serves nothing and creates nothing.
  `JsonbInstances.sourceFor` asks the sources whether they serve a class outside the lock that guards them: that
  question may now walk the beans of a container (it was asked under the lock before, a cost found in review).
- **Vérification** : `JsonbCdiRegistryTest`, on Weld: 11 new tests. Red before the first version of the fix: 4 of
  them. Red before the review's changes: `theBeanOfABoundedGenericClassIsServedNotAProducerItDeclares` (`expected:
  <true> but was: <false>`), `aProducerOfABoundedGenericClassIsNotServedForThatClass` (`expected: <false> but was:
  <true>`), `aStoppedRegistryCreatesNothing` (`a stopped registry serves nothing ==> expected: <false> but was:
  <true>`); `aBoundedGenericClassWithoutABeanIsDecidedOnce` is red without the cache of the classes without a bean
  (`the beans are walked once for the class ==> expected: <1> but was: <3>`); `JsonbInstancesTest.
  aSourceIsAskedWhetherItServesWithoutTheLockOfTheSources` was red with `serves` under the lock (`expected:
  <TERMINATED> but was: <BLOCKED>`). The switch to `Bean.destroy` has no red test: Weld and Vauban release a
  `@Dependent` instance either way; the `@PreDestroy` counts (`DESTROYED`) show that it runs once, on Weld and
  Vauban. The same tests on a Vauban container, with a project that is not committed (the reactor has no test on a
  Vauban container): red before the first version (4 of 9), green after it on the Vauban of `main` (455067f5) and of
  `fix/raw-type-assignability` (131fb3e6); after the review, 10 of 10 on `vauban-core` 0.4.0-20261117.232012-205.
  The official TCKs were not run: they do not load `champollion-jsonb-cdi`.

## BUG-20261117-05 — JSON-B CDI: the extension takes a generic adapter that is a bean for no bean, and fails the deployment

- **Date** : 2026-11-17
- **Statut** : FIXED on `fix/bean-class-lookup`, with BUG-20261117-02: found while fixing it, and without this fix
  that one does not ship for an adapter that injects (found in review).
- **Module touché** : `champollion-jsonb-cdi` (`JsonbCdiExtension`)
- **Symptôme** : a class the extension sees names, with `@JsonbTypeAdapter`, an adapter
  `BoundedAdapter<T extends Number>` that is annotated `@Dependent` and has an `@Inject` field. The deployment fails:
  `Champollion: …BoundedAdapter, named by a JSON-B annotation on …BoundedTagged.name, has @Inject members but is no
  bean: its injections would stay null; give it a bean-defining annotation (@Dependent, @ApplicationScoped...)`. Any
  generic adapter is concerned, with a bound or without one.
- **Reproduction minimale** : `JsonbCdiExtensionTest.aGenericAdapterThatInjectsAndIsABeanPassesTheValidation`: Weld
  without discovery, with the extension, the class that names the adapter, the adapter and its collaborator.
- **Cause** : `JsonbCdiExtension.bean` counts a bean for each of its types that is a class (`type.isClass()`). The only
  type of its class that a generic class has is parameterized, so the count stays 0 and `validate` takes the class for
  no bean.
  Where the extension does not see the class that names the adapter, nothing failed: a container in the annotated
  discovery mode gives it the bean classes only, as in `JsonbCdiRegistryTest`, which is why the tests of
  BUG-20261117-02 passed without this fix. Under Vauban the extension runs at the build of the application, and Vauban
  reports a parameterized bean type as a parameterized type too (`VaubanBceBeanInfo.types`, `TypeMapper`): the build
  failed the same way (read, not run).
- **Correctif** : `JsonbCdiExtension.bean` counts the bean of a class with type variables for that class too, as the
  registry looks it up: a class bean whose types include its class with its own type variables (`X<T>`). A bean
  `@Typed` away from that type is not counted, and the registry does not serve it either.
- **Vérification** : the test above, red before the fix with the message of the symptom
  (`DeploymentException: Champollion: …BoundedAdapter, named by a JSON-B annotation on …BoundedTagged.name, has
  @Inject members but is no bean`), green after it. Not run under a Vauban build.

## BUG-20261117-06 — JSON-B: without the registry, an adapter whose class has a bounded type variable is created with `new`

- **Date** : 2026-11-17
- **Statut** : FIXED on `fix/adapter-lookups-and-locks`. Found while fixing BUG-20261117-02: the same lookup by raw
  class, in another class.
- **Module touché** : `champollion-jsonb` (`CdiResolver.fromContainer`)
- **Symptôme** : in a container without the registry of `champollion-jsonb-cdi` (the module absent, or a container
  that runs no build compatible extension), the runtime takes the bean of an adapter from `CDI.current()`. An adapter
  `BoundedAdapter<T extends Number>` annotated `@Dependent` is created with its no-argument constructor instead: its
  injected fields are `null` (`expected: <{"name":"<n>"}> but was: <{"name":"n"}>`).
- **Reproduction minimale** : `JsonbCdiRegistryTest.withoutTheRegistryABoundedGenericAdapterIsInjected`: Weld without
  discovery, the adapter and its collaborator as bean classes, `JsonbBuilder.create().toJson(...)`.
- **Cause** : `CdiResolver.fromContainer` calls `CDI.current().select(beanClass)`, by reflection. The raw class of a
  bean whose class has a bounded type variable does not look it up (CDI 4.1 section 5.2.4): the lookup is unsatisfied
  and the resolver falls back to the constructor.
- **Correctif** : when the lookup by type is unsatisfied, `CdiResolver` takes the bean among the container's beans
  (`CDI.current().getBeanManager()`, `getBeans`, `resolve`, `getReference`), as the registry does, with method handles
  as for the rest of its CDI calls: the CDI API is no dependency of `champollion-jsonb`. The comparison of the bean
  types (`X<T>` with the class's own type variables) moved from the registry to `GenericBeanTypes`, in the `spi`
  package of `champollion-jsonb`, so both lookups share it. The `Jsonb` that obtained the instance destroys it when
  it closes, with `Bean.destroy` for a `@Dependent` bean. A CDI API without `BeanManager`, `Bean` or `Any.Literal`
  keeps the lookup by type alone.
- **Vérification** : the test above, red before the fix with the message of the symptom, green after it, with the
  `@PreDestroy` count at the close of the `Jsonb`; `GenericBeanTypesTest`, 5 tests. On Weld only: not run on a Vauban
  container.

## BUG-20261117-07 — JSON-B CDI: an adapter that has only another qualifier than `@Default` is created with `new`

- **Date** : 2026-11-17
- **Statut** : FIXED on `fix/adapter-lookups-and-locks`. Found while fixing BUG-20261117-02 and left as it was then:
  that fix kept the qualifiers of the lookup.
- **Module touché** : `champollion-jsonb-cdi` (`JsonbCdiRegistry`, `JsonbCdiExtension`); `CdiResolver`, in
  `champollion-jsonb`, asked the same way.
- **Symptôme** : an adapter annotated `@Dependent`, with a qualifier of its own, is a bean. The generated bindings and
  the runtime create it with its no-argument constructor: its injected fields are `null`
  (`injected by the container ==> expected: <<x>> but was: <x>`), and nothing says so.
- **Reproduction minimale** : `JsonbCdiRegistryTest.anAdapterWithAnotherQualifierIsServedByItsContainer`.
- **Cause** : `JsonbCdiRegistry` asks an `Instance<Object>` injected without a qualifier, so for `@Default`, which that
  bean does not have. `CdiResolver` asks `CDI.current().select(beanClass)`, which is for `@Default` too on Weld.
  `JsonbCdiExtension` counted the beans of a type whatever their qualifiers: one bean with `@Default` beside one with
  another qualifier was reported ambiguous, though the registry served the first.
- **Correctif** : when the lookup by type is unsatisfied, the registry and `CdiResolver` ask the container for the
  beans of the class with `@Any` (`getBeans`, `resolve`, `getReference`). A bean with `@Default` comes first, as for an
  injection point without a qualifier: one with another qualifier is served only when no bean of the class has
  `@Default`; two of them are ambiguous, and the class is created with `new`. The same holds for the bean of a class
  with a bounded type variable. The registry's public constructor is unchanged. The instance of a bean of a normal
  scope is its context's to destroy: the registry and the `Jsonb` release the reference only; a `@Dependent` one is
  destroyed with `Bean.destroy`. The registry asks the container once per class without a bean, generic or not: the
  answer is kept. `JsonbCdiExtension` counts the beans with `@Default` apart from the others, and reports as the
  registry serves.
- **Vérification** : `JsonbCdiRegistryTest`, on Weld, red before the fix: the test above,
  `aBoundedGenericAdapterWithAnotherQualifierIsServedAndDestroyed`,
  `anAdapterOfANormalScopeWithAnotherQualifierIsServedAndDestroyedOnce` (all three `expected: <<x>> but was: <x>`),
  `withoutTheRegistryAnAdapterWithAnotherQualifierIsInjected` (`expected: <{"name":"<n>"}> but was: <{"name":"n"}>`),
  `aClassWithoutABeanIsDecidedOnce` (`expected: <1> but was: <0>`), and `JsonbCdiExtensionTest.
  aBeanWithDefaultBesideOneWithAnotherQualifierIsNotAmbiguous` (`DeploymentException: … is ambiguous: 2 beans have its
  type`). `theBeanWithDefaultIsServedBesideOneWithAnotherQualifier` and
  `anAdapterWithAnotherQualifierThatInjectsPassesTheValidation` were green before: they guard what already held. On
  Weld only: not run on a Vauban container, whose `BeanInfo.qualifiers()` the extension reads at build.

## BUG-20261118-01 — JSON-B: `synchronized` blocks in the shipped core, against CLAUDE.md constraint 4

- **Date** : 2026-11-18
- **Statut** : FIXED on `fix/adapter-lookups-and-locks`. Found while splitting `champollion-jsonb-cdi` (branch
  `refactor/jsonb-cdi-vauban-split`), left out of that change: it is in `champollion-jsonb`, outside the split, and a
  lock change there wants its own JSON-B TCK run.
- **Module touché** : `champollion-jsonb` — `JsonbInstances` (`install`, `uninstall`, `sourceFor`, on `SOURCES`) and
  `StaticBindings` (on `LAYERS`).
- **Symptôme** : CLAUDE.md, constraint 4, says "No `synchronized`, no `ThreadLocal`"; four `synchronized` blocks ship.
  No failure seen: the blocks are short, run no I/O, and JDK 24+ no longer pins a virtual thread on a monitor
  (JEP 491). `ChampollionJsonb`'s Javadoc says "No `synchronized`" for its own caches only.
- **Reproduction minimale** : `grep -rn 'synchronized (' champollion-jsonb/src/main/java`.
- **Cause** : the registries of CDI sources and of hot-reload layers guard a `WeakHashMap` with its monitor. The
  architecture rules check thread-locals and platform threads, not monitors, so nothing caught it.
- **Correctif** : a `ReentrantLock` per map (`SOURCES_LOCK`, `LAYERS_LOCK`), held for the same statements as the
  monitor was. A new architecture rule, `ArchitectureRules.NO_SYNCHRONIZED`, forbids a `synchronized` method or block
  in the shipped classes. ArchUnit shows the modifier of a method only, so the rule reads each class file with the
  Class-File API for the monitor instructions of a block.
- **Vérification** : `ArchitectureRulesTest`, red before the fix: the rule named the four blocks
  (`StaticBindings.layer`, `JsonbInstances.install`, `sourceFor`, `uninstall`), and nothing else in the shipped
  modules. `ArchitectureRulesSelfTest`: the rule catches a fixture with a block and one with a `synchronized` method,
  and keeps one that uses a `ReentrantLock`. `JsonbInstancesTest.aSourceIsAskedWhetherItServesWithoutTheLockOfTheSources`
  now also stops on `WAITING`, the state of a thread that waits for a `java.util.concurrent` lock.

## BUG-20261222-52 — An IDE build kept the parser provider of a removed record in the services file

- **Date**: 2026-12-22
- **Status**: FIXED (fix/processor-incremental-aggregates)
- **Severity**: low (Eclipse and VS Code, after removing a `@ProtobufStatic` record)
- **Symptom**: `ProtobufStaticProcessor` merges the previous `META-INF/services/io.vidocq.champollion.protobuf.ParserProvider`
  with the providers it generates, so that an incremental build keeps the records it did not compile. It kept every
  previous line, also the provider of a record whose source was removed: `ServiceLoader` then fails with a
  `ServiceConfigurationError` on the missing class.
- **Minimal repro**: `ProtobufStaticProcessorTest.Generation.an_incremental_build_drops_the_provider_of_a_removed_record`.
- **Cause**: no check that a previous provider still exists.
- **Fix**: a previous line stays only when its class still resolves (an IDE deletes the files generated from a removed
  source). `JsonbStaticProcessor` already pruned its services file and `rest-bindings`; its `dependency-types` and
  `rest-entity-types` lists are read by the Maven goals only, which compile from a clean output, so they stay as they
  are.

## BUG-20261222-61 — JSON-P: an invalid number cut by a read was reported before the refusal

- **Date**: 2026-12-23
- **Status**: FIXED (test/champollion-fuzz)
- **Severity**: low
- **Module**: `champollion-jsonp`
- **Symptom**: `[1-2]` read one character at a time gave `VALUE_NUMBER 1` before refusing the document; read whole, it refused at once. The document was refused either way.
- **Minimal repro**: `NumberAcrossReadsTest`.
- **Cause**: the literal that spans two reads was not checked for one more number character, as the one standing whole in the buffer is.
- **Fix**: `JsonTokenizer.accumulateNumber` makes the same check.

## BUG-20261222-62 — JSON Pointer: an array index past `int` threw `NumberFormatException`

- **Date**: 2026-12-23
- **Status**: FIXED (test/champollion-fuzz)
- **Severity**: medium (a `PATCH` request got a server error instead of a refusal)
- **Module**: `champollion-jsonp`
- **Symptom**: `createPointer("/a/99999999999").getValue(document)` threw `NumberFormatException`, not `JsonException`; so did `add`, `replace`, `remove` and a JSON Patch.
- **Minimal repro**: `PointerIndexOverflowTest`.
- **Cause**: `parseIndex` checked the digits, not that they fit in an `int`.
- **Fix**: the overflow is a `JsonException`, as any index out of bounds.

## BUG-20261222-63 — JSON-B: a value its type cannot take left `fromJson` as the exception of that type

- **Date**: 2026-12-23
- **Status**: FIXED (test/champollion-fuzz)
- **Severity**: medium (a request body got a server error where a `JsonbException` mapper expects the refusal)
- **Module**: `champollion-jsonb`
- **Symptom**: `fromJson` threw `DateTimeParseException` for a bad date, instant, duration or zone, and `IllegalArgumentException` for a bad UUID or an unknown enum constant.
- **Minimal repro**: `RefusedDocumentExceptionTest`.
- **Cause**: `ChampollionJsonb.readValue` wrapped a stack overflow only.
- **Fix**: the exceptions a parsing class throws on a text (date and time, illegal argument or state, arithmetic) are wrapped in a `JsonbException`; a `JsonException` of the parser and the exceptions of the application stay as they are.

## BUG-20261222-64 — Protobuf: a stream that ends inside an embedded message was read as a whole message

- **Date**: 2026-12-23
- **Status**: FIXED (test/champollion-fuzz)
- **Severity**: high (truncated data accepted without an error)
- **Module**: `champollion-protobuf`
- **Symptom**: `parser.parseFrom(InputStream)` returned a message for bytes that `parseFrom(byte[])` refuses as truncated: an embedded message announcing more bytes than the stream held ended where the stream ended.
- **Minimal repro**: `TruncatedStreamMessageTest`.
- **Cause**: `StreamDecoder.isAtEnd` took the end of the stream for the end of the message, inside a pushed limit too.
- **Fix**: the end of the stream inside a pushed limit is a `MalformedProtobufException`.
