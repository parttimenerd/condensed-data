# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

Per-bug detail lives in [BUGS.md](BUGS.md); this file summarizes user-visible changes.

## [Unreleased]

### Added

### Changed

### Deprecated

### Removed

### Fixed

### Security

## [0.2.1] - 2026-12-28

### Added

### Changed

### Deprecated

### Removed

### Fixed
- LOSSLESS keeps the setting descriptors of an event type (`enabled`, `threshold`, `stackTrace`, custom
  settings: name, setting type, label, description, content type): they are part of the event type
  description in the `.cjfr` and written as `setting` elements of the inflated JFR's metadata. The full
  metadata of an enabled event type without events is kept as well (B94, B97). Lossy tiers do not carry
  them; a LOSSLESS file grows by about 1 % for a recording with all JDK event types.

### Security

## [0.2.0] - 2026-12-28

### Breaking changes
- **The minimum JDK is now 21** (the library, the CLI and the agent are compiled with `--release 21`;
  before: 17). The released jars need JDK 21 or newer. (JDK 25 class files cannot be processed by the
  ProGuard that builds the minimal jar.)
- **Condensed format version 4: files written by older versions (1 to 3) are not read and must be
  regenerated** from the original recordings. They are rejected with `Unsupported old
  condensed-data format version N ... re-condense the original recording` (not read as garbage and
  not reported as damaged data). The version dispatch is in one place (`FormatVersions`), see
  [docs/format-changes.md](docs/format-changes.md). Changes of the format: adaptive floats (a
  custom `double` in the DEFAULT and REDUCED tiers is stored as float16/float32 only when the value
  fits, else as float64), the GC combiners store lists of observations (below), string keys in the
  `jdk.MetaspaceChunkFreeListSummary` combiner, an `"event"` marker as the last element of the
  description of event types.
- **The GC combiners keep every observation.** `jdk.TenuringDistribution`,
  `jdk.GCReferenceStatistics`, `jdk.ObjectCount`, `jdk.ObjectCountAfterGC`,
  `jdk.MetaspaceChunkFreeListSummary` and the `jdk.GCHeapSummary`/`G1HeapSummary`/`PSHeapSummary`/
  `MetaspaceSummary` pairs are still combined per GC id, but a GC id that reports the same key (age,
  reference type, object class, `when`) more than once no longer loses, sums or re-times the repeats:
  each key holds a list of observations with their own start time and event thread (lossless
  condensing of these events was not lossless before).
- **API additions and behaviour changes** that can affect users of the library: `JFRReader` has the
  new default methods `getSchemaRegistry()` and `getSegmentStartTime()`;
  `CombiningJFRReader` opens its inputs one at a time (`getAllKnownTypeNames()` and
  `inMemoryFooters()` cover the inputs read so far, `getInputStream()` after the end is the last
  input), and treats two inputs as the same only if their bytes are the same;
  `BasicJFRReader.getEndTime()` is the start of the latest event (not the last timestamp-valued
  field of any kind); `Configuration.isLossless()` decides periodic-event deduplication instead of
  the configuration being named `lossless`; strings are stored as UTF-8 whatever the default charset
  of the JVM is; `cjfr print --json --xml` and `cjfr agent --unknown-option` are errors (exit code 2).

### Added
- **Schema evolution (union schema).** Segments whose event or struct types have different fields
  (a field added or removed, `int` became `long`, a `@Timespan` unit changed, a nested struct or the
  stack trace/thread types grew a member) are combined, sliced, inflated and downgraded into **one
  JFR with one metadata entry per type name**: every field of every segment, the newest annotations
  and units (older values are converted from their own unit), numeric types widened, incompatible
  type changes keep the newest type and convert what is lossless, everything else becomes null and
  is reported (a warning once per field, `WritingJFRReader.getSchemaConflicts()` and
  `getSchemaConflictCount()`). Before, every same-named type used the layout of the first segment
  and silently zeroed or dropped the values of the others. See
  [docs/schema-evolution.md](docs/schema-evolution.md). API: `SchemaRegistry` (also
  `SchemaRegistry.scanFiles(...)` for readers that chain segments themselves),
  `JFRReader.getSchemaRegistry()`, `WritingJFRReader.setSchemaRegistry(...)`.
- **The table of every schema transition**: `SchemaTransitions` states, for every ordered pair of
  field kinds (boolean, byte, char, short, int, long, float, double, String, structs, and the arrays
  of each), the merged kind, the conversion of older and newer values, whether it is lossy and
  whether a value can be a conflict. The table in `docs/schema-evolution.md` is generated from it
  (a test fails when they differ) and is checked against an independent oracle for all pairs and the
  boundary values of every kind, and by a seeded random history of six layouts.
- **Declarative schema migrations** (`SchemaMigrations`, builder or
  `META-INF/condensed-data/schema-migrations.properties`): rename an event type or a field (one
  field with the values of all segments), a default for a field older segments lack, a named
  conversion of the values (unit, scale, string to number, your own), drop a field, require a field,
  each optionally only for segments before an instant. `SchemaRegistry.scanFiles(paths,
  migrations)`, `CombiningJFRReader.setMigrations(...)`.
- **Format compatibility guard**: `FormatCompatibilityTest` reads the golden corpus of format
  version 4 (`src/test/resources/format-compat/v4`) and compares it to stored content, so a change
  that breaks reading version 4 fails the build; [docs/format-changes.md](docs/format-changes.md) is
  the checklist for changing the format or an event schema.
- `Configuration.isLossless()`: true if no flag that reduces data is set, whatever the
  configuration is called.
- `FloatType.Type.ADAPTIVE32` and `ADAPTIVE16` (see the breaking changes).

### Changed
- `CombiningJFRReader` holds **one input segment at a time**: inputs are probed (start time, content
  identity), closed, and opened again when it is their turn, and closed as soon as they are
  exhausted, also when constructing fails or an input is a duplicate. Combining hundreds of
  segments needs the memory of one (a test combines 200 segments with a 128 MB heap).
- `WritingJFRReader` and `BasicJFRReader` skip empty or excluded combined events and deferred
  settings in a loop (no stack growth with many of them) and drop everything cached per input
  segment when the next one starts.
- `cjfr view --help` and the docs now describe the JDK-matching argument order
  (`cjfr view <view-or-event> <file...>`), native named-view rendering, and that the set of named
  views is read from the running JVM's own `view.ini` (jrt: runtime image) with fallback to the
  JDK `jfr view`.

### Fixed
- The minimal (ProGuard) jars are built again and work: ProGuard gets all JDK modules as library
  classes and runs on JDK 21. `docs/jar-releases.md` now describes the jars that are really
  published (the universal, `reader`, `jmc` and minimal jars) with measured sizes.
- Publishing: `condensed-data` (with the classifiers `reader` and `jmc`) and `condensed-data-reader`
  are both published to Maven Central with `central-publishing-maven-plugin` (signed, with sources
  and javadoc); `release.py` does the release (tests, jars, deploy, tag, GitHub release).
- Unsigned `byte` and `short` fields at their maximum (255 and 65535) no longer abort condensing,
  also in JDK-named events and nested structs.
- A message type id or reference token above the int range, an I/O error at a message boundary, EOF
  in a Boolean payload and integer widths outside 1 to 8 bytes in a type specification are corrupt
  file errors instead of a clean end, a null reference or a silent value.
- Corrupt array counts of elements without bytes, raw JFR metadata string lengths, and footer
  element counts no longer allocate until the heap is exhausted.
- Two different segments that start alike (same start time, configuration and first event) are no
  longer taken for duplicates, the inputs of a failing or duplicate combine are closed.
- `jdk.ZStatisticsCounter` and `jdk.ZStatisticsSampler` are no longer dropped when
  `WritingJFRReader` reads a reader that does not reconstitute; a failed final move of an inflated
  file deletes the temporary file; a huge `maxStackTraceDepth` no longer narrows to 0; a null event
  thread, worker or stack trace of a combined event no longer inherits the previous event's;
  `@DataAmount(BITS)` on `byte` and `short` fields; an application `@Timestamp` far in the future is
  no longer taken for the chunk duration; an event type without events keeps its metadata in the
  inflated file; a JFR whose only struct with a constant pool has one field is readable by the JDK
  parser (a constant `padding` field is added).
- `cjfr print --json` escapes all control characters, `--xml` replaces characters XML 1.0 cannot
  carry, `cjfr view --json` writes `null` for NaN and Infinity; a failed `cjfr benchmark` leaves no
  partial `.cjfr`.
- A custom `double` in a lossy tier no longer becomes `Infinity` or zero when it does not fit
  float16/float32 (precision loss in these tiers is accepted).
- `cjfr view network-utilization` now renders the read/write rate columns as a bit rate
  (`42.9 kbps`, `1.4 Mbps`) instead of byte sizes, and prefixes derived aggregate headers with
  `Avg.`/`Max.`/`Min.` to match `jfr view` (Bugs 291, 292).
- `cjfr view memory-leaks-by-class` / `memory-leaks-by-site` now report the correct
  most-recently-allocated sample per group (LAST_BATCH keeps the last event in a batch, not the
  first) (Bug 293).
- `cjfr view memory-leaks-by-site` now attributes each leak to its first application (non-JDK)
  stack frame instead of collapsing every allocation into a single `N/A` row (the synthetic
  `stackTrace.topApplicationFrame` accessor is now resolved) (Bug 294).
- `cjfr view` now groups plain integers ≥ 1000 with a thousands separator (`3,242`) to match
  `jfr view`'s digit grouping (Bug 295).

### Known limitations
- The setting descriptors of an event type (`enabled`, `threshold`, `stackTrace`, custom settings)
  are not stored in the condensed file and not written to the inflated one.
- For a minimal recording the REDUCED tier can be larger than DEFAULT (its start header and
  configuration cost more than its reductions save).

## [0.1.1] - 2026-07-26

### Added
- Native `cjfr view` that reimplements the JDK `jfr view` named views (parsing the on-system
  `view.ini`), so `cjfr view` is a drop-in replacement rendering output that matches `jfr view`.
- `LAST_BATCH` view aggregator and a synthetic `stackTrace.topNotInitFrame` field for site views.
- Combiners for `G1HeapRegionInformation`, `G1HeapRegionTypeChange` (grouped by `(from,to)`),
  `JavaMonitorEnter`/`Wait`, `JavaErrorThrow`, and lossless `ThreadPark` grouping.
- Deduplication of `ThreadAllocationStatistics` when allocated bytes are unchanged.

### Changed
- Lossless combiners moved into the `default` preset; `default` is now the default config for agents.
- Flagless fast path: the CLI opens `jdk.jfr.consumer` via a `Launcher-Agent-Class` so the
  positional `RecordedObject` accessor speeds up `condense` with zero user flags.

### Fixed
- **Agent recordings lose their timezone (Bug 290):** the agent never set `gmtOffset`, so inflated
  files rendered in UTC. Now seeded from the recording JVM's default zone.
- **Agent-condensed files fabricate a corrupt numeric event type (Bug 289):** ActiveSetting id
  remapping fell back to a bare number, breaking `jfr`/JMC. Fixed by seeding event types from
  `FlightRecorder` and hardening inflate against legacy files.
- **Timezone/`gmtOffset` preservation across inflate (Bug 264/265):** including summer DST offsets.
- **Lossless correctness (Bugs 275–284):** preserve per-entry startTimes and `@Timespan` sentinels;
  stop collapsing periodic time-series into combined-event timestamps.
- **Agent config (Bug 285/286):** honor `--condenser-config`; keep structural combiners off during
  on-the-fly config.
- `cjfr view` no longer dumps the raw `StackTrace` struct when a view selects `stackTrace` (Bug 288).
- Assorted agent fixes: correct `ownJAR()` resolution, `--rotating --max-size` triggering on
  compressible data, and passing the condenser config through to `BasicJFRWriter`/`StartMessage`.

### Performance
- `cjfr view` on large `.jfr` inputs: skip full-scan materialization and struct reconstitution on
  the `.cjfr` read path for named/event-filtered views (45s → ~1.5s).
- Shrunk `GCPhaseParallel` encoding; dropped unnecessary `GCWorker` event threads from `default`.

## [0.1.0] - 2026-07-10

Initial tagged baseline (`latest`): `.cjfr` format hardened with header validation and a
whole-file CRC32.
