# How to change the format or an event schema

The `.cjfr` format version is `me.bechberger.condensed.Constants.VERSION` (today **4**). Version 4 is
the baseline: every later version must keep reading it. The guard is
`FormatCompatibilityTest` with the corpus in `src/test/resources/format-compat/v4/` (lossless,
default and reduced condensing of a real recording with custom and GC events, and a union-schema
pair of segments, each with the content it must read as). A change that breaks reading them
fails the build. Files of versions 1 to 3 are not read (`Unsupported old condensed-data format
version`, re-condense the recording).

## Checklist for a change of the format (how types, messages or encodings are written)

1. **Bump `Constants.VERSION`** (and say why in the comment above it). Writers write the new
   version only.
2. **Keep a reader for the previous version**: register an `Adapter` for it in
   `FormatVersions.ADAPTERS` (the one place that decides what is read; today only version 4).
   Put whatever differs between the versions in the adapter, not in `if (version < n)` branches
   scattered through the readers. Update `Constants.MIN_VERSION` only when you drop a version, and
   then say so loudly in the changelog (breaking: old files must be regenerated).
3. **Add a corpus directory for the new version**: write `src/test/resources/format-compat/v<N>/`
   with `mvn test -Dtest=FormatCompatibilityTest#generateTheCorpus -Dformat.corpus.generate=true`
   (adapt the test to the new directory), commit the files, and keep **all older directories
   unchanged**: they are the proof that the old files still read. Never regenerate a released
   version's corpus.
4. Add a test that reads the old corpus through the adapter and one that proves the clear error for
   versions below the oldest readable one (`LosslessGcEventsTest#oldFormatFilesAreRejectedWithAClearError`).
5. List the change under **Changed** in `CHANGELOG.md` (breaking if old files are no longer read)
   and in `docs/format.md`.

## Checklist for a change of an event schema (fields, types, units, names)

A schema change of events or structs **needs no new format version**: files carry their types,
and segments of different layouts are merged by the union schema ([Schema
Evolution](schema-evolution.md)).

1. Check the change against the **transition table** (`SchemaTransitions`, generated into
   `docs/schema-evolution.md`): a changed kind, widening, string or array change is already
   defined. If a kind change you need is not defined the way you want, change the rule in
   `SchemaTransitions`, regenerate the table (`mvn test -Dtest=SchemaTransitionsTest
   -Dregenerate.docs=true`) and extend the oracle in `SchemaTransitionsTest`.
2. A **renamed** field or event type, a **default** for a new field, a **unit or scale** change
   of the numbers, a **dropped** or **required** field: add a **migration rule** (`SchemaMigrations`,
   builder or `META-INF/condensed-data/schema-migrations.properties`), with `before` set to the
   time of the change if older files must not be touched afterwards.
3. Add a segment of the old layout next to one of the new layout to a test (see
   `SchemaMigrationsTest`, `SchemaRulesTest`, the corpus pair `union-a`/`union-b`).
4. If the change touches how combiners store events (`JFREventCombiner`), it changes the stored
   structure of combined events: that is a format change, follow the first checklist.
