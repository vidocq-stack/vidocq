# Bugs — Noether Validation

Reproducible implementation defects in the provisional local provider.
Convention: workspace `AGENTS.md`. Status: OPEN → INVESTIGATING → FIXED → CLOSED.

## BUG-20261214-10 — `@Digits` accepts a number with an extreme exponent

- **Date**: 2026-12-14
- **Status**: FIXED on fix/noether-validation-bounds
- **Affected module**: `noether-validation-core`, `constraint.Numbers.fits` (every `@Digits` validator for
  `BigDecimal`, `BigInteger` and `CharSequence`)
- **Symptom**: `@Digits(integer = 3, fraction = 2)` accepts `new BigDecimal("1E+2147483647")`, the string
  `"1E2147483647"` and `new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE)`, numbers of more than two billion
  integral digits. An application that then calls `setScale`, `toPlainString` or `toBigInteger` on the accepted
  value builds a number of that many digits.
- **Minimal reproduction**: `NumericRangeTest.digitsRejectsNumbersWithAnExtremeExponent` (red: `TTTTTFFT`
  instead of `FFFFFFFT`).
- **Cause**: the integral digit count `precision() - scale()` was computed in `int`; for a scale near
  `Integer.MIN_VALUE` it overflows to a negative count, which passes any `integer` bound.
- **Fix**: the count is computed and compared in `long`. The other numeric validators compare with
  `BigDecimal.compareTo` and have no such arithmetic.

## BUG-20261214-11 — `@Email` throws out of `isValid` for a label too long once normalized, and converts an unbounded domain

- **Date**: 2026-12-14
- **Status**: FIXED on fix/noether-validation-bounds
- **Affected module**: `noether-validation-core`, `constraint.EmailValidatorForCharSequence`
- **Symptom**: a domain with a label of more than 1000 UTF-16 code units once normalized makes `IDN.toASCII`
  throw a bare `RuntimeException` ("input too long"), which escapes `isValid` instead of reporting the value
  invalid: validation fails with an exception. Short inputs reach it: `"a@" + "ﷺ".repeat(56)` (U+FDFA
  expands to 18 code units, 1008 in all) or `"a@" + "㌀".repeat(255)` (U+3300 expands to 4). The domain was
  also passed whole to the conversion, whatever its size: the 255-character limit was checked on the result only.
- **Minimal reproduction**: `BasicConstraintsTest.emailRefusesAShortDomainThatNormalizationMakesTooLong` and
  `emailRefusesAHugeInternationalizedDomainQuickly` (`"a@"` followed by 2,000,000 CJK characters, or by 1001)
  (red: `RuntimeException: input too long`).
- **Cause**: the JDK checks the length of a label after NFKC normalization and throws a `RuntimeException`; the
  validator caught only `IllegalArgumentException`, and bounded nothing before the conversion.
- **Fix**: any `RuntimeException` of the conversion makes the value invalid. Before the conversion, a domain of
  more than 1020 UTF-16 code units (4 × 255) and a value of more than 1085 (64 + `@` + 1020) are invalid, a bound
  loose enough for internationalized domains of legitimate length, supplementary characters included
  (`emailAcceptsADomainOfSupplementaryCharactersLongerThan255CodeUnits`: four labels of 40 × U+20000, 323 code
  units, 191 characters once converted). The 255-character limit on the converted domain stays authoritative.
  Behaviour change: a raw value beyond those bounds is now invalid without conversion.

## BUG-20261123-57 — The Validation TCK script installs the branch into the shared `~/.m2`

- **Date**: 2026-11-23 (same bug in the Persistence runner, see `noether-persistence/BUG.md`, and in Foy, Peano,
  Ibarra, Bodoni, Cassini, Champollion, Mansart and Kerckhoffs)
- **Status**: FIXED in `8fc6307a8`
- **Symptom**: `noether-validation-tck/run-official-tck-validation-3.1.sh` ran
  `(cd ../.. && ./mvnw -q -B -ntp -pl noether-validation/noether-validation-core -am install -DskipTests)`, then the
  TCK, on the default local repository, `~/.m2/repository`, shared by every build and session of the machine: a run
  from a branch replaced the published `noether-validation-core` snapshot there for every other build.
- **Repro**: reading the script (the runner is a standalone POM, outside the reactor: no test runs it).
- **Cause**: the script predates the workspace rule "never install into `~/.m2` from a branch build".
- **Fix**: both Maven calls take `-Dmaven.repo.local=<Noether folder>/.tck-repository
  -Dmaven.repo.local.tail=$HOME/.m2/repository` (`TCK_LOCAL_REPOSITORY` moves the first), the same private
  repository as the Persistence runner. `.tck-repository/` is git-ignored.

## BUG-20261018-01 — TraversableResolver reachability cache ignores the bean path

- **Date**: 2026-10-18
- **Status**: FIXED on fix/traversable-path-cache
- **Affected module**: `noether-validation-core`, `engine.ValidationRun.reachable`
- **Symptom**: a path-dependent resolver answer for a shared cascaded instance
  is reused at another path, producing violations for a path the resolver forbids.
- **Minimal reproduction**: root fields `a` and `b` both have `@Valid` and point
  to the same child with a null `@NotNull name`. A resolver forbids traversal
  under path `b`. Validation produces `a.name` and `b.name`, instead of only `a.name`.
- **Confirmed cause**: the per-bean reachability cache key includes the operation
  and member name but omits the resolver's path input.
- **Investigations**:
  - 2026-10-18: a scratch regression using the real validator reproduces both
    violations for the shared instance; distinct child instances correctly
    produce only `a.name`. Resolver tracing confirms no request for the shared
    child's second path. Evidence: session artifact
    `java25-review/b/src/repro/PathReachabilityRepro.java` and `b/output.txt`.
    No production fix or tracked regression has been applied.
  - 2026-11-15: reproduced by `ValidatorEngineTest.aSharedCascadedInstanceIsReachableOrNotAtEachPathOnItsOwn`
    (red: `a.name` and `b.name`). Fixed: the per-bean cache is now keyed by the property kind, its member
    name and the path it is reached at, so the resolver is asked once per property and path.
