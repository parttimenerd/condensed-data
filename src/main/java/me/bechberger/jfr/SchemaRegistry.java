package me.bechberger.jfr;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import me.bechberger.JFRReader;
import me.bechberger.condensed.types.ArrayType;
import me.bechberger.condensed.types.CondensedType;
import me.bechberger.condensed.types.StructType;
import org.jetbrains.annotations.Nullable;

/**
 * The union of the layouts of all same-named struct types (event types and nested types such as
 * stack traces and threads) of a set of condensed segments, used to inflate segments with different
 * layouts into <em>one</em> JFR with one metadata entry per type name.
 *
 * <p>Layouts are {@linkplain #observe(StructType) observed} in segment order (oldest first). The
 * merged layout of a type name:
 *
 * <ul>
 *   <li>has every field that any segment has (fields in order of first appearance); events of a
 *       segment without a field get its null/zero value;
 *   <li>takes the annotations, label and the units of timespans/timestamps of the <em>newest</em>
 *       segment that has the type or field; the values of older segments are converted to them;
 *   <li>widens numeric field types ({@code byte < short < int < long}, {@code float < double},
 *       integral and floating point to {@code double});
 *   <li>for an incompatible change (for example {@code long} to {@code String}, a struct to a
 *       primitive, an array to a scalar) keeps the type of the newest segment; values of older
 *       segments are converted when that is lossless (numbers and booleans to {@code String},
 *       parseable {@code String}s to numbers), otherwise set to null and reported as a {@link
 *       Conflict}.
 * </ul>
 *
 * See {@code doc/schema-evolution.md}. Not thread safe.
 */
public final class SchemaRegistry {

    /** One field of a merged layout. */
    public record MergedField(
            String name,
            /** The field description of the newest segment having the field (JSON array) */
            String description,
            /** The condensed type of the field in the newest segment (for arrays the array type) */
            CondensedType<?, ?> type,
            /**
             * The JFR type of the field after merging: a builtin ({@code long}, {@code String},
             * ...) or the name of the nested struct type
             */
            String kind,
            boolean array,
            /** The element (or, for non-arrays, the field) type, null for builtins */
            @Nullable CondensedType<?, ?> structType) {

        public boolean isBuiltin() {
            return structType == null;
        }

        /** The kind of the field in the table of schema transitions */
        public SchemaTransitions.Kind transitionKind() {
            return SchemaTransitions.Kind.ofJfrType(kind, array);
        }
    }

    /** The merged layout of one type name. */
    public static final class Layout {
        private final String name;
        private String description;
        private StructType<?, ?> newest;
        private final Map<String, MergedField> fields = new LinkedHashMap<>();
        private final Set<String> typeChangedFields = new java.util.LinkedHashSet<>();
        private boolean frozen;

        private Layout(String name, StructType<?, ?> type) {
            this.name = name;
            this.description = type.getDescription();
            this.newest = type;
        }

        public String name() {
            return name;
        }

        /** The type description (label, description, annotations) of the newest segment */
        public String description() {
            return description;
        }

        /** The struct type of the newest segment having this type */
        public StructType<?, ?> newest() {
            return newest;
        }

        public java.util.Collection<MergedField> fields() {
            return Collections.unmodifiableCollection(fields.values());
        }

        public @Nullable MergedField field(String name) {
            return fields.get(name);
        }

        /** Fields whose type changed incompatibly between segments */
        public Set<String> incompatiblyChangedFields() {
            return Collections.unmodifiableSet(typeChangedFields);
        }
    }

    /**
     * A value that could not be converted to the merged type of its field and was set to null (or,
     * for primitives, zero).
     *
     * @param type the type name
     * @param field the field name
     * @param reason what could not be converted, for example {@code String -> long}
     * @param count number of values affected so far
     */
    public record Conflict(String type, String field, String reason, long count) {}

    private final SchemaMigrations migrations;
    private @Nullable java.time.Instant segmentStart;

    /** A registry with the {@linkplain SchemaMigrations#defaults() default migrations} */
    public SchemaRegistry() {
        this(SchemaMigrations.defaults());
    }

    /** A registry that applies the migrations while it merges layouts */
    public SchemaRegistry(SchemaMigrations migrations) {
        this.migrations = migrations;
    }

    public SchemaMigrations migrations() {
        return migrations;
    }

    /**
     * The segment that is read or scanned now (its start time), for migrations that apply to
     * segments before a point in time
     */
    public synchronized void setCurrentSegment(@Nullable java.time.Instant start) {
        this.segmentStart = start;
    }

    public synchronized @Nullable java.time.Instant currentSegmentStart() {
        return segmentStart;
    }

    /** The current name of a type (after the renames of the migrations) */
    public String canonicalType(String name) {
        return migrations.canonicalType(name);
    }

    private boolean frozen;
    private final Map<String, Layout> layouts = new LinkedHashMap<>();
    private final Map<String, long[]> conflictCounts = new LinkedHashMap<>();
    private final Map<String, String[]> conflictInfo = new LinkedHashMap<>();
    private final IdentityHashMap<StructType<?, ?>, Boolean> seen = new IdentityHashMap<>();

    private static final java.lang.System.Logger LOG =
            java.lang.System.getLogger(SchemaRegistry.class.getName());

    /** The merged layout of the type, null if no struct type of the name was observed. */
    public synchronized @Nullable Layout layout(String typeName) {
        return layouts.get(migrations.canonicalType(typeName));
    }

    /** The names of all types with a merged layout, in order of first appearance */
    public synchronized List<String> typeNames() {
        return new ArrayList<>(layouts.keySet());
    }

    /**
     * Merges the layout of the given struct type, and of every struct type nested in its fields,
     * into the registry (the type is the newest layout of its name).
     *
     * @return the merged layout
     */
    public synchronized Layout observe(StructType<?, ?> type) {
        String typeName = migrations.canonicalType(type.getName());
        if (seen.put(type, Boolean.TRUE) != null) {
            return layouts.get(typeName);
        }
        Layout layout = layouts.get(typeName);
        if (layout != null && (frozen || layout.frozen)) {
            return layout;
        }
        if (layout == null) {
            layout = new Layout(typeName, type);
            layouts.put(typeName, layout);
        } else {
            layout.description = type.getDescription();
            layout.newest = type;
        }
        for (var field : type.getFields()) {
            String fieldName = migrations.canonicalField(typeName, field.name());
            if (migrations.rule(SchemaMigrations.Action.DROP, typeName, fieldName, segmentStart)
                    != null) {
                continue; // dropped: no field, its values are discarded
            }
            MergedField incoming = toMergedField(field, fieldName);
            var convert =
                    migrations.rule(
                            SchemaMigrations.Action.CONVERT, typeName, fieldName, segmentStart);
            if (convert != null) {
                // the values come out of the converter as this kind
                var out = convert.outputKind();
                incoming =
                        new MergedField(
                                fieldName,
                                incoming.description(),
                                incoming.type(),
                                out.base().isStruct() ? incoming.kind() : out.base().label,
                                out.array(),
                                out.base().isStruct() ? incoming.structType() : null);
            }
            MergedField existing = layout.fields.get(fieldName);
            if (existing == null) {
                layout.fields.put(fieldName, incoming);
            } else {
                // the table of schema transitions decides: result kind and what happens to values
                var older = existing.transitionKind();
                var newer = incoming.transitionKind();
                if (older.base() == SchemaTransitions.Base.STRUCT
                        && newer.base() == SchemaTransitions.Base.STRUCT
                        && !existing.kind().equals(incoming.kind())) {
                    newer =
                            new SchemaTransitions.Kind(
                                    SchemaTransitions.Base.OTHER_STRUCT, newer.array());
                }
                var transition = SchemaTransitions.of(older, newer);
                if (!older.equals(newer)) {
                    layout.typeChangedFields.add(fieldName);
                }
                var result = transition.result();
                boolean struct = result.base().isStruct();
                // newest annotations and units, the kind of the table
                layout.fields.put(
                        fieldName,
                        new MergedField(
                                fieldName,
                                incoming.description(),
                                incoming.type(),
                                struct ? incoming.kind() : result.base().label,
                                result.array(),
                                struct ? incoming.structType() : null));
            }
            if (incoming.structType() instanceof StructType<?, ?> nested) {
                observe(nested);
            }
        }
        return layout;
    }

    /**
     * From now on {@link #observe} only adds types that are not yet known: the layouts are final
     * (all segments have been merged), reading a segment must not change them.
     */
    public synchronized SchemaRegistry freeze() {
        frozen = true;
        return this;
    }

    /**
     * The layout of the type name is final, a later {@link #observe} of the name does not change
     * it: the writer has created the JFR type from it.
     */
    public synchronized void freezeType(String typeName) {
        var layout = layouts.get(migrations.canonicalType(typeName));
        if (layout != null) {
            layout.frozen = true;
        }
    }

    /**
     * Reads the segments one after the other (each is closed before the next is opened, nothing is
     * retained but the layouts) and merges the layouts of all their types, oldest segment last in
     * the result. Pass the segments oldest first.
     *
     * @return a frozen registry
     */
    public static SchemaRegistry scanFiles(java.util.List<java.nio.file.Path> segments) {
        return scanFiles(segments, SchemaMigrations.defaults());
    }

    /**
     * As {@link #scanFiles(java.util.List)}, applying the migrations (renames, defaults,
     * conversions, ...)
     */
    public static SchemaRegistry scanFiles(
            java.util.List<java.nio.file.Path> segments, SchemaMigrations migrations) {
        var registry = new SchemaRegistry(migrations);
        for (var path : segments) {
            try (var in =
                    new me.bechberger.condensed.CondensedInputStream(
                            new java.io.BufferedInputStream(
                                    java.nio.file.Files.newInputStream(path), 65536))) {
                registry.scan(
                        new BasicJFRReader(
                                in,
                                BasicJFRReader.Options.DEFAULT.withSkipRecursiveCompletion(true)));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
        return registry.freeze();
    }

    /** Reads the reader to its end and merges the layouts of its types */
    public synchronized void scan(JFRReader reader) {
        var eventTypes = new IdentityHashMap<StructType<?, ?>, Boolean>();
        me.bechberger.condensed.ReadStruct event;
        boolean first = true;
        while ((event = reader.readNextEvent()) != null) {
            if (first) {
                // the start of the segment is known once the first event is read
                setCurrentSegment(reader.getSegmentStartTime());
                first = false;
            }
            if (eventTypes.put(event.getType(), Boolean.TRUE) == null) {
                observe(event.getType());
            }
        }
        reader.getInputStream()
                .getTypeCollection()
                .getTypes()
                .forEach(
                        t -> {
                            if (t instanceof StructType<?, ?> st && st.getName() != null) {
                                observe(st);
                            }
                        });
    }

    /** Merges all layouts of another registry (a newer one) into this one. */
    public synchronized void observeAll(SchemaRegistry newer) {
        for (var layout : newer.layouts.values()) {
            observe(layout.newest);
        }
    }

    /** The merged-field view of a field of a segment's struct type (current names) */
    MergedField mergedField(String typeName, StructType.Field<?, ?, ?> field) {
        return toMergedField(field, migrations.canonicalField(typeName, field.name()));
    }

    private MergedField toMergedField(StructType.Field<?, ?, ?> field, String name) {
        BasicJFRWriter.ParsedFieldDescription parsed;
        try {
            parsed = BasicJFRWriter.parseFieldDescription(field.description());
        } catch (RuntimeException e) {
            parsed = null;
        }
        boolean array = parsed != null ? parsed.isArray() : field.type() instanceof ArrayType;
        CondensedType<?, ?> inner =
                array && field.type() instanceof ArrayType<?, ?> arrayType
                        ? arrayType.getValueType()
                        : field.type();
        String builtin = parsed == null ? null : normalizeBuiltin(parsed.type());
        if (builtin != null) {
            return new MergedField(name, field.description(), field.type(), builtin, array, null);
        }
        return new MergedField(
                name,
                field.description(),
                field.type(),
                migrations.canonicalType(inner.getName()),
                array,
                inner);
    }

    /** The builtin JFR type name for a type name, null if it is not a builtin */
    static @Nullable String normalizeBuiltin(String name) {
        return switch (name) {
            case "boolean", "byte", "char", "short", "int", "long", "float", "double" -> name;
            case "String", "java.lang.String" -> "String";
            default -> null;
        };
    }

    /**
     * Records that a value of a field could not be converted to its merged type. Logs a warning the
     * first time for each field.
     */
    public synchronized void reportConflict(String type, String field, String reason) {
        String key = type + "." + field + ": " + reason;
        long[] count = conflictCounts.get(key);
        if (count == null) {
            conflictCounts.put(key, new long[] {1});
            conflictInfo.put(key, new String[] {type, field, reason});
            LOG.log(
                    java.lang.System.Logger.Level.WARNING,
                    "Schema conflict in {0}.{1}: values of older segments ({2}) cannot be"
                            + " converted to the newest field type and are set to null/zero;"
                            + " further occurrences are only counted",
                    type,
                    field,
                    reason);
        } else {
            count[0]++;
        }
    }

    /** The conflicts reported so far, with the number of values set to null for each */
    public synchronized List<Conflict> getConflicts() {
        List<Conflict> result = new ArrayList<>();
        conflictCounts.forEach(
                (key, count) -> {
                    var info = conflictInfo.get(key);
                    result.add(new Conflict(info[0], info[1], info[2], count[0]));
                });
        return result;
    }

    /** Total number of values set to null because of a conflict */
    public synchronized long getConflictCount() {
        long sum = 0;
        for (long[] c : conflictCounts.values()) {
            sum += c[0];
        }
        return sum;
    }
}
