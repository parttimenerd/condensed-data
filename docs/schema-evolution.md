# Schema evolution when combining segments

Segments written by different application versions (or JVMs) can define the **same event or
struct type name with different fields**: a field was added or removed, `int` became `long`,
a `@Timespan` changed its unit, a nested struct (stack trace, thread, your own value type) got a new
member.

`CombiningJFRReader` + `WritingJFRReader` (`cjfr inflate`, `cjfr print`, slicing, downgrading a
group of segments) turn all of them into **one JFR with one metadata entry per type name**: the
*union schema*. No event loses a value that the new layout can hold.

## Rules

A *merged layout* of a type name is built from the layouts of all segments, oldest first
(segments are ordered by their start time). The rules are data: the table of every change of a
field's kind is generated at the end of this page from `SchemaTransitions`, the rest is here
(each rule has a test in `SchemaRulesTest`, `SchemaUnionMatrixTest`, `SchemaTransitionsTest`).

| Change | Result |
|---|---|
| field only in some segments (added or removed) | it is in the union; events of segments without it get null (strings, structs, arrays) or the zero value (`0`, `false`) |
| fields in another order | the union is in the order of first appearance; the order of a segment does not matter for the values |
| event type only in some segments (added or removed) | present with its own layout; its events are complete |
| field type changes | see the generated table: the result kind, the conversion of older and newer values, lossy, conflict |
| `@Timespan` / `@Timestamp` unit changes (every direction) | the unit of the newest segment having the field; older values are `Duration`/`Instant` objects and are converted from the unit of their own segment (a finer to a coarser unit rounds down) |
| `@Unsigned` on or off, `@DataAmount`, `@Percentage`, `@Frequency`, `@MemoryAddress`, labels, descriptions, categories | those of the newest segment; values keep their bits (an unsigned `byte` 200 is `-56` once `@Unsigned` is gone) |
| constant pool or inline struct | the struct type is the same by name, its values are unchanged, the JFR type is the newest's |
| nested struct, stack trace, frame, thread, class types change layout | merged by name with the same rules, recursively; the stack frame type keeps its four canonical fields |
| a field becomes an array and goes back | scalar to array wraps the value, array to scalar takes the element of an array of exactly one, anything else is a conflict |
| names that differ only in case (`Value`, `value`) | two fields (and two types): names are case-sensitive |

Conflicts are never silent: the first value of each conflicting field logs a `WARNING` (logger
`me.bechberger.jfr.SchemaRegistry`), and `WritingJFRReader.getSchemaConflicts()` /
`getSchemaConflictCount()` (also `SchemaRegistry.getConflicts()`) return the fields with the number of
values that were set to null.

## How it works (and what it costs)

A JFR type is immutable once its first event is written, so the union must be known **before** the
first event of a type is written. `CombiningJFRReader.getSchemaRegistry()` makes one extra pass
over the segments (one at a time, nothing retained but the layouts) when there are two or more of
them; `WritingJFRReader` picks it up automatically. A single segment needs no extra pass.

Readers that chain segments themselves (for example a slicer that reads the segments one after
another) use the same mechanism:

```java
SchemaRegistry registry = SchemaRegistry.scanFiles(segmentPaths); // oldest first
var writer = new WritingJFRReader(reader, out);
writer.setSchemaRegistry(registry);
```

or implement `JFRReader.getSchemaRegistry()`.

If no registry is provided and a later segment has fields the already written type lacks, those
fields are dropped and reported as conflicts (`field not in the first layout`).

## Files

Layouts are read from the type definitions in each segment, nothing extra is stored. Format
version 4 (see the changelog) does not read files of older versions: re-condense the original
recordings.

## Migrations: renames, defaults, conversions

Changes the type matrix cannot know are declared as *migrations* (`SchemaMigrations`). The
registry applies them while it merges the layouts, so a combined file has **one** field with the
values of all segments. Rules use the **current** names (the type and field as they are called
now); a rule can be limited to the segments that started before an instant (`before`).

| Rule | Effect |
|---|---|
| `rename-type OLD NEW` | events and structs of type `OLD` are `NEW` (also nested, also in `ActiveSetting` ids) |
| `rename-field TYPE OLD NEW` | the field `OLD` of `TYPE` is an alias of `NEW`: one field, the values of both; chains work (`a` to `b` to `c`) |
| `default TYPE FIELD TEXT` | a segment that does not have the field gets this value (converted from text to the kind of the field) instead of null or zero |
| `convert TYPE FIELD CONVERTER KIND` | the values of the field are converted by the named converter first, then they are of kind `KIND` and the type matrix does the rest; built in: `identity`, `string-to-number`, `number-to-string`, `trim`, `lowercase`, `uppercase`, `ms-to-ns`, `us-to-ns`, `s-to-ms`, `ns-to-ms`, `ns-to-us`, `ms-to-s`, `scale:<factor>`, `divide:<divisor>`; your own with `SchemaMigrations.registerConverter` |
| `drop TYPE FIELD` | the field is not in the union, its values are discarded without a conflict |
| `required TYPE FIELD` | a segment without the field (and without a default) is a conflict (counted, warned once) |
| `optional TYPE FIELD` | a segment without the field gets null or zero, no conflict (the default of every field) |

A converter that fails on a value (`CONFLICT`) makes that value a conflict. Rules that contradict
each other (two renames of one field to different names, a cycle, a drop with a default or a
conversion, required and optional, the same rule twice, an unknown converter) are rejected when the
migrations are built, with a message that names both rules.

```java
var migrations = SchemaMigrations.builder()
        .renameField("app.Request", "durationMs", "duration")
        .convert("app.Request", "duration", "ms-to-ns", Kind.of(Base.LONG))
        .before(Instant.parse("2026-03-01T00:00:00Z")) // the segments before the change
        .defaultValue("app.Request", "route", "unknown")
        .build();
// reading several segments
var reader = CombiningJFRReader.fromPaths(paths).setMigrations(migrations);
// a reader that chains segments itself
var registry = SchemaRegistry.scanFiles(paths, migrations);
```

Or as a properties file, one numbered rule per key, applied in that order (an argument with spaces
in double quotes, an optional trailing `before=<ISO instant>`):

```properties
migration.1 = rename-field app.Request durationMs duration
migration.2 = convert app.Request duration ms-to-ns long before=2026-03-01T00:00:00Z
migration.3 = default app.Request route unknown
```

`SchemaMigrations.fromFile(path)` loads a file. Every resource
`META-INF/condensed-data/schema-migrations.properties` on the class path is loaded as the
`SchemaMigrations.defaults()` of every registry (a library ships the migrations of its own
events that way, for example the `jfrctx` events of the companion).

## Every transition of a field's kind

Generated from `SchemaTransitions` (a test fails when this block and the code differ; regenerate
with `mvn test -Dtest=SchemaTransitionsTest -Dregenerate.docs=true`). For an older and a newer kind
of a field: the kind of the merged field, what happens to the values of the older and of the newer
segments, if a value can change (lossy: rounding, or lost) and if a value can be a conflict (it
cannot be converted, becomes null or zero and is reported). `other struct` is a struct with another
type name than the older struct. A `char` is carried as its code and converted to text as the
character, integral values outside the range of the target kind (the signed and the unsigned range
of its width) are conflicts, `true`/`false` and `0`/`1` convert in both directions.

<!-- BEGIN GENERATED TRANSITIONS -->

| older | newer | result | older values | newer values | lossy | conflict |
|---|---|---|---|---|---|---|
| boolean | boolean | boolean | unchanged | unchanged | no | no |
| boolean | boolean[] | boolean[] | array of one element | unchanged | no | no |
| boolean | byte | byte | 0 or 1 | unchanged | no | no |
| boolean | byte[] | byte[] | array of one element | unchanged | no | no |
| boolean | char | char | 0 or 1 | unchanged | no | no |
| boolean | char[] | char[] | array of one element | unchanged | no | no |
| boolean | short | short | 0 or 1 | unchanged | no | no |
| boolean | short[] | short[] | array of one element | unchanged | no | no |
| boolean | int | int | 0 or 1 | unchanged | no | no |
| boolean | int[] | int[] | array of one element | unchanged | no | no |
| boolean | long | long | 0 or 1 | unchanged | no | no |
| boolean | long[] | long[] | array of one element | unchanged | no | no |
| boolean | float | float | 0 or 1 | unchanged | no | no |
| boolean | float[] | float[] | array of one element | unchanged | no | no |
| boolean | double | double | 0 or 1 | unchanged | no | no |
| boolean | double[] | double[] | array of one element | unchanged | no | no |
| boolean | String | String | as text | unchanged | no | no |
| boolean | String[] | String[] | array of one element | unchanged | no | no |
| boolean | struct | struct | null, conflict | unchanged | yes | yes |
| boolean | struct[] | struct[] | array of one element | unchanged | yes | yes |
| boolean | other struct | other struct | null, conflict | unchanged | yes | yes |
| boolean | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| boolean[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | boolean[] | boolean[] | unchanged | unchanged | no | no |
| boolean[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | byte[] | byte[] | each element converted | unchanged | no | no |
| boolean[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | char[] | char[] | each element converted | unchanged | no | no |
| boolean[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | short[] | short[] | each element converted | unchanged | no | no |
| boolean[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | int[] | int[] | each element converted | unchanged | no | no |
| boolean[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | long[] | long[] | each element converted | unchanged | no | no |
| boolean[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | float[] | float[] | each element converted | unchanged | no | no |
| boolean[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | double[] | double[] | each element converted | unchanged | no | no |
| boolean[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | String[] | String[] | each element converted | unchanged | no | no |
| boolean[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| boolean[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| boolean[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| byte | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| byte | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| byte | byte | byte | unchanged | unchanged | no | no |
| byte | byte[] | byte[] | array of one element | unchanged | no | no |
| byte | char | int | unchanged | unchanged | no | no |
| byte | char[] | int[] | array of one element | each element converted | no | no |
| byte | short | short | unchanged | unchanged | no | no |
| byte | short[] | short[] | array of one element | unchanged | no | no |
| byte | int | int | unchanged | unchanged | no | no |
| byte | int[] | int[] | array of one element | unchanged | no | no |
| byte | long | long | unchanged | unchanged | no | no |
| byte | long[] | long[] | array of one element | unchanged | no | no |
| byte | float | float | as floating point | unchanged | no | no |
| byte | float[] | float[] | array of one element | unchanged | no | no |
| byte | double | double | as floating point | unchanged | no | no |
| byte | double[] | double[] | array of one element | unchanged | no | no |
| byte | String | String | as text | unchanged | no | no |
| byte | String[] | String[] | array of one element | unchanged | no | no |
| byte | struct | struct | null, conflict | unchanged | yes | yes |
| byte | struct[] | struct[] | array of one element | unchanged | yes | yes |
| byte | other struct | other struct | null, conflict | unchanged | yes | yes |
| byte | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| byte[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| byte[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | byte[] | byte[] | unchanged | unchanged | no | no |
| byte[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | char[] | int[] | each element converted | each element converted | no | no |
| byte[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | short[] | short[] | each element converted | unchanged | no | no |
| byte[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | int[] | int[] | each element converted | unchanged | no | no |
| byte[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | long[] | long[] | each element converted | unchanged | no | no |
| byte[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | float[] | float[] | each element converted | unchanged | no | no |
| byte[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | double[] | double[] | each element converted | unchanged | no | no |
| byte[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | String[] | String[] | each element converted | unchanged | no | no |
| byte[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| byte[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| byte[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| char | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| char | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| char | byte | int | unchanged | unchanged | no | no |
| char | byte[] | int[] | array of one element | each element converted | no | no |
| char | char | char | unchanged | unchanged | no | no |
| char | char[] | char[] | array of one element | unchanged | no | no |
| char | short | int | unchanged | unchanged | no | no |
| char | short[] | int[] | array of one element | each element converted | no | no |
| char | int | int | unchanged | unchanged | no | no |
| char | int[] | int[] | array of one element | unchanged | no | no |
| char | long | long | unchanged | unchanged | no | no |
| char | long[] | long[] | array of one element | unchanged | no | no |
| char | float | float | as floating point | unchanged | no | no |
| char | float[] | float[] | array of one element | unchanged | no | no |
| char | double | double | as floating point | unchanged | no | no |
| char | double[] | double[] | array of one element | unchanged | no | no |
| char | String | String | as text | unchanged | no | no |
| char | String[] | String[] | array of one element | unchanged | no | no |
| char | struct | struct | null, conflict | unchanged | yes | yes |
| char | struct[] | struct[] | array of one element | unchanged | yes | yes |
| char | other struct | other struct | null, conflict | unchanged | yes | yes |
| char | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| char[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| char[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | byte[] | int[] | each element converted | each element converted | no | no |
| char[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | char[] | char[] | unchanged | unchanged | no | no |
| char[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | short[] | int[] | each element converted | each element converted | no | no |
| char[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | int[] | int[] | each element converted | unchanged | no | no |
| char[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | long[] | long[] | each element converted | unchanged | no | no |
| char[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | float[] | float[] | each element converted | unchanged | no | no |
| char[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | double[] | double[] | each element converted | unchanged | no | no |
| char[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | String[] | String[] | each element converted | unchanged | no | no |
| char[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| char[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| char[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| short | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| short | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| short | byte | short | unchanged | unchanged | no | no |
| short | byte[] | short[] | array of one element | each element converted | no | no |
| short | char | int | unchanged | unchanged | no | no |
| short | char[] | int[] | array of one element | each element converted | no | no |
| short | short | short | unchanged | unchanged | no | no |
| short | short[] | short[] | array of one element | unchanged | no | no |
| short | int | int | unchanged | unchanged | no | no |
| short | int[] | int[] | array of one element | unchanged | no | no |
| short | long | long | unchanged | unchanged | no | no |
| short | long[] | long[] | array of one element | unchanged | no | no |
| short | float | float | as floating point | unchanged | no | no |
| short | float[] | float[] | array of one element | unchanged | no | no |
| short | double | double | as floating point | unchanged | no | no |
| short | double[] | double[] | array of one element | unchanged | no | no |
| short | String | String | as text | unchanged | no | no |
| short | String[] | String[] | array of one element | unchanged | no | no |
| short | struct | struct | null, conflict | unchanged | yes | yes |
| short | struct[] | struct[] | array of one element | unchanged | yes | yes |
| short | other struct | other struct | null, conflict | unchanged | yes | yes |
| short | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| short[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| short[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | byte[] | short[] | unchanged | each element converted | no | no |
| short[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | char[] | int[] | each element converted | each element converted | no | no |
| short[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | short[] | short[] | unchanged | unchanged | no | no |
| short[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | int[] | int[] | each element converted | unchanged | no | no |
| short[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | long[] | long[] | each element converted | unchanged | no | no |
| short[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | float[] | float[] | each element converted | unchanged | no | no |
| short[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | double[] | double[] | each element converted | unchanged | no | no |
| short[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | String[] | String[] | each element converted | unchanged | no | no |
| short[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| short[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| short[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| int | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| int | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| int | byte | int | unchanged | unchanged | no | no |
| int | byte[] | int[] | array of one element | each element converted | no | no |
| int | char | int | unchanged | unchanged | no | no |
| int | char[] | int[] | array of one element | each element converted | no | no |
| int | short | int | unchanged | unchanged | no | no |
| int | short[] | int[] | array of one element | each element converted | no | no |
| int | int | int | unchanged | unchanged | no | no |
| int | int[] | int[] | array of one element | unchanged | no | no |
| int | long | long | unchanged | unchanged | no | no |
| int | long[] | long[] | array of one element | unchanged | no | no |
| int | float | double | as floating point | as floating point | no | no |
| int | float[] | double[] | array of one element | each element converted | no | no |
| int | double | double | as floating point | unchanged | no | no |
| int | double[] | double[] | array of one element | unchanged | no | no |
| int | String | String | as text | unchanged | no | no |
| int | String[] | String[] | array of one element | unchanged | no | no |
| int | struct | struct | null, conflict | unchanged | yes | yes |
| int | struct[] | struct[] | array of one element | unchanged | yes | yes |
| int | other struct | other struct | null, conflict | unchanged | yes | yes |
| int | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| int[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| int[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | byte[] | int[] | unchanged | each element converted | no | no |
| int[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | char[] | int[] | unchanged | each element converted | no | no |
| int[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | short[] | int[] | unchanged | each element converted | no | no |
| int[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | int[] | int[] | unchanged | unchanged | no | no |
| int[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | long[] | long[] | each element converted | unchanged | no | no |
| int[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | float[] | double[] | each element converted | each element converted | no | no |
| int[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | double[] | double[] | each element converted | unchanged | no | no |
| int[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | String[] | String[] | each element converted | unchanged | no | no |
| int[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| int[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| int[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| long | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| long | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| long | byte | long | unchanged | unchanged | no | no |
| long | byte[] | long[] | array of one element | each element converted | no | no |
| long | char | long | unchanged | unchanged | no | no |
| long | char[] | long[] | array of one element | each element converted | no | no |
| long | short | long | unchanged | unchanged | no | no |
| long | short[] | long[] | array of one element | each element converted | no | no |
| long | int | long | unchanged | unchanged | no | no |
| long | int[] | long[] | array of one element | each element converted | no | no |
| long | long | long | unchanged | unchanged | no | no |
| long | long[] | long[] | array of one element | unchanged | no | no |
| long | float | double | as floating point | as floating point | yes | no |
| long | float[] | double[] | array of one element | each element converted | yes | no |
| long | double | double | as floating point | unchanged | yes | no |
| long | double[] | double[] | array of one element | unchanged | yes | no |
| long | String | String | as text | unchanged | no | no |
| long | String[] | String[] | array of one element | unchanged | no | no |
| long | struct | struct | null, conflict | unchanged | yes | yes |
| long | struct[] | struct[] | array of one element | unchanged | yes | yes |
| long | other struct | other struct | null, conflict | unchanged | yes | yes |
| long | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| long[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| long[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | byte[] | long[] | unchanged | each element converted | no | no |
| long[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | char[] | long[] | unchanged | each element converted | no | no |
| long[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | short[] | long[] | unchanged | each element converted | no | no |
| long[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | int[] | long[] | unchanged | each element converted | no | no |
| long[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | long[] | long[] | unchanged | unchanged | no | no |
| long[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | float[] | double[] | each element converted | each element converted | yes | no |
| long[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | double[] | double[] | each element converted | unchanged | yes | no |
| long[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | String[] | String[] | each element converted | unchanged | no | no |
| long[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| long[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| long[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| float | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| float | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| float | byte | float | unchanged | as floating point | no | no |
| float | byte[] | float[] | array of one element | each element converted | no | no |
| float | char | float | unchanged | as floating point | no | no |
| float | char[] | float[] | array of one element | each element converted | no | no |
| float | short | float | unchanged | as floating point | no | no |
| float | short[] | float[] | array of one element | each element converted | no | no |
| float | int | double | as floating point | as floating point | no | no |
| float | int[] | double[] | array of one element | each element converted | no | no |
| float | long | double | as floating point | as floating point | yes | no |
| float | long[] | double[] | array of one element | each element converted | yes | no |
| float | float | float | unchanged | unchanged | no | no |
| float | float[] | float[] | array of one element | unchanged | no | no |
| float | double | double | as floating point | unchanged | no | no |
| float | double[] | double[] | array of one element | unchanged | no | no |
| float | String | String | as text | unchanged | no | no |
| float | String[] | String[] | array of one element | unchanged | no | no |
| float | struct | struct | null, conflict | unchanged | yes | yes |
| float | struct[] | struct[] | array of one element | unchanged | yes | yes |
| float | other struct | other struct | null, conflict | unchanged | yes | yes |
| float | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| float[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| float[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | byte[] | float[] | unchanged | each element converted | no | no |
| float[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | char[] | float[] | unchanged | each element converted | no | no |
| float[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | short[] | float[] | unchanged | each element converted | no | no |
| float[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | int[] | double[] | each element converted | each element converted | no | no |
| float[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | long[] | double[] | each element converted | each element converted | yes | no |
| float[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | float[] | float[] | unchanged | unchanged | no | no |
| float[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | double[] | double[] | each element converted | unchanged | no | no |
| float[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | String[] | String[] | each element converted | unchanged | no | no |
| float[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| float[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| float[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| double | boolean | boolean | 0 and 1 only, else conflict | unchanged | yes | yes |
| double | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| double | byte | double | unchanged | as floating point | no | no |
| double | byte[] | double[] | array of one element | each element converted | no | no |
| double | char | double | unchanged | as floating point | no | no |
| double | char[] | double[] | array of one element | each element converted | no | no |
| double | short | double | unchanged | as floating point | no | no |
| double | short[] | double[] | array of one element | each element converted | no | no |
| double | int | double | unchanged | as floating point | no | no |
| double | int[] | double[] | array of one element | each element converted | no | no |
| double | long | double | unchanged | as floating point | yes | no |
| double | long[] | double[] | array of one element | each element converted | yes | no |
| double | float | double | unchanged | as floating point | no | no |
| double | float[] | double[] | array of one element | each element converted | no | no |
| double | double | double | unchanged | unchanged | no | no |
| double | double[] | double[] | array of one element | unchanged | no | no |
| double | String | String | as text | unchanged | no | no |
| double | String[] | String[] | array of one element | unchanged | no | no |
| double | struct | struct | null, conflict | unchanged | yes | yes |
| double | struct[] | struct[] | array of one element | unchanged | yes | yes |
| double | other struct | other struct | null, conflict | unchanged | yes | yes |
| double | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| double[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| double[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | byte[] | double[] | unchanged | each element converted | no | no |
| double[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | char[] | double[] | unchanged | each element converted | no | no |
| double[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | short[] | double[] | unchanged | each element converted | no | no |
| double[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | int[] | double[] | unchanged | each element converted | no | no |
| double[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | long[] | double[] | unchanged | each element converted | yes | no |
| double[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | float[] | double[] | unchanged | each element converted | no | no |
| double[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | double[] | double[] | unchanged | unchanged | no | no |
| double[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | String[] | String[] | each element converted | unchanged | no | no |
| double[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| double[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| double[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| String | boolean | boolean | true/false, else conflict | unchanged | yes | yes |
| String | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| String | byte | byte | parsed, else conflict | unchanged | yes | yes |
| String | byte[] | byte[] | array of one element | unchanged | yes | yes |
| String | char | char | one character, else conflict | unchanged | yes | yes |
| String | char[] | char[] | array of one element | unchanged | yes | yes |
| String | short | short | parsed, else conflict | unchanged | yes | yes |
| String | short[] | short[] | array of one element | unchanged | yes | yes |
| String | int | int | parsed, else conflict | unchanged | yes | yes |
| String | int[] | int[] | array of one element | unchanged | yes | yes |
| String | long | long | parsed, else conflict | unchanged | yes | yes |
| String | long[] | long[] | array of one element | unchanged | yes | yes |
| String | float | float | parsed, else conflict | unchanged | yes | yes |
| String | float[] | float[] | array of one element | unchanged | yes | yes |
| String | double | double | parsed, else conflict | unchanged | yes | yes |
| String | double[] | double[] | array of one element | unchanged | yes | yes |
| String | String | String | unchanged | unchanged | no | no |
| String | String[] | String[] | array of one element | unchanged | no | no |
| String | struct | struct | null, conflict | unchanged | yes | yes |
| String | struct[] | struct[] | array of one element | unchanged | yes | yes |
| String | other struct | other struct | null, conflict | unchanged | yes | yes |
| String | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| String[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| String[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | byte[] | byte[] | each element converted | unchanged | yes | yes |
| String[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | char[] | char[] | each element converted | unchanged | yes | yes |
| String[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | short[] | short[] | each element converted | unchanged | yes | yes |
| String[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | int[] | int[] | each element converted | unchanged | yes | yes |
| String[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | long[] | long[] | each element converted | unchanged | yes | yes |
| String[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | float[] | float[] | each element converted | unchanged | yes | yes |
| String[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | double[] | double[] | each element converted | unchanged | yes | yes |
| String[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | String[] | String[] | unchanged | unchanged | no | no |
| String[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | struct[] | struct[] | each element converted | unchanged | yes | yes |
| String[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| String[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |
| struct | boolean | boolean | null, conflict | unchanged | yes | yes |
| struct | boolean[] | boolean[] | array of one element | unchanged | yes | yes |
| struct | byte | byte | null, conflict | unchanged | yes | yes |
| struct | byte[] | byte[] | array of one element | unchanged | yes | yes |
| struct | char | char | null, conflict | unchanged | yes | yes |
| struct | char[] | char[] | array of one element | unchanged | yes | yes |
| struct | short | short | null, conflict | unchanged | yes | yes |
| struct | short[] | short[] | array of one element | unchanged | yes | yes |
| struct | int | int | null, conflict | unchanged | yes | yes |
| struct | int[] | int[] | array of one element | unchanged | yes | yes |
| struct | long | long | null, conflict | unchanged | yes | yes |
| struct | long[] | long[] | array of one element | unchanged | yes | yes |
| struct | float | float | null, conflict | unchanged | yes | yes |
| struct | float[] | float[] | array of one element | unchanged | yes | yes |
| struct | double | double | null, conflict | unchanged | yes | yes |
| struct | double[] | double[] | array of one element | unchanged | yes | yes |
| struct | String | String | null, conflict | unchanged | yes | yes |
| struct | String[] | String[] | array of one element | unchanged | yes | yes |
| struct | struct | struct | unchanged | unchanged | no | no |
| struct | struct[] | struct[] | array of one element | unchanged | no | no |
| struct | other struct | other struct | null, conflict | unchanged | yes | yes |
| struct | other struct[] | other struct[] | array of one element | unchanged | yes | yes |
| struct[] | boolean | boolean | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | boolean[] | boolean[] | each element converted | unchanged | yes | yes |
| struct[] | byte | byte | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | byte[] | byte[] | each element converted | unchanged | yes | yes |
| struct[] | char | char | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | char[] | char[] | each element converted | unchanged | yes | yes |
| struct[] | short | short | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | short[] | short[] | each element converted | unchanged | yes | yes |
| struct[] | int | int | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | int[] | int[] | each element converted | unchanged | yes | yes |
| struct[] | long | long | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | long[] | long[] | each element converted | unchanged | yes | yes |
| struct[] | float | float | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | float[] | float[] | each element converted | unchanged | yes | yes |
| struct[] | double | double | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | double[] | double[] | each element converted | unchanged | yes | yes |
| struct[] | String | String | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | String[] | String[] | each element converted | unchanged | yes | yes |
| struct[] | struct | struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | struct[] | struct[] | unchanged | unchanged | no | no |
| struct[] | other struct | other struct | the element if there is exactly one, else conflict | unchanged | yes | yes |
| struct[] | other struct[] | other struct[] | each element converted | unchanged | yes | yes |

<!-- END GENERATED TRANSITIONS -->
