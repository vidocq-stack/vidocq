# VDSMLT: the Vidocq database schema migration light tool

Date: 2026-12-20. Status: design, decided by the maintainer in chat on 2026-12-20, details marked *(call)* chosen by
the author of this document.

## Intent

Vidocq ships no third-party library at run time, with Flyway as the one tolerated exception in the schema migration
extensions (Liquibase left in 0.6.0, FSL since 5.0). The official Vidocq migration tool will be written later, by
another contributor, on the same SPI. Until then, VDSMLT is a deliberately small backend that copies the basics of
Flyway with nothing but `java.sql`, so that an application can start with versioned SQL scripts and no dependency.
Once VDSMLT is proven, Flyway leaves the monorepo too (a later pull request, not this one).

Success: an application that used `migration-flyway` with plain `V<version>__<description>.sql` scripts switches to
`migration-vdsmlt` by changing the extension id, keeps its scripts and folder, and starts.

## Goals

- A backend of the existing SPI (`vidocq-runtime-migration-extension`: `SchemaMigrator`, `MigrationTarget`,
  `MigrationResult`, `MigrationInfo`), engine id `vdsmlt`. The startup report, `VIDOCQ-MIG-001`, the dev console's
  migration panel and `vidocq.migration.engine` work unchanged.
- Zero runtime dependency: `java.sql`, the migration SPI, `vidocq-runtime-spi` (for `ApplicationLayer`).
- Versioned SQL scripts, applied once each, in version order, recorded in a history table.
- Applied scripts are checked at each start: a changed or missing applied script stops the start.
- Two instances starting together never run the same script twice.
- Works on the module path, in the application layer, in a jlink image and on the class path.

## Non-goals

- Repeatable (`R__`) and undo (`U__`) migrations, Java migrations, placeholders, callbacks, baseline, repair command,
  out-of-order mode, `filesystem:` locations, script encodings other than UTF-8.
- Compatibility with Flyway's `flyway_schema_history` table. The history table has a schema of its own; a database
  migrated by Flyway is taken over by hand (documented, see *Migrating from Flyway*).
- Procedural blocks that need a client-side delimiter (Oracle `/`, SQL Server `GO`, MySQL `DELIMITER`).

## Anti-goals

- No new runtime dependency, not even an optional one.
- No reflection, no dynamic proxy.
- No silent skip: every refusal names the script, the datasource and what to do.

## Module and identifiers *(call)*

| What | Value |
|---|---|
| Folder | `vidocq-runtime/vidocq-runtime-extensions/vidocq-runtime-extensions-essentials/vidocq-runtime-vdsmlt-migration-extension` |
| groupId / artifactId | `io.vidocq.runtime.extensions.essentials` / `vidocq-runtime-vdsmlt-migration-extension` |
| Java module | `io.vidocq.runtime.extensions.essentials.migration.vdsmlt` |
| Package | `io.vidocq.runtime.extensions.essentials.migration.vdsmlt` (nothing exported) |
| Catalog id | `migration-vdsmlt`, family `data`, `module-info.opens-resource-package = db.migration`, description `Vidocq light schema migrations (VDSMLT)` |
| Engine id | `vdsmlt` |
| Service | `provides io.vidocq.runtime.extensions.essentials.migration.SchemaMigrator with ...VdsmltSchemaMigrator`, plus the `META-INF/services` file (class path) |

Everything that lists `vidocq-runtime-flyway-migration-extension` or `migration-flyway` today lists the new module
too: the essentials `<modules>`, `vidocq-runtime/pom.xml` dependency management, the BOM, `vidocq-runtime-coverage`,
`vidocq-runtime-architecture-tests` (and `ConfigKeyDescriptionFilesTest`), the catalog, `ExtensionIdsTest`. The
accepted values of `vidocq.migration.engine` become `flyway,vdsmlt`.

## The history table

Name: `vdsmlt_schema_history` by default, changed by a property (maintainer's decision).

**Property** *(call)*: `vidocq.migration.table` for the default datasource, `vidocq.migration.<name>.table` for a
named one, in the existing `vidocq.migration.*` family so that the official tool can keep the key. It reaches the
backend through a new `MigrationTarget` component `historyTable` (`null` = the backend's default). The existing
`MigrationTarget` constructors stay and pass `null`, so no caller breaks. `FlywaySchemaMigrator` honours it too
(`FluentConfiguration.table(...)` when not `null`), so the key never silently does nothing. Both keys are declared in
the migration extension's `config-user-keys.properties` and read in `MigrationExtension.configure`, like
`cleanDisabled`.

The value must match `[A-Za-z_][A-Za-z0-9_]*`, optionally prefixed by a schema of the same form and a dot; anything
else stops the start with the key named. It is used unquoted.

Columns *(call)*:

| Column | Type | Content |
|---|---|---|
| `installed_rank` | `INT NOT NULL PRIMARY KEY` | 1, 2, 3, ... in the order applied; `0` is the lock row |
| `version` | `VARCHAR(50) NOT NULL` | as written in the file name, such as `1.2` |
| `description` | `VARCHAR(200) NOT NULL` | from the file name, `_` turned into spaces |
| `script` | `VARCHAR(1000) NOT NULL` | path relative to its location, such as `v1/V2__add_price.sql` |
| `checksum` | `VARCHAR(64) NOT NULL` | see *Checksum* |
| `installed_by` | `VARCHAR(100) NOT NULL` | the JDBC user (`DatabaseMetaData.getUserName()`, empty if `null`) |
| `installed_on` | `TIMESTAMP NOT NULL` | `CURRENT_TIMESTAMP` |
| `execution_time` | `INT NOT NULL` | milliseconds |
| `success` | `SMALLINT NOT NULL` | `1`, or `0` for a script that failed |

Only H2 and PostgreSQL are tested in this pull request. `BOOLEAN` is refused by SQL Server and by Oracle before 23,
so `success` is a `SMALLINT` (`1` or `0`) *(call)*: every database accepts it, and nothing else in the table is
database-specific.

The table is created when absent (`DatabaseMetaData.getTables` with the identifier case the driver stores, tried as
given, upper and lower). Two instances creating it at once: the loser's `CREATE TABLE` fails, it checks again that
the table exists and continues. The lock row (`installed_rank = 0`, version `0`, description `<< VDSMLT lock >>`,
script `<lock>`, success `1`) is inserted right after; a duplicate-key failure there is ignored after checking the
row exists. Rank 0 is never listed, counted or validated.

## Scripts

- **Locations**: `MigrationTarget.locations()`, default `classpath:db/migration` (`defaultLocations()`). A bare path
  means `classpath:`. Any other prefix stops the start (`vdsmlt reads classpath: locations only`).
- **Discovery** *(call)*: when `ApplicationLayer.home()` is present, list through `ApplicationLayer.list(layer, dir)`
  and read through the application loader, exactly as `FlywaySchemaMigrator` does (`lister()` and the loader it
  uses). Otherwise, scan `ClassLoader.getResources(dir)` of that loader, walking `file:` directories, `jar:` entries
  and `jrt:` paths. Sub-folders are read at any depth.
- **Names**: `V<version>__<description>.sql`. `<version>` is digits separated by `.` or `_` (`1`, `1.2`, `2_1`, read
  as `2.1`). Versions compare numerically part by part, missing parts are zero (`1` = `1.0`).
- **Other files**: a file that does not end in `.sql` is ignored (a `README.md`). A `.sql` file whose name does not
  match stops the start, naming the file (a `V1_init.sql` typo would otherwise never run). This differs from Flyway,
  deliberately.
- **Duplicates**: two scripts with the same version (as compared) stop the start, naming both.
- **failOnMissingLocations**: `true` and a location holding no `.sql` file stops the start; otherwise such a location
  is fine and, with no history either, the result has `nothingFound = true`.

## Checksum *(call)*

SHA-256 of the script's text after removing a leading UTF-8 BOM and turning `\r\n` and `\r` into `\n`, as lowercase
hex. Line-ending conversion by git on another machine therefore does not change it.

An empty checksum in the history means "not known yet": the next run writes the script's checksum into that row,
logs it at INFO, and does not refuse. This is how a database taken over from Flyway (whose CRC32 checksums are not
comparable) starts: its rows are copied with an empty checksum *(call)*.

## A run (`migrate`)

1. Open the **lock connection** (see *Drivers*), `autoCommit=false`. Create the table and lock row if needed
   (committed). Then `UPDATE <table> SET installed_by = installed_by WHERE installed_rank = 0` and keep that
   transaction open: a second instance blocks on the same row. A lock wait that fails (H2's lock timeout, for
   example) is retried every 500 ms for up to 60 s, then the start stops (`another instance holds the migration lock
   of <table> on <datasource>`). The row lock works on every database that has row locks; no database-specific SQL.
2. With the lock held, open the **work connection**, read the history (rank > 0, by rank) and the scripts.
3. **Validate**, stopping the start at the first problem, each message naming the datasource and the table:
   - a history row with `success = 0`: `V3 failed on <installed_on>. Fix the schema by hand, delete its row
     (installed_rank = N) from <table>, then start again`;
   - an applied script whose checksum differs: `V2 (v1/V2__add_price.sql) was changed after it was applied. Revert
     it, or, if the change is intended and already in the database, run: UPDATE <table> SET checksum = '<new>'
     WHERE installed_rank = N`;
   - an applied version with no script: `V2 is applied but no script has that version any more`;
   - a pending script older than the latest applied version: `V1.5 is older than the latest applied version V2:
     give it a later version`.
4. **Apply** each pending script in version order, each in its own transaction on the work connection
   (`autoCommit=false`): run its statements (see *Splitting*), insert its history row, commit. On a failure: roll
   back, insert a `success = 0` row in a transaction of its own, commit it, and stop the start with the
   script, the statement number, its first 200 characters and the driver's message. A database whose DDL commits
   implicitly (MySQL, Oracle, H2 for some statements) may keep part of the script; the failure row then tells the
   next start to stop until a human has looked. Logged at INFO: `vdsmlt: <datasource> applied V2 (add price) in
   12 ms`.
5. Roll back the lock transaction and close both connections, in a `finally`.
6. Return `MigrationResult(applied, version, nothingFound)`: `version` is the latest successful version, or
   `(none)`.

## Splitting

A script is split into statements at `;` outside of:

- single-quoted strings, `''` being an escaped quote; also `E'...'` with `\'` (PostgreSQL);
- double-quoted and backtick-quoted identifiers;
- `--` comments to the end of the line, and `/* ... */` comments, nested (PostgreSQL nests them);
- dollar-quoted bodies, `$$...$$` and `$tag$...$tag$` (PostgreSQL, H2).

A trailing statement without `;` counts. Blank statements and statements made of comments only are skipped. Each
statement runs with `Statement.execute`, comments kept. Unit tests cover each rule, and a PostgreSQL test runs a
script with a `CREATE FUNCTION ... $$ ... ; ... $$ LANGUAGE plpgsql`.

## `info` and `clean`

- `info`: applied = history rows by rank (version, description, type `SQL`, `installed_on` as ISO-8601, state
  `Success` or `Failed`); pending = valid scripts not applied, in version order, state `Pending`. It takes no lock.
  With no table yet, applied is empty.
- `clean` *(call)*: refused with `IllegalStateException` when `cleanDisabled()`. Otherwise, by
  `DatabaseMetaData.getDatabaseProductName()`: H2 runs `DROP ALL OBJECTS`; PostgreSQL drops and recreates
  `current_schema()` (`DROP SCHEMA <s> CASCADE`, `CREATE SCHEMA <s>`); any other database keeps the SPI's
  `UnsupportedOperationException`.

## Drivers

The JDBC driver belongs to the application. Connect through the drivers the backend's loader sees, as the removed
Liquibase extension did: copy `ApplicationDrivers` from `vidocq-runtime-liquibase-migration-extension` (still on
`origin/main` until the Liquibase removal merges, in git history after) with its tests, into the new package. The
loader is the one `FlywaySchemaMigrator` uses (`MigrationExtension.backendLoader()` or what it passes).

## Tests (TDD, red first)

- Unit: name parsing and version ordering, checksum normalisation (BOM, CRLF), the splitter rules, table-name
  validation.
- H2 (in-memory and file, test scope): first run, second run applies nothing, a new script, each validation
  refusal, a failing script leaves a failed row and the next start stops, the history table key, `info`, `clean`.
- Concurrency: two `migrate` calls on two threads against one H2 file database (and PostgreSQL): every script
  applied once, both return.
- PostgreSQL (Testcontainers, test scope, skipped without Docker as the Flyway module's `*PostgresIT` is): the run,
  dollar quoting, `clean`.
- Layered launch: the equivalent of Flyway's `LayeredMigrationProcessTest`, scripts found in the application layer.
- Engine selection with Flyway and VDSMLT both present: the existing message, and `vidocq.migration.engine=vdsmlt`.
- `MigrationTarget.historyTable` read from both keys; Flyway honours it.
- A runtime example: switch `vidocq-runtime-mansart-h2-example` from `migration-flyway` to `migration-vdsmlt`
  *(call)*: it is the visible proof that the switch is the extension id only.

## Documentation

- `schema-migration.adoc`: VDSMLT as a backend, its file names, the table key, its limits (non-goals), the
  validation messages, and *Migrating from Flyway*: keep the scripts; before the first start with VDSMLT (which would
  otherwise run every script again), create its table with the DDL the page gives, lock row included; copy the successful versioned rows of
  `flyway_schema_history` with one `INSERT ... SELECT` given in the page, with an empty checksum; the next start
  records the checksums.
- Every page that introduces VDSMLT says that it is a simple tool, made to start a project, and that a more
  complete migration tool, to complement it, is in development (maintainer's decision; no name, no date).
- `whats-new.adoc` entry, the extensions table, the CLI id table, `config-user-keys.properties` docs.
- `BENCH.md` is not concerned.

## Left to the builder

Class names and the split into classes; the exact log wording beyond the messages above;
how the jar and jrt scans are written.
