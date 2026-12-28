package me.bechberger.jfr;

import static me.bechberger.condensed.Util.toNanoSeconds;
import static me.bechberger.jfr.TypeUtil.getTypedPrimitiveValue;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.JFRReader;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.ReadList;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.types.ArrayType;
import me.bechberger.condensed.types.CondensedType;
import me.bechberger.condensed.types.StringType;
import me.bechberger.condensed.types.StructType;
import me.bechberger.jfr.JFREventTypedValueCombiner.JFREventTypedValuedReconstitutor;
import org.jetbrains.annotations.Nullable;
import org.openjdk.jmc.flightrecorder.writer.RecordingImpl;
import org.openjdk.jmc.flightrecorder.writer.TypeImpl;
import org.openjdk.jmc.flightrecorder.writer.TypedFieldImpl;
import org.openjdk.jmc.flightrecorder.writer.TypedFieldValueImpl;
import org.openjdk.jmc.flightrecorder.writer.TypedValueImpl;
import org.openjdk.jmc.flightrecorder.writer.api.*;
import org.openjdk.jmc.flightrecorder.writer.api.Types.Builtin;
import org.openjdk.jmc.flightrecorder.writer.api.Types.JDK;
import org.openjdk.jmc.flightrecorder.writer.api.Types.Predefined;

@JMCDependent
public class WritingJFRReader {

    /**
     * Wraps an OutputStream to prevent {@code close()} from propagating. Used so that {@link
     * RecordingImpl#close()} flushes its data without closing the underlying output stream,
     * allowing subsequent recordings to write to the same stream.
     */
    private static class NonClosingOutputStream extends FilterOutputStream {
        NonClosingOutputStream(OutputStream out) {
            super(out);
        }

        @Override
        public void close() throws IOException {
            flush(); // flush but don't close the underlying stream
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }
    }

    private final JFRReader reader;
    private final OutputStream outputStream;
    private RecordingImpl recording;
    private final Map<CondensedType<?, ?>, Predefined> typeMap = new IdentityHashMap<>();
    private final Map<CondensedType<?, ?>, Type> realTypeMap = new IdentityHashMap<>();
    private final JFREventTypedValuedReconstitutor reconstitutor =
            new JFREventTypedValuedReconstitutor(this);
    private final Queue<TypedValue> eventsToEmit = new ArrayDeque<>();
    private final Map<String, Integer> combinedEventCount = new HashMap<>();
    private final FastChunkWriter fastChunkWriter = new FastChunkWriter();

    /**
     * Maps event type name → inflated JMC class ID. Populated lazily as event types are registered
     * via {@link #createType}. Used to remap {@code jdk.ActiveSetting.id} / {@code
     * jdk.RecordingSetting.id} from the original recording's class IDs (stored as String event type
     * names by {@link BasicJFRWriter}) back to the correct inflated class IDs.
     */
    private final Map<String, Long> inflatedEventTypeIdByName = new HashMap<>();

    /**
     * Buffered {@code jdk.ActiveSetting} / {@code jdk.RecordingSetting} events that could not be
     * resolved yet (referenced event type not yet registered). Flushed at close time when all types
     * are guaranteed to be registered.
     */
    private final List<ReadStruct> deferredActiveSettingEvents = new ArrayList<>();

    /**
     * Cache for sub-struct TypedValue conversions. The condensed format's universe cache returns
     * the same ReadStruct instance for identical cached values (threads, stack traces, etc.), so
     * identity-based lookup avoids redundant conversions and allows the JMC writer to reuse
     * constant pool entries.
     */
    private final IdentityHashMap<ReadStruct, TypedValue> subStructCache = new IdentityHashMap<>();

    private int eventCount = 0;

    /** Rotate JMC recording chunks every N events to bound per-chunk memory */
    private static final int CHUNK_ROTATION_INTERVAL = 10_000_000;

    /** Add default values for removed fields that are not handled by the Java JFR API */
    @SuppressWarnings("unused") // stored for future use
    private final boolean shouldAddDefaultValuesIfNecessary;

    @SuppressWarnings("unused") // stored for future use
    private boolean addAllRemovedFields = false;

    public WritingJFRReader(
            JFRReader reader,
            OutputStream outputStream,
            boolean shouldAddDefaultValuesIfNecessary) {
        requirePatchedJmcWriter(RecordingImpl.class);
        this.reader = reader;
        this.outputStream = outputStream;
        this.shouldAddDefaultValuesIfNecessary = shouldAddDefaultValuesIfNecessary;
    }

    /**
     * condensed-data ships patched copies of some {@code org.openjdk.jmc.flightrecorder.writer}
     * classes. If the stock {@code flightrecorder.writer} jar comes first on the class path, its
     * classes shadow them and inflating fails midway with a {@link NoSuchMethodError}; fail early
     * with an explanation instead.
     */
    static void requirePatchedJmcWriter(Class<?> recordingImpl) {
        try {
            recordingImpl.getMethod("setGmtOffset", long.class, String.class);
        } catch (NoSuchMethodException e) {
            var source = recordingImpl.getProtectionDomain().getCodeSource();
            throw new IllegalStateException(
                    "the stock JMC flight recorder writer ("
                            + (source == null ? "unknown jar" : source.getLocation())
                            + ") shadows condensed-data's patched "
                            + recordingImpl.getName()
                            + ": put condensed-data before org.openjdk.jmc:flightrecorder.writer"
                            + " on the class path");
        }
    }

    public WritingJFRReader(JFRReader reader, OutputStream outputStream) {
        this(reader, outputStream, false);
    }

    public WritingJFRReader(BasicJFRReader reader) {
        this(reader, new ByteArrayOutputStream());
    }

    public void setAddAllRemovedFields(boolean addAllRemovedFields) {
        this.addAllRemovedFields = addAllRemovedFields;
    }

    public JFREventTypedValuedReconstitutor getReconstitutor() {
        return reconstitutor;
    }

    void initRecording() {
        initRecording(null);
    }

    /**
     * Initialises the output recording, deriving the chunk-header start time from the CJFR
     * universe.
     *
     * <p>The universe start time can still be unresolved ({@code -1}) when the very first event is
     * read, which previously made the code silently fall back to a start of 1 ns — producing a JFR
     * header dated 1970-01-01 (observed in a real condense→inflate run). When a {@code
     * firstEventStart} is available we use it as the fallback instead of the meaningless 1 ns, so
     * the header reflects reality rather than the epoch.
     */
    void initRecording(@Nullable Instant firstEventStart) {
        long startTimeNanos =
                reader.getStartTime().getEpochSecond() * 1_000_000_000L
                        + reader.getStartTime().getNano();
        if (startTimeNanos <= 0 && firstEventStart != null) {
            long fromEvent =
                    firstEventStart.getEpochSecond() * 1_000_000_000L + firstEventStart.getNano();
            if (fromEvent > 0) {
                startTimeNanos = fromEvent;
            }
        }
        long durationNanos = Math.max(1, reader.getDuration().toNanos());
        // Use epoch-based startTicks so JFR reader computes:
        //   wall_time = startNanos + (eventTick - startTicks) = eventTick
        // For uninitialized universe (no events read yet), fall back to safe defaults
        if (startTimeNanos <= 0) {
            System.err.println(
                    "WARNING: recording start time could not be resolved; the inflated JFR chunk"
                        + " header will be dated near 1970-01-01. This indicates the CJFR universe"
                        + " start time and the first event's startTime were both unavailable.");
        }
        this.headerStartNanos = startTimeNanos;
        long startTicks = startTimeNanos > 0 ? startTimeNanos : 1;
        long startTimestamp = startTimeNanos > 0 ? startTimeNanos : 1;
        this.recording =
                (RecordingImpl)
                        Recordings.newRecording(
                                new NonClosingOutputStream(outputStream),
                                r -> {
                                    r.withStartTicks(startTicks);
                                    r.withTimestamp(startTimestamp);
                                    r.withDuration(durationNanos);
                                });
        // Re-inject the source recording's timezone (captured at condense) so the inflated chunk's
        // metadata region carries the original gmtOffset and jfr print renders local time, not UTC.
        long gmtOffsetMillis = reader.getGmtOffsetMillis();
        if (gmtOffsetMillis != Universe.GMT_OFFSET_UNSET) {
            this.recording.setGmtOffset(gmtOffsetMillis, null);
        }
    }

    public @Nullable TypedValue readNextJFREvent() {
        // iterative: any number of deferred or empty combined events keeps the stack flat
        while (true) {
            if (!eventsToEmit.isEmpty()) {
                var event = eventsToEmit.poll();
                fastWriteEvent(event);
                maybeRotateChunk();
                return event;
            }
            var event = reader.readNextEvent();
            if (event == null) {
                return null;
            }
            if (recording == null) {
                Instant firstEventStart = null;
                try {
                    firstEventStart = event.getInstant("startTime");
                } catch (RuntimeException ignored) {
                    // event without a resolvable startTime; fall back to universe-derived value
                }
                initRecording(firstEventStart);
            }
            noteSegment();
            // Workaround for JMC Bug 2 (JMC_FIX.md): jdk.ActiveSetting.id carries a String event
            // type name (remapped at condense time). The referenced event type may not be
            // registered yet at this point in the stream — defer these events until close() when
            // all types are guaranteed to be registered.
            trackEventEnd(event);
            if (BasicJFRWriter.EVENTS_WITH_TYPE_ID_FIELD.contains(event.getType().getName())) {
                deferredActiveSettingEvents.add(event);
                continue;
            }
            if (reconstitutor.isCombinedEvent(event)) {
                combinedEventCount.put(
                        event.getType().getName(),
                        combinedEventCount.getOrDefault(event.getType().getName(), 0) + 1);
                eventsToEmit.addAll(
                        reconstitutor.reconstitute(this.reader.getInputStream(), event));
                continue; // comes in handy when the combined events are empty
            }
            var evt = toTypedValue(event, true, ROOT_PATH);
            fastWriteEvent(evt);
            maybeRotateChunk();
            return evt;
        }
    }

    private @Nullable CondensedInputStream currentSegment;

    /**
     * A new input segment (a combined reader moved on): drops what is cached per segment, so
     * nothing of a finished segment stays reachable but the JFR types and the schema registry.
     */
    private void noteSegment() {
        var stream = reader.getInputStream();
        if (stream != currentSegment) {
            currentSegment = stream;
            getSchemaRegistry().setCurrentSegment(reader.getSegmentStartTime());
            typeMap.clear();
            realTypeMap.clear();
            conversionsCache.clear();
            subStructCache.clear();
        }
    }

    private void fastWriteEvent(TypedValue event) {
        fastChunkWriter.writeEvent(recording, (TypedValueImpl) event);
    }

    private void maybeRotateChunk() {
        if (++eventCount % CHUNK_ROTATION_INTERVAL == 0) {
            // Rotate the JMC recording's internal chunk buffer to bound memory.
            // This flushes the current chunk's serialized event data to the output queue
            // while keeping the same Recording instance with all its types and constant pools.
            // The sub-struct cache is cleared to further reduce memory, but type maps are
            // preserved since the Recording's types remain valid.
            recording.rotateChunk();
            subStructCache.clear();
        }
    }

    public Map<String, Integer> getCombinedEventCount() {
        return Collections.unmodifiableMap(combinedEventCount);
    }

    public CondensedType<?, ?> getCondensedType(String name) {
        return Objects.requireNonNull(
                reader.getInputStream().getTypeCollection().getTypeOrNull(name));
    }

    /** Turn a read struct with a known event type into a typed value */
    public TypedValue fromReadStruct(ReadStruct struct) {
        return toTypedValue(struct, true, ROOT_PATH);
    }

    public List<TypedValue> readAllJFREvents() {
        List<TypedValue> events = new ArrayList<>();
        TypedValue evt;
        while ((evt = readNextJFREvent()) != null) {
            events.add(evt);
        }
        return events;
    }

    private Predefined getPredefType(CondensedType<?, ?> type, boolean isEvent) {
        var existing = typeMap.get(type);
        if (existing != null) {
            return existing;
        }
        Predefined predef = type::getName;
        typeMap.put(type, predef);
        if (type instanceof StructType<?, ?> structType) {
            // one JFR type per name: the layout is the union of the layouts of all segments (see
            // SchemaRegistry); a type created before this layout was known keeps its fields
            getSchemaRegistry().observe(structType);
        }
        Type realType = createType(type, isEvent);
        realTypeMap.put(type, realType);
        if (type instanceof StructType<?, ?>) {
            getSchemaRegistry().freezeType(type.getName());
        }
        if (isEvent) {
            inflatedEventTypeIdByName.put(jfrTypeName(type), realType.getId());
        }
        return predef;
    }

    private @Nullable SchemaRegistry schemaRegistry;

    /** The name of the JFR type of a condensed type: its current name (after migrations) */
    private String jfrTypeName(CondensedType<?, ?> type) {
        return type instanceof StructType<?, ?>
                ? getSchemaRegistry().canonicalType(type.getName())
                : type.getName();
    }

    /**
     * The union of the layouts of the types of all segments: the one the reader provides (see
     * {@link JFRReader#getSchemaRegistry()}), else one built from the types as they are met.
     */
    public SchemaRegistry getSchemaRegistry() {
        if (schemaRegistry == null) {
            schemaRegistry = reader.getSchemaRegistry();
            if (schemaRegistry == null) {
                schemaRegistry = new SchemaRegistry();
            }
        }
        return schemaRegistry;
    }

    /**
     * Use this union of the layouts instead of asking the reader, for readers that chain segments
     * themselves (see {@link SchemaRegistry#scanFiles}). Call before the first event is read.
     */
    public void setSchemaRegistry(SchemaRegistry registry) {
        if (recording != null) {
            throw new IllegalStateException("events have been read already");
        }
        this.schemaRegistry = registry;
    }

    /** Values that could not be converted to the merged type of their field (set to null/zero) */
    public List<SchemaRegistry.Conflict> getSchemaConflicts() {
        return getSchemaRegistry().getConflicts();
    }

    /** Number of values that could not be converted to the merged type of their field */
    public long getSchemaConflictCount() {
        return getSchemaRegistry().getConflictCount();
    }

    /**
     * How the value of one field of the merged layout is made from a segment's struct: from which
     * field (current name or an old name), the converter of a migration, the table conversion into
     * the merged kind, the default and whether a missing field is a conflict
     */
    private record FieldConversion(
            @Nullable String source,
            SchemaTransitions.Kind from,
            SchemaTransitions.Kind to,
            boolean needed,
            java.util.function.@Nullable UnaryOperator<Object> converter,
            @Nullable String defaultText,
            boolean required) {}

    /**
     * Per struct type of the current segment: how the values of each field of the merged layout are
     * made (see {@link SchemaTransitions} and {@link SchemaMigrations}); fields of the segment that
     * the JFR type does not have (no schema pre-scan) are reported once
     */
    private final Map<StructType<?, ?>, Map<String, FieldConversion>> conversionsCache =
            new IdentityHashMap<>();

    private Map<String, FieldConversion> getConversions(
            StructType<?, ?> structType, TypeImpl jmcType) {
        var cached = conversionsCache.get(structType);
        if (cached != null) {
            return cached;
        }
        Map<String, FieldConversion> conversions = new HashMap<>();
        var registry = getSchemaRegistry();
        var migrations = registry.migrations();
        String typeName = registry.canonicalType(structType.getName());
        var layout = registry.layout(typeName);
        var segmentStart = registry.currentSegmentStart();
        if (layout != null && !STACK_FRAME_TYPE.equals(structType.getName())) {
            for (var field : structType.getFields()) {
                String current = migrations.canonicalField(typeName, field.name());
                if (jmcType.getField(current) == null
                        && migrations.rule(
                                        SchemaMigrations.Action.DROP,
                                        typeName,
                                        current,
                                        segmentStart)
                                == null) {
                    registry.reportConflict(
                            typeName,
                            current,
                            "field not in the first layout and no schema pre-scan");
                }
            }
            for (var merged : layout.fields()) {
                String name = merged.name();
                // the field of the segment: the current name, or an old name of the field
                String source = structType.hasField(name) ? name : null;
                if (source == null) {
                    for (String alias : migrations.aliases(typeName, name)) {
                        if (structType.hasField(alias)) {
                            source = alias;
                            break;
                        }
                    }
                }
                var convert =
                        migrations.rule(
                                SchemaMigrations.Action.CONVERT, typeName, name, segmentStart);
                var defaultRule =
                        migrations.rule(
                                SchemaMigrations.Action.DEFAULT, typeName, name, segmentStart);
                var requiredRule =
                        migrations.rule(
                                SchemaMigrations.Action.REQUIRED, typeName, name, segmentStart);
                SchemaTransitions.Kind from = merged.transitionKind();
                if (source != null) {
                    var own = registry.mergedField(typeName, structType.getField(source));
                    from = convert != null ? convert.outputKind() : own.transitionKind();
                }
                var to = merged.transitionKind();
                if (source != null
                        && from.base() == SchemaTransitions.Base.STRUCT
                        && to.base() == SchemaTransitions.Base.STRUCT
                        && !registry.mergedField(typeName, structType.getField(source))
                                .kind()
                                .equals(merged.kind())) {
                    to =
                            new SchemaTransitions.Kind(
                                    SchemaTransitions.Base.OTHER_STRUCT, to.array());
                }
                var conversion = SchemaTransitions.conversion(from, to);
                java.util.function.UnaryOperator<Object> converter =
                        convert == null ? null : SchemaMigrations.converter(convert.argument());
                conversions.put(
                        name,
                        new FieldConversion(
                                source,
                                from,
                                to,
                                conversion != SchemaTransitions.Conversion.IDENTITY,
                                converter,
                                defaultRule == null ? null : defaultRule.argument(),
                                requiredRule != null));
            }
        }
        conversionsCache.put(structType, conversions);
        return conversions;
    }

    private Type getRealType(CondensedType<?, ?> type, boolean isEvent) {
        return Objects.requireNonNull(realTypeMap.get(type));
    }

    private @Nullable Predefined getPredefinedTypeOfBuiltin(String name) {
        return switch (name) {
            case "boolean" -> Builtin.BOOLEAN;
            case "byte" -> Builtin.BYTE;
            case "char" -> Builtin.CHAR;
            case "short" -> Builtin.SHORT;
            case "int" -> Builtin.INT;
            case "long" -> Builtin.LONG;
            case "float" -> Builtin.FLOAT;
            case "double" -> Builtin.DOUBLE;
            case "String", "java.lang.String" -> Builtin.STRING;
            default -> null;
        };
    }

    private @Nullable Predefined getPredefinedJDKAnnotation(String name) {
        var predef = getPredefinedJDKType(name);
        if (predef != null && predef.toString().startsWith("ANNOTATION")) {
            return predef;
        }
        return null;
    }

    private @Nullable Predefined getPredefinedJDKType(String name) {
        return JDK_TYPE_CACHE.get(name);
    }

    private final Map<String, Type> customAnnotationTypes = new HashMap<>();

    /** Cache parsed field descriptions to avoid re-parsing JSON per event */
    private final Map<String, BasicJFRWriter.ParsedFieldDescription> parsedFieldDescriptionCache =
            new HashMap<>();

    /** Cache JDK type lookups to avoid linear scan of JDK.values() */
    private static final Map<String, Predefined> JDK_TYPE_CACHE;

    static {
        JDK_TYPE_CACHE = new HashMap<>();
        for (var jdk : JDK.values()) {
            JDK_TYPE_CACHE.put(jdk.getTypeName(), jdk);
        }
    }

    /** Pre-computed field processing info to avoid repeated lookups per event */
    private enum FieldCategory {
        NORMAL,
        TIMESTAMP,
        TIMESPAN
    }

    /** Pre-computed unit divisor for timestamp/timespan conversion (avoids stream per event) */
    private enum UnitDivisor {
        NANOS(1),
        MICROS(1_000),
        MILLIS(1_000_000),
        SECONDS(1_000_000_000);
        final long divisor;

        UnitDivisor(long divisor) {
            this.divisor = divisor;
        }
    }

    private record FieldPlanEntry(
            FieldCategory category, UnitDivisor unitDivisor, boolean isTimespanArray) {}

    /**
     * Per type name: the timestamp/timespan plan of its fields, from the merged layout, so the
     * units are the ones of the newest segment
     */
    private final Map<String, Map<String, FieldPlanEntry>> fieldPlanCache = new HashMap<>();

    /** Pre-computed JMC field info per type to bypass TypedValueBuilderImpl */
    private final IdentityHashMap<Type, List<TypedFieldImpl>> jmcFieldsCache =
            new IdentityHashMap<>();

    /** Cached null TypedFieldValueImpl per field (avoids re-allocation per event) */
    private final IdentityHashMap<TypedFieldImpl, TypedFieldValueImpl> nullFieldValueCache =
            new IdentityHashMap<>();

    private TypedFieldValueImpl getNullFieldValue(TypedFieldImpl field) {
        return nullFieldValueCache.computeIfAbsent(
                field, f -> new TypedFieldValueImpl(f, (TypedValueImpl) nullValue(f)));
    }

    /**
     * The value written for a missing field value. The JFR writer writes nothing at all for a null
     * primitive (non-String builtin) value, which shifts every following field and corrupts the
     * event, so primitives get their zero value, as in Java.
     */
    private static TypedValue nullValue(TypedFieldImpl field) {
        var type = field.getType();
        if (field.isArray()) {
            return type.nullValue();
        }
        return type.isBuiltin() ? defaultValue(type) : nullStructValue(type, 0);
    }

    /** The value of an array element that could not be converted */
    private static TypedValue nullElementValue(TypedFieldImpl field) {
        var type = field.getType();
        return type.isBuiltin() ? defaultValue(type) : nullStructValue(type, 0);
    }

    /**
     * The null of a struct type. A struct that is written inline (not in the constant pool) has no
     * null: it is the struct of its fields' defaults.
     */
    private static TypedValue nullStructValue(TypeImpl type, int depth) {
        if (type.hasConstantPool() || depth > 4) {
            return type.nullValue();
        }
        Map<String, TypedFieldValueImpl> values = new HashMap<>();
        for (TypedFieldImpl f : type.getFields()) {
            TypedValueImpl value;
            if (f.isArray()) {
                values.put(f.getName(), new TypedFieldValueImpl(f, EMPTY_TYPED_VALUE_ARRAY));
                continue;
            }
            var t = f.getType();
            value =
                    (TypedValueImpl)
                            (t.isBuiltin() ? defaultValue(t) : nullStructValue(t, depth + 1));
            values.put(f.getName(), new TypedFieldValueImpl(f, value));
        }
        return type.asValue(values);
    }

    private static TypedValue defaultValue(TypeImpl type) {
        return switch (type.getTypeName()) {
            case "boolean" -> type.asValue(false);
            case "byte" -> type.asValue((byte) 0);
            case "char" -> type.asValue((char) 0);
            case "short" -> type.asValue((short) 0);
            case "int" -> type.asValue(0);
            case "long" -> type.asValue(0L);
            case "float" -> type.asValue(0f);
            case "double" -> type.asValue(0d);
            default -> type.nullValue();
        };
    }

    /** A value that cannot be converted to the merged field type is set to null/zero */
    private void reportConflict(StructType<?, ?> structType, String fieldName, Object value) {
        String from =
                value instanceof ReadStruct struct
                        ? struct.getType().getName()
                        : value instanceof ReadList<?> ? "array" : value.getClass().getSimpleName();
        var jmcType = realTypeMap.get(structType);
        String to = "?";
        if (jmcType instanceof TypeImpl impl) {
            var f = impl.getField(fieldName);
            if (f != null) {
                to = f.getType().getTypeName() + (f.isArray() ? "[]" : "");
            }
        }
        getSchemaRegistry().reportConflict(structType.getName(), fieldName, from + " -> " + to);
    }

    private List<TypedFieldImpl> getJmcFields(Type type) {
        return jmcFieldsCache.computeIfAbsent(type, t -> ((TypeImpl) t).getFields());
    }

    private static UnitDivisor computeTimespanUnit(BasicJFRWriter.ParsedFieldDescription parsed) {
        String unit = "NANOSECONDS";
        for (var a : parsed.annotations()) {
            if (a.type().equals("jdk.jfr.Timespan")) {
                unit = a.values().isEmpty() ? "NANOSECONDS" : (String) a.values().get(0);
                break;
            }
        }
        return switch (unit) {
            case "MICROSECONDS" -> UnitDivisor.MICROS;
            case "MILLISECONDS" -> UnitDivisor.MILLIS;
            case "SECONDS" -> UnitDivisor.SECONDS;
            default -> UnitDivisor.NANOS; // NANOSECONDS, TICKS
        };
    }

    private static UnitDivisor computeTimestampUnit(BasicJFRWriter.ParsedFieldDescription parsed) {
        for (var a : parsed.annotations()) {
            if (a.type().equals("jdk.jfr.Timestamp")) {
                String unit = a.values().isEmpty() ? "TICKS" : (String) a.values().get(0);
                if ("MILLISECONDS_SINCE_EPOCH".equals(unit)) {
                    return UnitDivisor.MILLIS;
                }
                break;
            }
        }
        return UnitDivisor.NANOS;
    }

    private FieldPlanEntry getFieldPlan(StructType<?, ?> structType, String fieldName) {
        Map<String, FieldPlanEntry> plan = fieldPlanCache.get(jfrTypeName(structType));
        if (plan == null) {
            plan = new HashMap<>();
            var layout = getSchemaRegistry().layout(structType.getName());
            if (layout != null) {
                for (var f : layout.fields()) {
                    String typeName = f.type().getName();
                    FieldCategory cat;
                    UnitDivisor unit = UnitDivisor.NANOS;
                    boolean isTimespanArr = false;
                    if (typeName.equals("timestamp")) {
                        cat = FieldCategory.TIMESTAMP;
                        unit = computeTimestampUnit(getCachedParsedDescription(f.description()));
                    } else if (typeName.equals("timespan")) {
                        cat = FieldCategory.TIMESPAN;
                        unit = computeTimespanUnit(getCachedParsedDescription(f.description()));
                        isTimespanArr = f.type() instanceof ArrayType;
                    } else {
                        cat = FieldCategory.NORMAL;
                    }
                    plan.put(f.name(), new FieldPlanEntry(cat, unit, isTimespanArr));
                }
            }
            fieldPlanCache.put(jfrTypeName(structType), plan);
        }
        return plan.get(fieldName);
    }

    /**
     * Get or create a custom annotation type. We can't use the predefined JDK annotation types
     * because they are not initialized in the recording (to avoid conflicts with custom types from
     * CJFR).
     */
    private Type getOrCreateAnnotationType(String name, boolean hasValue) {
        // Content-type annotations (@DataAmount, @MemoryAddress, @Percentage, @Frequency,
        // @Timespan, @Timestamp, ...) must themselves carry the @ContentType meta-annotation,
        // otherwise `jfr print` will not apply unit/format rendering and shows raw numbers (bytes,
        // decimal addresses, fractions). The predefined JDK annotation types are not initialized in
        // the recording, so register jdk.jfr.ContentType as a custom type and reference it.
        // Resolve it before the computeIfAbsent below to avoid reentrant HashMap mutation.
        Type contentType = null;
        if (!name.equals("jdk.jfr.ContentType")
                && BasicJFRWriter.Annotations.isContentTypeAnnotation(name)) {
            contentType = getOrCreateAnnotationType("jdk.jfr.ContentType", false);
        }
        Type resolvedContentType = contentType;
        return customAnnotationTypes.computeIfAbsent(
                name,
                n ->
                        recording.registerAnnotationType(
                                n,
                                builder -> {
                                    if (resolvedContentType != null) {
                                        builder.addAnnotation(resolvedContentType);
                                    }
                                    if (hasValue) {
                                        builder.addField("value", Builtin.STRING);
                                    }
                                }));
    }

    private Type getOrCreateArrayAnnotationType(String name) {
        // Use a distinct cache key so scalar and array registrations don't collide.
        // The actual registered type name is still the bare annotation name.
        return customAnnotationTypes.computeIfAbsent(
                name + " array",
                n ->
                        recording.registerAnnotationType(
                                name,
                                builder ->
                                        builder.addField(
                                                "value", Builtin.STRING, fb -> fb.asArray())));
    }

    /**
     * Convert a Duration to the unit specified by the @Timespan annotation in the field
     * description. The condensed format always stores durations in nanoseconds, but the JFR file
     * may expect a different unit (MILLISECONDS, MICROSECONDS, SECONDS).
     */
    private BasicJFRWriter.ParsedFieldDescription getCachedParsedDescription(
            String fieldDescription) {
        return parsedFieldDescriptionCache.computeIfAbsent(
                fieldDescription, BasicJFRWriter::parseFieldDescription);
    }

    static long convertTimespanToUnit(Duration duration, String fieldDescription) {
        return convertTimespanToUnit(
                duration, BasicJFRWriter.parseFieldDescription(fieldDescription));
    }

    private static long convertTimespanToUnit(
            Duration duration, BasicJFRWriter.ParsedFieldDescription parsed) {
        if (isUnsetTimespanSentinel(duration)) {
            return Long.MIN_VALUE;
        }
        if (isForeverTimespanSentinel(duration)) {
            return Long.MAX_VALUE;
        }
        return duration.toNanos() / computeTimespanUnit(parsed).divisor;
    }

    /** Fast path: pre-computed unit divisor, no stream/filter allocation */
    private static long convertTimespanToUnit(Duration duration, UnitDivisor unit) {
        if (isUnsetTimespanSentinel(duration)) {
            return Long.MIN_VALUE;
        }
        if (isForeverTimespanSentinel(duration)) {
            return Long.MAX_VALUE;
        }
        return duration.toNanos() / unit.divisor;
    }

    /**
     * JFR uses {@code Long.MIN_VALUE} as the "unset" sentinel for {@code @Timespan} longs (e.g.
     * {@code GCConfiguration.pauseTarget = N/A}). {@link JFRReduction#TIMESPAN_REDUCTION} stores it
     * as {@code Long.MIN_VALUE} nanos, but the condensed varint's per-field multiplier quantizes it
     * on the way out, so the reconstructed duration is no longer bit-exactly {@code Long.MIN_VALUE}
     * nanos. Real timespans are clamped to +/-365 days ({@link
     * me.bechberger.util.TimeUtil#MAX_DURATION_SECONDS}), which is ~3.15e16 ns, whereas the
     * quantized sentinel is ~-9.2e18 ns — two orders of magnitude more negative — so a threshold at
     * twice the clamp bound cleanly separates the sentinel from any legitimate value.
     */
    private static boolean isUnsetTimespanSentinel(Duration duration) {
        // seconds guard first to avoid Duration.toNanos() overflow on the huge sentinel duration.
        return duration.getSeconds() < -2L * me.bechberger.util.TimeUtil.MAX_DURATION_SECONDS;
    }

    /**
     * JFR uses {@code Long.MAX_VALUE} as the "Forever" sentinel for {@code @Timespan} longs (e.g.
     * {@code ActiveRecording.maxAge}/{@code recordingDuration} = Forever). It is carried through
     * reduction as {@code Duration.ofNanos(Long.MAX_VALUE)} ({@code getSeconds() ~= 9.2e9}); the
     * per-field varint multiplier quantizes it in lossy presets, so match by threshold rather than
     * exact value. Real timespans are clamped to +/-365 days ({@code MAX_DURATION_SECONDS}, ~3.15e7
     * s), so a threshold at twice the clamp bound cleanly separates the sentinel.
     */
    private static boolean isForeverTimespanSentinel(Duration duration) {
        return duration.getSeconds() > 2L * me.bechberger.util.TimeUtil.MAX_DURATION_SECONDS;
    }

    /**
     * Convert an Instant to the unit specified by the @Timestamp annotation in the field
     * description. The condensed format always stores timestamps as epoch nanoseconds, but the JFR
     * file may expect epoch milliseconds for @Timestamp("MILLISECONDS_SINCE_EPOCH") fields.
     */
    static long convertTimestampToUnit(Instant instant, String fieldDescription) {
        return convertTimestampToUnit(
                instant, BasicJFRWriter.parseFieldDescription(fieldDescription));
    }

    /**
     * JFR uses {@code Long.MIN_VALUE} as the "unset" sentinel for {@code @Timestamp} longs (e.g.
     * {@code ThreadPark.until = N/A} when a thread parks with no deadline). JMC's {@code
     * getInstant} maps that raw sentinel to {@link Instant#MIN}; {@link
     * JFRReduction#TIMESTAMP_REDUCTION} carries {@code Instant.MIN} through as {@code
     * Long.MIN_VALUE} (bit-exact, since the timestamp varint uses multiplier 1). Detect that exact
     * instant here so the reconstructed field is written back as {@code Long.MIN_VALUE} rather than
     * a huge bogus epoch value.
     */
    private static boolean isUnsetTimestampSentinel(Instant instant) {
        return instant.equals(Instant.MIN);
    }

    private static long convertTimestampToUnit(
            Instant instant, BasicJFRWriter.ParsedFieldDescription parsed) {
        if (isUnsetTimestampSentinel(instant)) {
            return Long.MIN_VALUE;
        }
        return toNanoSeconds(instant) / computeTimestampUnit(parsed).divisor;
    }

    /** Fast path: pre-computed unit divisor, no stream/filter allocation */
    private static long convertTimestampToUnit(Instant instant, UnitDivisor unit) {
        if (isUnsetTimestampSentinel(instant)) {
            return Long.MIN_VALUE;
        }
        return toNanoSeconds(instant) / unit.divisor;
    }

    private boolean putJFRTypeIntoConstantPool(CondensedType<?, ?> type) {
        // the JDK writes some struct types inline (e.g. jdk.types.MetaspaceSizes); JMC only exposes
        // inline structs as attributes like metaspace:used
        return (type instanceof StructType<?, ?> structType
                        && !type.getName().contains("StackFrame")
                        && !BasicJFRWriter.isInlineStructDescription(structType.getDescription()))
                || type instanceof StringType;
    }

    /**
     * JMC's StackFrame2Reader hardcodes a 4-field read order (method, lineNumber, bytecodeIndex,
     * type). When cjfr removes fields via removeBCIAndLineNumberFromStackFrames or
     * removeTypeInformationFromStackFrames the inflated schema has fewer fields, causing JMC's
     * reader to desync and crash. Workaround: always emit all 4 fields in canonical order; missing
     * ones get zero/null defaults from getNullFieldValue() in toTypedValue().
     *
     * <p>See JMC_FIX.md Bug 1.
     */
    private static final String STACK_FRAME_TYPE = "jdk.types.StackFrame";

    /**
     * Canonical StackFrame field order required by JMC StackFrame2Reader. Fields not present in the
     * CJFR schema are padded with their builtin type default; null paddingType means the field is a
     * struct and must be present in the CJFR schema.
     */
    private record StackFrameField(String name, @Nullable Builtin paddingType) {}

    private static final List<StackFrameField> STACK_FRAME_FIELD_ORDER =
            List.of(
                    new StackFrameField("method", null), // struct field — always present in CJFR
                    new StackFrameField("lineNumber", Builtin.INT),
                    new StackFrameField("bytecodeIndex", Builtin.INT),
                    new StackFrameField("type", Builtin.STRING));

    private void addStackFrameFields(TypeStructureBuilder builder, SchemaRegistry.Layout layout) {
        for (var sfField : STACK_FRAME_FIELD_ORDER) {
            String fieldName = sfField.name();
            Builtin paddingType = sfField.paddingType();
            var field = layout.field(fieldName);
            if (field != null) {
                // Field present in CJFR — emit using normal CJFR metadata
                var parsed = getCachedParsedDescription(field.description());
                Consumer<TypedFieldBuilder> fieldBuilderConsumer =
                        (TypedFieldBuilder b) -> {
                            for (var ann : parsed.annotations()) {
                                boolean hasValue = !ann.values().isEmpty();
                                Type annotationType =
                                        getOrCreateAnnotationType(ann.type(), hasValue);
                                if (hasValue) {
                                    b.addAnnotation(annotationType, ann.values().get(0).toString());
                                } else {
                                    b.addAnnotation(annotationType);
                                }
                            }
                        };
                var builtin = getPredefinedTypeOfBuiltin(field.kind());
                if (builtin != null) {
                    builder.addField(fieldName, builtin, fieldBuilderConsumer);
                } else {
                    var jdk = getPredefinedJDKType(fieldName);
                    var innerType = field.structType();
                    if (jdk != null) {
                        builder.addField(fieldName, jdk, fieldBuilderConsumer);
                    } else if (realTypeMap.containsKey(innerType)) {
                        builder.addField(
                                fieldName, getRealType(innerType, false), fieldBuilderConsumer);
                    } else {
                        builder.addField(
                                fieldName, getPredefType(innerType, false), fieldBuilderConsumer);
                    }
                }
            } else {
                // Field absent in CJFR — pad with builtin default (value will be null/0)
                builder.addField(fieldName, paddingType);
            }
        }
    }

    /**
     * Re-attach the event type's own {@code @Label} and {@code @Description} from the condensed
     * type description (a {@code ["label","description"]} JSON array written by {@link
     * BasicJFRWriter#getEventDescription}). jfr's {@code eventType.label} accessor and the
     * metadata's type label rely on these; without them the inflated type renders "N/A".
     */
    private void addEventTypeAnnotations(TypeStructureBuilder builder, String description) {
        if (description == null || description.isEmpty()) {
            return;
        }
        BasicJFRWriter.ParsedEventDescription parsed;
        try {
            parsed = BasicJFRWriter.parseEventDescription(description);
        } catch (RuntimeException e) {
            return; // not the ["label","description",...] shape (e.g. struct types) — skip
        }
        if (parsed.label() != null && !parsed.label().isEmpty()) {
            builder.addAnnotation(getOrCreateAnnotationType("jdk.jfr.Label", true), parsed.label());
        }
        if (parsed.description() != null && !parsed.description().isEmpty()) {
            builder.addAnnotation(
                    getOrCreateAnnotationType("jdk.jfr.Description", true), parsed.description());
        }
        // Re-attach remaining type-level annotations (@Experimental, @Category, @Name, ...). @Label
        // and @Description are already emitted above from the dedicated fields, so skip duplicates.
        for (var ann : parsed.annotations()) {
            if ("jdk.jfr.Label".equals(ann.type()) || "jdk.jfr.Description".equals(ann.type())) {
                continue;
            }
            addAnnotation(builder, ann);
        }
    }

    private void addAnnotation(
            TypeStructureBuilder builder, BasicJFRWriter.ParsedAnnotationElement ann) {
        String annName = ann.type();
        var values = ann.values();
        if (values.isEmpty()) {
            builder.addAnnotation(getOrCreateAnnotationType(annName, false));
        } else if (values.size() == 1 && values.get(0) instanceof List<?> arrayValue) {
            // Array-valued annotation (e.g. @Category({"Flight Recorder"}) stored as
            // [["Flight Recorder"]] — a list-of-strings). Write via the Consumer overload.
            Type annType = getOrCreateArrayAnnotationType(annName);
            String[] strArray = arrayValue.stream().map(Object::toString).toArray(String[]::new);
            builder.addAnnotation(annType, b -> b.putField("value", strArray));
        } else if (values.size() == 1 && !(values.get(0) instanceof List)) {
            // Single scalar value (the writer's addAnnotation(Type,String) only supports one).
            builder.addAnnotation(
                    getOrCreateAnnotationType(annName, true), values.get(0).toString());
        }
        // Annotations with multiple distinct scalar values remain unsupported (none appear
        // in practice in standard JFR recordings).
    }

    private Type createType(CondensedType<?, ?> type, boolean isEvent) {
        Consumer<TypeStructureBuilder> builderConsumer =
                builder -> {
                    if (type instanceof StructType<?, ?> structType) {
                        var layout = getSchemaRegistry().layout(structType.getName());
                        // Re-attach the type's own @Label/@Description from the condensed
                        // type description (a ["label","description",[annotations]] JSON array
                        // written by BasicJFRWriter.getTypeDescription). For event types this
                        // stores the correct type-level label; for struct/referenced types the
                        // label slot is null (the JFR public API gives no access to a referenced
                        // type's own annotations from a ValueDescriptor field reference), so
                        // addEventTypeAnnotations skips the addAnnotation call harmlessly.
                        // The layout is the union of the layouts of all segments, with the
                        // annotations of the newest one.
                        addEventTypeAnnotations(builder, layout.description());
                        if (STACK_FRAME_TYPE.equals(structType.getName())) {
                            // Workaround for JMC Bug 1 (see JMC_FIX.md): emit all 4 fields in
                            // canonical order so StackFrame2Reader doesn't desync.
                            addStackFrameFields(builder, layout);
                            return;
                        }
                        boolean isActiveSettingEvent =
                                BasicJFRWriter.EVENTS_WITH_TYPE_ID_FIELD.contains(
                                        structType.getName());
                        for (var field : layout.fields()) {
                            // Workaround for JMC Bug 2: id was stored as a String (event type
                            // name) at condense time; emit it as a long in the inflated schema so
                            // JMC's TypeIdentifierReader reads it correctly.
                            if (isActiveSettingEvent && field.name().equals("id")) {
                                builder.addField("id", Builtin.LONG);
                                continue;
                            }
                            var parsed = getCachedParsedDescription(field.description());
                            var isArray = field.array();
                            var innerType = field.structType();
                            Consumer<TypedFieldBuilder> fieldBuilderConsumer =
                                    (TypedFieldBuilder b) -> {
                                        if (isArray) {
                                            b.asArray();
                                        }
                                        for (var ann : parsed.annotations()) {
                                            boolean hasValue = !ann.values().isEmpty();
                                            Type annotationType =
                                                    getOrCreateAnnotationType(ann.type(), hasValue);
                                            if (hasValue) {
                                                b.addAnnotation(
                                                        annotationType,
                                                        ann.values().get(0).toString());
                                            } else {
                                                b.addAnnotation(annotationType);
                                            }
                                        }
                                    };
                            var builtin = getPredefinedTypeOfBuiltin(field.kind());
                            if (builtin != null) {
                                builder.addField(field.name(), builtin, fieldBuilderConsumer);
                            } else {
                                var jdk = getPredefinedJDKType(field.name());
                                if (jdk != null) {
                                    builder.addField(field.name(), jdk, fieldBuilderConsumer);
                                } else {
                                    var predef = getPredefType(innerType, false);
                                    if (realTypeMap.containsKey(innerType)) {
                                        builder.addField(
                                                field.name(),
                                                getRealType(innerType, false),
                                                fieldBuilderConsumer);
                                    } else {
                                        builder.addField(
                                                field.name(), predef, fieldBuilderConsumer);
                                    }
                                }
                            }
                        }
                        // ExecutionSample/NativeMethodSample: state was dropped at condense
                        // (always STATE_RUNNABLE). Re-add it to the schema so jfr print shows it.
                        boolean needsStateField =
                                ("jdk.ExecutionSample".equals(structType.getName())
                                                || "jdk.NativeMethodSample"
                                                        .equals(structType.getName()))
                                        && layout.field("state") == null;
                        if (needsStateField) {
                            builder.addField("state", Builtin.STRING);
                        }
                        // The JDK parser reads a constant pool type with exactly one field as
                        // that field ("simple type"): a struct that was flattened to a string on
                        // condensing (java.lang.Class {name: Symbol} with only a name) would be
                        // read as a string pool and the file is rejected. A second, constant
                        // field keeps it a struct.
                        if (!isEvent
                                && putJFRTypeIntoConstantPool(type)
                                && layout.fields().size() + (needsStateField ? 1 : 0) == 1
                                && !STACK_FRAME_TYPE.equals(structType.getName())) {
                            builder.addField("padding", Builtin.BYTE);
                        }
                        return;
                    }
                    throw new IllegalArgumentException("Unsupported type: " + type);
                };
        var result =
                isEvent
                        ? recording.registerType(
                                jfrTypeName(type), "jdk.jfr.Event", builderConsumer)
                        : recording
                                .getTypes()
                                .getOrAdd(
                                        jfrTypeName(type),
                                        putJFRTypeIntoConstantPool(type),
                                        builderConsumer);
        if (isEvent && type instanceof StructType<?, ?> structType) {
            addEventSettings(jfrTypeName(type), getSchemaRegistry().layout(structType.getName()));
        }
        return result;
    }

    /** Re-attach the setting descriptors of an event type (stored by LOSSLESS condensing) */
    private void addEventSettings(
            String eventTypeName, SchemaRegistry.@Nullable Layout typeLayout0) {
        if (typeLayout0 == null) {
            return;
        }
        String description = typeLayout0.description();
        if (description == null || description.isEmpty()) {
            return;
        }
        BasicJFRWriter.ParsedEventDescription parsed;
        try {
            parsed = BasicJFRWriter.parseEventDescription(description);
        } catch (RuntimeException e) {
            return;
        }
        for (var setting : parsed.settings()) {
            Type settingType =
                    recording.registerType(
                            setting.typeName(),
                            "jdk.jfr.SettingControl",
                            b -> {
                                if (setting.label() != null) {
                                    b.addAnnotation(
                                            getOrCreateAnnotationType("jdk.jfr.Label", true),
                                            setting.label());
                                }
                                if (setting.description() != null) {
                                    b.addAnnotation(
                                            getOrCreateAnnotationType("jdk.jfr.Description", true),
                                            setting.description());
                                }
                                if (setting.contentType() != null) {
                                    addContentTypeAnnotation(b, setting.contentType());
                                }
                            });
            recording.addEventSetting(
                    eventTypeName,
                    setting.name(),
                    settingType,
                    setting.defaultValue(),
                    b -> {
                        for (var ann : setting.annotations()) {
                            addAnnotation(b, ann);
                        }
                    });
        }
    }

    /**
     * Add a content type annotation (@Timespan, @BooleanFlag, ...) without a value of its own: the
     * annotation type may have been registered with a {@code value} field by a field that uses it,
     * and the JDK's metadata reader needs every field of an annotation, so use the default.
     */
    private void addContentTypeAnnotation(TypeStructureBuilder builder, String name) {
        Type type = getOrCreateAnnotationType(name, false);
        if (type.getFields().isEmpty()) {
            builder.addAnnotation(type);
            return;
        }
        String value = "";
        try {
            Object defaultValue = Class.forName(name).getMethod("value").getDefaultValue();
            if (defaultValue != null) {
                value = defaultValue.toString();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // keep the empty value
        }
        builder.addAnnotation(type, value);
    }

    // stackTrace, eventThread, startTime

    /** Linked list for cycle detection during struct-to-TypedValue conversion. */
    private record ReadStructPath(@Nullable ReadStructPath parent, @Nullable ReadStruct value) {

        ReadStructPath() {
            this(null, null);
        }

        ReadStructPath add(ReadStruct value) {
            return new ReadStructPath(this, value);
        }

        boolean contains(ReadStruct value, int minCount) {
            var current = this;
            while (current != null) {
                if (current.value == value) {
                    if (minCount == 0) {
                        return true;
                    }
                    minCount--;
                }
                current = current.parent;
            }
            return false;
        }
    }

    private static final ReadStructPath ROOT_PATH = new ReadStructPath();

    private static final TypedValueImpl[] EMPTY_TYPED_VALUE_ARRAY = new TypedValueImpl[0];

    /**
     * Returns the inflated JMC class ID for the given event type name. If the type hasn't been
     * registered yet (because no event of that type has been processed), it is registered eagerly:
     * first by looking up the CJFR StructType, and if not found there (event types with zero events
     * are not written to CJFR), by registering a minimal stub event type to obtain a stable class
     * ID.
     */
    private long resolveInflatedEventTypeId(String storedName) {
        String eventTypeName = getSchemaRegistry().canonicalType(storedName);
        Long cached = inflatedEventTypeIdByName.get(eventTypeName);
        if (cached != null) {
            return cached;
        }
        // Type not yet registered — try to find it in the CJFR type collection and register it
        var cjfrType = reader.getInputStream().getTypeCollection().getTypeOrNull(storedName);
        if (cjfrType != null) {
            getPredefType(cjfrType, true); // registers and populates inflatedEventTypeIdByName
            Long registered = inflatedEventTypeIdByName.get(eventTypeName);
            if (registered != null) {
                return registered;
            }
        }
        // Event type has no events in CJFR (zero occurrences) — register a minimal stub with the
        // standard JFR event fields (startTime/eventThread/stackTrace) so the JDK JFR parser
        // doesn't crash on an event type with zero fields.
        //
        // Legacy-file guard: older agent-condensed files stored jdk.ActiveSetting.id as a bare
        // numeric string (e.g. "110") when the referenced event type had not been seen yet — the
        // name was lost. A stub event type named "110" is not a valid Java type name and is
        // rejected by the JFR metadata reader. In that case, treat the number as the raw class id
        // and do NOT fabricate a type; the setting simply points at an id with no resolvable type,
        // which the JFR reader tolerates.
        if (!isValidJavaTypeName(eventTypeName)) {
            try {
                long rawId = Long.parseLong(eventTypeName);
                inflatedEventTypeIdByName.put(eventTypeName, rawId);
                return rawId;
            } catch (NumberFormatException ignored) {
                // not numeric either — fall through to stub so we fail loudly rather than silently.
            }
        }
        Type stub = recording.registerEventType(eventTypeName, builder -> {});
        long stubId = stub.getId();
        inflatedEventTypeIdByName.put(eventTypeName, stubId);
        return stubId;
    }

    /** Mirror of the JDK's class-name check: no empty parts, no leading digits. */
    private static boolean isValidJavaTypeName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        int start = 0;
        int len = name.length();
        while (true) {
            int dot = name.indexOf('.', start);
            int end = dot < 0 ? len : dot;
            if (end == start || !Character.isJavaIdentifierStart(name.charAt(start))) {
                return false;
            }
            for (int i = start + 1; i < end; i++) {
                if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                    return false;
                }
            }
            if (dot < 0) {
                return true;
            }
            start = dot + 1;
        }
    }

    private TypedValue toTypedValue(ReadStruct struct, boolean isEvent, ReadStructPath visited) {
        if (!isEvent) {
            TypedValue cached = subStructCache.get(struct);
            if (cached != null) {
                return cached;
            }
        }
        var structType = struct.getType();
        getPredefType(structType, isEvent);
        if (visited.contains(struct, 1)) {
            return getRealType(structType, isEvent).nullValue();
        }
        var curVisited = visited.add(struct);
        // Bypass TypedValueBuilderImpl (which does stream().collect() per call)
        // by constructing TypedValueImpl directly from a field value map.
        TypeImpl jmcType = (TypeImpl) getRealType(structType, isEvent);
        List<TypedFieldImpl> jmcFields = getJmcFields(jmcType);
        Map<String, FieldConversion> conversions = getConversions(structType, jmcType);
        Map<String, TypedFieldValueImpl> fieldValues = new HashMap<>(jmcFields.size() * 4 / 3 + 1);
        for (TypedFieldImpl field : jmcFields) {
            String fieldName = field.getName();
            var fieldConversion = conversions.get(fieldName);
            Object value;
            if (fieldConversion == null) {
                value = struct.get(fieldName);
            } else {
                value =
                        fieldConversion.source() == null
                                ? null
                                : struct.get(fieldConversion.source());
                if (fieldConversion.source() == null) {
                    // the segment does not have the field
                    if (fieldConversion.defaultText() != null) {
                        var parsed =
                                SchemaTransitions.convert(
                                        SchemaTransitions.Kind.of(SchemaTransitions.Base.STRING),
                                        fieldConversion.to(),
                                        fieldConversion.defaultText());
                        if (parsed == SchemaTransitions.CONFLICT) {
                            reportConflict(structType, fieldName, fieldConversion.defaultText());
                        } else {
                            value = parsed;
                        }
                    } else if (fieldConversion.required()) {
                        getSchemaRegistry()
                                .reportConflict(
                                        getSchemaRegistry().canonicalType(structType.getName()),
                                        fieldName,
                                        "required field missing in a segment");
                    }
                } else if (value != null) {
                    if (fieldConversion.converter() != null) {
                        var converted = fieldConversion.converter().apply(value);
                        if (converted == SchemaTransitions.CONFLICT) {
                            reportConflict(structType, fieldName, value);
                            value = null;
                        } else {
                            value = converted;
                        }
                    }
                    if (value != null && fieldConversion.needed()) {
                        var converted =
                                SchemaTransitions.convert(
                                        fieldConversion.from(), fieldConversion.to(), value);
                        if (converted == SchemaTransitions.CONFLICT) {
                            reportConflict(structType, fieldName, value);
                            value = null;
                        } else {
                            value = converted;
                        }
                    }
                }
            }
            // Workaround for JMC Bug 2 (see JMC_FIX.md): id field was stored as event type name
            // (String) at condense time; remap to the inflated class ID (long) here.
            if (fieldName.equals("id")
                    && value instanceof String eventTypeName
                    && BasicJFRWriter.EVENTS_WITH_TYPE_ID_FIELD.contains(structType.getName())) {
                long classId = resolveInflatedEventTypeId(eventTypeName);
                fieldValues.put(
                        fieldName,
                        new TypedFieldValueImpl(
                                field, (TypedValueImpl) field.getType().asValue(classId)));
                continue;
            }
            if (value == null) {
                // JDK JFR runtime uses -1 (not 0) for absent lineNumber/bytecodeIndex in
                // StackFrames when those fields were removed during condense.
                if (STACK_FRAME_TYPE.equals(structType.getName())
                        && (fieldName.equals("lineNumber") || fieldName.equals("bytecodeIndex"))) {
                    fieldValues.put(
                            fieldName,
                            new TypedFieldValueImpl(
                                    field, (TypedValueImpl) field.getType().asValue((int) -1)));
                } else if (fieldName.equals("state")
                        && (structType.getName().equals("jdk.ExecutionSample")
                                || structType.getName().equals("jdk.NativeMethodSample"))) {
                    // state was dropped unconditionally (always STATE_RUNNABLE); reinstate
                    // constant.
                    fieldValues.put(
                            fieldName,
                            new TypedFieldValueImpl(
                                    field,
                                    (TypedValueImpl) field.getType().asValue("STATE_RUNNABLE")));
                } else {
                    fieldValues.put(fieldName, getNullFieldValue(field));
                }
                continue;
            }
            FieldPlanEntry plan = getFieldPlan(structType, fieldName);
            if (value instanceof List<?> readList) {
                if (!field.isArray()) {
                    reportConflict(structType, fieldName, value);
                    fieldValues.put(fieldName, getNullFieldValue(field));
                    continue;
                }
                if (readList.isEmpty()) {
                    fieldValues.put(
                            fieldName, new TypedFieldValueImpl(field, EMPTY_TYPED_VALUE_ARRAY));
                } else {
                    TypedValueImpl[] arr = new TypedValueImpl[readList.size()];
                    boolean isTimespanArr = plan != null && plan.isTimespanArray();
                    UnitDivisor timespanUnit = isTimespanArr ? plan.unitDivisor() : null;
                    int i = 0;
                    for (var val : readList) {
                        Object element = val;
                        if (element instanceof Duration && isTimespanArr) {
                            element = convertTimespanToUnit((Duration) element, timespanUnit);
                        }
                        var prim = getTypedPrimitiveValue(field, element);
                        if (prim != null) {
                            arr[i++] = (TypedValueImpl) prim;
                        } else if (element instanceof ReadStruct elementStruct
                                && !field.getType().isBuiltin()) {
                            arr[i++] =
                                    (TypedValueImpl) toTypedValue(elementStruct, false, curVisited);
                        } else {
                            if (element != null) {
                                reportConflict(structType, fieldName, element);
                            }
                            arr[i++] = (TypedValueImpl) nullElementValue(field);
                        }
                    }
                    fieldValues.put(fieldName, new TypedFieldValueImpl(field, arr));
                }
            } else {
                if (field.isArray()) {
                    reportConflict(structType, fieldName, value);
                    fieldValues.put(fieldName, getNullFieldValue(field));
                    continue;
                }
                if (plan != null) {
                    FieldCategory cat = plan.category();
                    if (cat == FieldCategory.TIMESTAMP) {
                        // Fast path: avoid double autoboxing by calling asValue(long) directly
                        long nanos;
                        if (value instanceof Instant inst) {
                            nanos = convertTimestampToUnit(inst, plan.unitDivisor());
                        } else if (value instanceof Duration dur) {
                            nanos = dur.toNanos();
                        } else if (value instanceof Long l) {
                            nanos = l;
                        } else {
                            throw new IllegalArgumentException(
                                    "Expected Instant, Duration or Long (nanoseconds) for "
                                            + fieldName
                                            + ", got: "
                                            + value);
                        }
                        fieldValues.put(
                                fieldName,
                                new TypedFieldValueImpl(
                                        field, (TypedValueImpl) field.getType().asValue(nanos)));
                        continue;
                    } else if (cat == FieldCategory.TIMESPAN && value instanceof Duration dur) {
                        long converted = convertTimespanToUnit(dur, plan.unitDivisor());
                        fieldValues.put(
                                fieldName,
                                new TypedFieldValueImpl(
                                        field,
                                        (TypedValueImpl) field.getType().asValue(converted)));
                        continue;
                    }
                }
                var prim = getTypedPrimitiveValue(field, value);
                if (prim != null) {
                    fieldValues.put(
                            fieldName, new TypedFieldValueImpl(field, (TypedValueImpl) prim));
                } else if (value instanceof ReadStruct valueStruct
                        && !field.getType().isBuiltin()) {
                    fieldValues.put(
                            fieldName,
                            new TypedFieldValueImpl(
                                    field,
                                    (TypedValueImpl) toTypedValue(valueStruct, false, curVisited)));
                } else {
                    reportConflict(structType, fieldName, value);
                    fieldValues.put(fieldName, getNullFieldValue(field));
                }
            }
        }
        // jdk.types.ClassLoader: structurally-identical loader instances (e.g. many
        // DelegatingClassLoader with {type, name=null}) would collapse to one JMC constant-pool
        // entry because ConstantPool.addOrGet() uses Map.equals() as the key. Wrap the fieldValues
        // map in an identity-equality shell so each distinct cjfr pool slot gets its own JMC pool
        // entry, preserving loader identity in the inflated JFR.
        Object poolKey =
                "jdk.types.ClassLoader".equals(structType.getName())
                        ? new IdentityKeyMap<>(fieldValues)
                        : fieldValues;
        var result = (TypedValueImpl) jmcType.asValue(poolKey);
        if (!isEvent) {
            subStructCache.put(struct, result);
        }
        return result;
    }

    /** Map wrapper whose {@link #equals} and {@link #hashCode} are identity-based. */
    private static final class IdentityKeyMap<K, V> extends HashMap<K, V> {
        IdentityKeyMap(Map<K, V> src) {
            super(src);
        }

        @Override
        public boolean equals(Object o) {
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    public void close() {
        try {
            if (recording == null) {
                initRecording();
            }
            registerEventTypesWithoutEvents();
            // Flush deferred jdk.ActiveSetting/jdk.RecordingSetting events now that all event
            // types are registered and inflatedEventTypeIdByName is fully populated.
            for (ReadStruct deferred : deferredActiveSettingEvents) {
                var evt = toTypedValue(deferred, true, ROOT_PATH);
                fastWriteEvent(evt);
            }
            deferredActiveSettingEvents.clear();
            recording.close();
            outputStream.close();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The metadata of the event types of the recording that have no events: the condensed stream
     * has their struct types, the JFR gets their metadata too (an enabled event without occurrences
     * is part of the recording)
     */
    private void registerEventTypesWithoutEvents() {
        Map<String, StructType<?, ?>> candidates = new LinkedHashMap<>();
        var registry = getSchemaRegistry();
        for (String name : registry.typeNames()) {
            var layout = registry.layout(name);
            if (layout != null && BasicJFRWriter.isEventDescription(layout.description())) {
                candidates.put(name, layout.newest());
            }
        }
        if (reader.getInputStream() != null) {
            for (var type : reader.getInputStream().getTypeCollection().getTypes()) {
                if (type instanceof StructType<?, ?> struct
                        && struct.getName() != null
                        && BasicJFRWriter.isEventDescription(struct.getDescription())) {
                    candidates.putIfAbsent(jfrTypeName(struct), struct);
                }
            }
        }
        for (var entry : candidates.entrySet()) {
            // the combined types are the stored form of events, not event types of the recording
            if (inflatedEventTypeIdByName.containsKey(entry.getKey())
                    || entry.getKey().contains(".combined.")) {
                continue;
            }
            getPredefType(entry.getValue(), true);
        }
    }

    /**
     * The correct recording duration in nanoseconds, known only after all events have been read
     * (the CJFR's {@code lastStartTimeNanos} is advanced as timestamps are inflated). Always at
     * least 1 ns so the JFR chunk header never carries a zero/negative duration.
     */
    public long getActualDurationNanos() {
        long duration = reader.getDuration().toNanos();
        if (maxEventEndNanos != Long.MIN_VALUE && headerStartNanos > 0) {
            duration = Math.max(duration, maxEventEndNanos - headerStartNanos);
        }
        return Math.max(1, duration);
    }

    /** Chunk-header start time of the inflated recording (epoch nanos), set by initRecording. */
    private long headerStartNanos;

    /** Latest end (start + duration) of the inflated events, epoch nanos. */
    private long maxEventEndNanos = Long.MIN_VALUE;

    /**
     * The chunk must cover every event's end, not only the latest timestamp: a duration event that
     * starts before the last instant event can end after it (e.g. a safepoint during the final
     * dump), and the CJFR universe only tracks start timestamps.
     */
    void trackEventEnd(ReadStruct event) {
        Instant start;
        try {
            start = event.getInstant("startTime");
        } catch (RuntimeException e) {
            return;
        }
        if (start == null || start.equals(Instant.MIN)) {
            return;
        }
        long end = toNanoSeconds(start);
        if (event.hasField("duration") && event.get("duration") instanceof Duration d) {
            if (!isUnsetTimespanSentinel(d) && !isForeverTimespanSentinel(d) && !d.isNegative()) {
                end += d.toNanos();
            }
        }
        maxEventEndNanos = Math.max(maxEventEndNanos, end);
    }

    /** JFR chunk header layout: magic(4) 'FLR\0', major(2), minor(2), chunkSize(8) @ offset 8. */
    private static final byte[] JFR_MAGIC = {'F', 'L', 'R', 0};

    /** Offset of the duration field within a JFR chunk header (after startNanos @ 32). */
    private static final int CHUNK_HEADER_DURATION_OFFSET = 40;

    /** Offset of the chunk size field within a JFR chunk header. */
    private static final int CHUNK_HEADER_SIZE_OFFSET = 8;

    /**
     * Upper bound on a plausible recording duration: 366 days in nanoseconds. Values above this
     * indicate the {@code lastStartTimeNanos}/{@code startTimeNanos} arithmetic went wrong (as in
     * the observed 62287129 s ≈ 721 day corruption), not a genuinely long recording.
     */
    private static final long MAX_PLAUSIBLE_DURATION_NANOS = 366L * 24 * 60 * 60 * 1_000_000_000L;

    /**
     * Writes {@code durationNanos} into the duration field (offset 40) of every chunk header in a
     * JFR file, without reflectively mutating JMC's final {@code RecordingImpl.duration}.
     *
     * <p>JMC's {@code RecordingImpl} sets its {@code duration} field at construction, but the true
     * recording span is only known after all events have been inflated. The previous approach
     * mutated that final field via reflection; on JDK 26 reflective final-field mutation is
     * deprecated (and will be blocked in a future release), and on failure it silently fell back to
     * a near-zero duration. Patching the serialized header afterward is annotation- and
     * reflection-free, so it cannot regress the same way.
     *
     * @throws IOException if the file cannot be read/written, or is not a valid JFR file
     * @throws IllegalArgumentException if {@code durationNanos} is non-positive or implausibly
     *     large
     */
    public static void patchChunkHeaderDuration(Path jfrFile, long durationNanos)
            throws IOException {
        if (durationNanos <= 0) {
            throw new IllegalArgumentException(
                    "Refusing to write non-positive chunk-header duration "
                            + durationNanos
                            + " ns into "
                            + jfrFile
                            + "; the recording duration was not resolved correctly");
        }
        if (durationNanos > MAX_PLAUSIBLE_DURATION_NANOS) {
            throw new IllegalArgumentException(
                    "Refusing to write implausibly large chunk-header duration "
                            + durationNanos
                            + " ns ("
                            + (durationNanos / 1_000_000_000L)
                            + " s) into "
                            + jfrFile
                            + "; this indicates corrupt start/last-timestamp bookkeeping");
        }
        try (var raf = new java.io.RandomAccessFile(jfrFile.toFile(), "rw")) {
            long fileLength = raf.length();
            long chunkStart = 0;
            byte[] magic = new byte[JFR_MAGIC.length];
            while (chunkStart + CHUNK_HEADER_DURATION_OFFSET + 8 <= fileLength) {
                raf.seek(chunkStart);
                raf.readFully(magic);
                if (!Arrays.equals(magic, JFR_MAGIC)) {
                    throw new IOException(
                            "Not a JFR chunk at offset "
                                    + chunkStart
                                    + " in "
                                    + jfrFile
                                    + " (bad magic)");
                }
                raf.seek(chunkStart + CHUNK_HEADER_SIZE_OFFSET);
                long chunkSize = raf.readLong();
                raf.seek(chunkStart + CHUNK_HEADER_DURATION_OFFSET);
                raf.writeLong(durationNanos);
                if (chunkSize <= 0) {
                    break; // size not finalized; only one chunk expected
                }
                chunkStart += chunkSize;
            }
        }
    }

    public static void toJFRFile(JFRReader reader, Path output) {
        Path path = toJFRFile(reader);
        try {
            Path parent = output.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.move(path, output, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            // the inflated temporary file is of no use if it cannot be moved
            try {
                Files.deleteIfExists(path);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(e);
        }
    }

    public static Path toJFRFile(JFRReader reader) {
        return toJFRFile(reader, false);
    }

    public static Path toJFRFile(JFRReader reader, boolean shouldAddDefaultValuesIfNecessary) {
        Path tmp = null;
        WritingJFRReader writingJFRReader = null;
        try {
            tmp = Files.createTempFile("recording", ".jfr");
            writingJFRReader =
                    new WritingJFRReader(
                            reader,
                            new BufferedOutputStream(Files.newOutputStream(tmp), 65536),
                            shouldAddDefaultValuesIfNecessary);
            long lastProgressTime = System.nanoTime();
            int count = 0;
            while (true) {
                var event = writingJFRReader.readNextJFREvent();
                if (event == null) {
                    break;
                }
                count++;
                long now = System.nanoTime();
                if (now - lastProgressTime >= 10_000_000_000L) { // every 10 seconds
                    System.err.printf("  inflate progress: %,d events written...%n", count);
                    lastProgressTime = now;
                }
            }
            writingJFRReader.close();
            // Patch the chunk-header duration reflection-free now that the true recording span is
            // known (all events read). JMC wrote a placeholder (>=1 ns) at construction time.
            patchChunkHeaderDuration(tmp, writingJFRReader.getActualDurationNanos());
            return tmp;
        } catch (IOException | RuntimeException | Error e) {
            // don't leave the temp file (and the writer's open stream) behind
            abortQuietly(writingJFRReader, e);
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            if (e instanceof IOException io) {
                throw new RuntimeException(io);
            }
            if (e instanceof RuntimeException re) {
                throw re;
            }
            throw (Error) e;
        }
    }

    private static void abortQuietly(@Nullable WritingJFRReader w, Throwable cause) {
        if (w == null) {
            return;
        }
        try {
            if (w.recording != null) {
                w.recording.close();
            }
        } catch (Throwable suppressed) {
            cause.addSuppressed(suppressed);
        }
        try {
            w.outputStream.close();
        } catch (Throwable suppressed) {
            cause.addSuppressed(suppressed);
        }
    }

    /**
     * Inflate a condensed recording to standard JFR and write it directly to {@code out}, entirely
     * in memory (no temp file). Byte-for-byte equivalent to {@link #toJFRFile(JFRReader)} followed
     * by reading the file back.
     */
    public static void toJFRStream(JFRReader reader, OutputStream out) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
        WritingJFRReader writingJFRReader = new WritingJFRReader(reader, baos, false);
        while (writingJFRReader.readNextJFREvent() != null) {
            // drain
        }
        writingJFRReader.close();
        long durationNanos = writingJFRReader.getActualDurationNanos();
        byte[] bytes = baos.toByteArray();
        patchChunkHeaderDurationInMemory(bytes, durationNanos);
        out.write(bytes);
    }

    private static void patchChunkHeaderDurationInMemory(byte[] bytes, long durationNanos)
            throws IOException {
        if (durationNanos <= 0 || durationNanos > MAX_PLAUSIBLE_DURATION_NANOS) {
            throw new IOException(
                    "Implausible duration for chunk-header patch: " + durationNanos + " ns");
        }
        int chunkStart = 0;
        while (chunkStart + CHUNK_HEADER_DURATION_OFFSET + 8 <= bytes.length) {
            if (bytes[chunkStart] != 'F'
                    || bytes[chunkStart + 1] != 'L'
                    || bytes[chunkStart + 2] != 'R'
                    || bytes[chunkStart + 3] != 0) {
                throw new IOException("Bad JFR magic at offset " + chunkStart);
            }
            int off = chunkStart + CHUNK_HEADER_DURATION_OFFSET;
            long d = durationNanos;
            for (int i = 7; i >= 0; i--) {
                bytes[off + i] = (byte) (d & 0xFF);
                d >>>= 8;
            }
            long chunkSize = 0;
            for (int i = 0; i < 8; i++) {
                chunkSize =
                        (chunkSize << 8)
                                | (bytes[chunkStart + CHUNK_HEADER_SIZE_OFFSET + i] & 0xFF);
            }
            if (chunkSize <= 0) {
                break;
            }
            chunkStart += (int) chunkSize;
        }
    }

    public static List<RecordedEvent> toJFREventsList(BasicJFRReader reader) {
        return toJFREventsList(reader, Integer.MAX_VALUE, true);
    }

    public static List<RecordedEvent> toJFREventsList(
            BasicJFRReader reader, boolean shouldAddDefaultValuesIfNecessary) {
        return toJFREventsList(reader, Integer.MAX_VALUE, shouldAddDefaultValuesIfNecessary);
    }

    public static List<RecordedEvent> toJFREventsList(
            BasicJFRReader reader, int limit, boolean shouldAddDefaultValuesIfNecessary) {
        try {
            Path tmp = toJFRFile(reader, shouldAddDefaultValuesIfNecessary);
            List<RecordedEvent> events = new ArrayList<>();
            try (RecordingFile recordingFile = new RecordingFile(tmp)) {
                for (int i = 0; i < limit; i++) {
                    if (!recordingFile.hasMoreEvents()) {
                        break;
                    }
                    events.add(recordingFile.readEvent());
                }
            }
            Files.deleteIfExists(tmp);
            return events;
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
