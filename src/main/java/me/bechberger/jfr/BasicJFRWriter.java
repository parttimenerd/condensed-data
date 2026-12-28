package me.bechberger.jfr;

import static me.bechberger.condensed.Util.toNanoSeconds;
import static me.bechberger.condensed.types.TypeCollection.normalize;
import static me.bechberger.jfr.ReducedJFRTypes.REDUCED_JFR_TYPES;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import jdk.jfr.AnnotationElement;
import jdk.jfr.EventType;
import jdk.jfr.Timespan;
import jdk.jfr.ValueDescriptor;
import jdk.jfr.consumer.*;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.CondensedOutputStream.OverflowMode;
import me.bechberger.condensed.Universe.EmbeddingType;
import me.bechberger.condensed.Universe.HashAndEqualsConfig;
import me.bechberger.condensed.types.*;
import me.bechberger.condensed.types.FloatType.Type;
import me.bechberger.condensed.types.StructType.Field;
import me.bechberger.jfr.JFRReduction.ReducedStackTrace;
import me.bechberger.util.json.JSONParser;
import me.bechberger.util.json.PrettyPrinter;
import me.bechberger.util.json.Util;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Writes JFR events to a {@link CondensedOutputStream} which can be read by {@link BasicJFRReader}
 *
 * <p>Format of the output:
 *
 * <ul>
 *   <li>First message is the {@link Configuration} of the writer
 *   <li>Second message is the {@link Universe} of the writer
 *   <li>Every following message is a {@link RecordedEvent} with the corresponding {@link
 *       StructType} for the event
 * </ul>
 */
public class BasicJFRWriter {

    /**
     * Annotations of a field, only {@link jdk.jfr.ContentType} annotated annotations are considered
     * for equality
     */
    public static class Annotations {
        private final List<AnnotationElement> annotations;
        private final @Nullable AnnotationElement contentTypeAnnotation;
        private final boolean isUnsigned;

        public Annotations(List<AnnotationElement> annotations) {
            this.annotations = annotations;
            var contentTypes =
                    annotations.stream()
                            .filter(a -> isContentTypeAnnotation(a.getTypeName()))
                            .toList();
            // @Unsigned is a content-type annotation but is the least specific one: fields like
            // OldObjectSample.allocationTime carry both @Unsigned and @Timestamp/@Timespan. We must
            // pick the specific annotation (Timestamp/Timespan/DataAmount/...) so tick->epoch and
            // unit conversions apply; otherwise the value is stored as a raw unsigned varint.
            this.contentTypeAnnotation =
                    contentTypes.stream()
                            .filter(a -> !a.getTypeName().equals("jdk.jfr.Unsigned"))
                            .findFirst()
                            .orElseGet(() -> contentTypes.stream().findFirst().orElse(null));
            this.isUnsigned =
                    annotations.stream().anyMatch(a -> a.getTypeName().equals("jdk.jfr.Unsigned"));
        }

        private static final Map<String, Boolean> isAnnotationContentTypeAnnotation =
                new ConcurrentHashMap<>();

        public boolean isUnsigned() {
            return isUnsigned;
        }

        public @Nullable AnnotationElement getAnnotation(String name) {
            return annotations.stream()
                    .filter(a -> a.getTypeName().equals(name))
                    .findFirst()
                    .orElse(null);
        }

        public static boolean isContentTypeAnnotation(String typeName) {
            return isAnnotationContentTypeAnnotation.computeIfAbsent(
                    typeName,
                    t -> {
                        try {
                            return Class.forName(t).getAnnotation(jdk.jfr.ContentType.class)
                                    != null;
                        } catch (ClassNotFoundException e) {
                            return false;
                        }
                    });
        }

        public @Nullable AnnotationElement getContentTypeAnnotation() {
            return contentTypeAnnotation;
        }

        public @Nullable String getContentType() {
            return contentTypeAnnotation != null ? contentTypeAnnotation.getTypeName() : null;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj == null || obj.getClass() != Annotations.class) {
                return false;
            }
            var other = (Annotations) obj;
            return Objects.equals(getContentType(), other.getContentType())
                    && isUnsigned == other.isUnsigned;
        }

        @Override
        public int hashCode() {
            return Objects.hash(getContentType(), isUnsigned);
        }
    }

    record TypeIdent(
            String typeName, String contentType, Annotations annotations, boolean isArray) {
        static TypeIdent of(ValueDescriptor field) {
            return of(field, field.isArray());
        }

        static TypeIdent of(ValueDescriptor field, boolean isArray) {
            return new TypeIdent(
                    field.getTypeName(),
                    field.getContentType(),
                    new Annotations(field.getAnnotationElements()),
                    isArray);
        }

        @Override
        public String toString() {
            return typeName
                    + (contentType != null ? "(" + contentType + ")" : "")
                    + (isArray ? "[]" : "");
        }

        @Override
        public boolean equals(Object obj) {
            return obj instanceof TypeIdent ident
                    && typeName.equals(ident.typeName)
                    && Objects.equals(contentType, ident.contentType)
                    && isArray == ident.isArray
                    && annotations.equals(ident.annotations);
        }

        @Override
        public int hashCode() {
            return Objects.hash(typeName, contentType, annotations, isArray);
        }
    }

    private final CondensedOutputStream out;
    private final Configuration configuration;
    private final Map<EventType, StructType<RecordedEvent, Map<String, Object>>> eventTypeMap;
    private final Map<TypeIdent, CondensedType<?, ?>> fieldTypes;
    private final List<Entry<TypeIdent, CondensedType<?, ?>>> fieldTypesToAdd;
    private final Map<Long, VarIntType> timespanTypePerDivisor = new HashMap<>();
    private final VarIntType timeStampType;
    private final Map<String, FloatType> memoryFloatTypes = new HashMap<>();
    private final Map<String, VarIntType> memoryVarIntTypes = new HashMap<>();
    private StructType<?, ?> reducedStackTraceType;

    /**
     * Maps original JFR class IDs to event type names. Populated as event types are registered.
     * Used to remap {@code jdk.ActiveSetting.id} and {@code jdk.RecordingSetting.id} from numeric
     * class IDs to stable event type name strings so that inflate can write the correct new ID.
     */
    private final Map<Long, String> eventTypeIdToName = new HashMap<>();

    /**
     * Maps event type name → the recording's JFR class ID. Populated only from {@link
     * #registerEventTypes} (the source-of-truth recording metadata), NOT from the current JVM's
     * FlightRecorder (whose IDs differ). Persisted in the footer so {@code cjfr print} can render
     * {@code jdk.ActiveSetting.id} as the correct integer.
     */
    private final Map<String, Long> recordingEventTypeNameToId = new HashMap<>();

    /**
     * Maps event type name → human {@code @Label}, populated from the same sources as {@link
     * #eventTypeIdToName}. Persisted in the footer so {@code cjfr view active-settings} can render
     * the {@code id} column (a target event-type name) as that type's label — even for types with
     * zero events (e.g. {@code jdk.FileForce}), whose struct type is never written to the stream.
     */
    private final Map<String, String> eventTypeLabels = new HashMap<>();

    Universe universe = new Universe();
    private boolean wroteConfiguration = false;
    private CondensedType<Universe, Universe> universeType;
    private final JFREventCombiner eventCombiner;
    private final EventDeduplication deduplication;
    private final FooterCollector footerCollector;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final long defaultStartTimeNanos = System.currentTimeMillis() * 1000000;

    /** field types that are not yet added, but their creation code is running + id */
    private final Map<TypeIdent, Integer> fieldTypesCurrentlyAdding;

    public BasicJFRWriter(CondensedOutputStream out, Configuration configuration) {
        this.out = out;
        this.configuration = configuration;
        this.eventTypeMap = new HashMap<>();
        this.fieldTypes = new HashMap<>();
        this.fieldTypesToAdd = new ArrayList<>();
        this.fieldTypesCurrentlyAdding = new HashMap<>();
        timeStampType = out.writeAndStoreType(id -> new VarIntType(id, "timestamp", "", false, 1));
        out.setReductions(new JFRReduction.JFRReductions(configuration, universe));
        out.setHashAndEqualsConfig(
                configuration.useSpecificHashesAndRefs()
                        ? new JFRHashConfig()
                        : HashAndEqualsConfig.NONE);

        eventCombiner = new JFREventCombiner(out, configuration, this);
        deduplication = new JFREventDeduplication(configuration);
        footerCollector = new FooterCollector(configuration.cpuBucketSeconds());

        // Seed the id->name map from every event type the JVM has registered. The agent's
        // RecordingStream path never calls registerEventTypes(), so without this the map is only
        // filled lazily as events are seen. jdk.ActiveSetting/jdk.RecordingSetting events are
        // emitted at recording start, before most event types have produced an event, so their
        // `id` field (a JFR class id) would otherwise fall back to String.valueOf(id) — a bare
        // number like "110" — which inflate cannot map back to a name and turns into a corrupt
        // event type literally named "110" (rejected by the JFR metadata reader). Prepopulating
        // from FlightRecorder gives every id its real name up front.
        try {
            if (jdk.jfr.FlightRecorder.isAvailable()) {
                for (jdk.jfr.EventType t :
                        jdk.jfr.FlightRecorder.getFlightRecorder().getEventTypes()) {
                    eventTypeIdToName.putIfAbsent(t.getId(), t.getName());
                    recordEventTypeLabel(t);
                }
            }
        } catch (Throwable ignored) {
            // FlightRecorder unavailable (e.g. no JFR permissions) — fall back to lazy population.
        }
    }

    public BasicJFRWriter(CondensedOutputStream out) {
        this(out, Configuration.LOSSLESS);
    }

    JFREventCombiner getEventCombiner() {
        return eventCombiner;
    }

    private @Nullable CondensedType<?, ?> getTypeOrNull(TypeIdent name) {
        if (fieldTypes.containsKey(name)) {
            return fieldTypes.get(name);
        }
        var finding = fieldTypesToAdd.stream().filter(e -> e.getKey().equals(name)).findFirst();
        return finding.<CondensedType<?, ?>>map(Entry::getValue).orElse(null);
    }

    private CondensedType<?, ?> getTypeOrElse(
            TypeIdent name, Function<TypeIdent, CondensedType<?, ?>> creator) {
        var type = getTypeOrNull(name);
        if (type != null) {
            return type;
        }
        type = creator.apply(name);
        fieldTypesToAdd.add(Map.entry(name, type));
        return type;
    }

    private void processFieldTypesToAdd() {
        for (var entry : fieldTypesToAdd) {
            fieldTypes.put(entry.getKey(), entry.getValue());
        }
        fieldTypesToAdd.clear();
    }

    CondensedType<?, ?> createTypeAndRegister(ValueDescriptor field, boolean isArray) {
        return out.writeAndStoreType(
                id -> {
                    fieldTypesCurrentlyAdding.put(TypeIdent.of(field), id);
                    var t = createType(field, isArray, id);
                    fieldTypesCurrentlyAdding.remove(TypeIdent.of(field));
                    return t;
                });
    }

    @NotNull
    private CondensedType<?, ?> createType(ValueDescriptor field, boolean isArray, Integer id) {
        if (isArray) {
            return createArrayType(field, id);
        }
        if (!field.getFields().isEmpty()) {
            // create a struct type
            return createStructType(field, id);
        }
        return createPrimitiveType(field, id);
    }

    @NotNull
    private CondensedType<?, ?> createPrimitiveType(ValueDescriptor field, Integer id) {
        Annotations annotations = new Annotations(field.getAnnotationElements());
        boolean isUnsigned = annotations.isUnsigned();
        AnnotationElement contentTypeAnnotation = annotations.getContentTypeAnnotation();
        String name =
                contentTypeAnnotation != null
                        ? contentTypeAnnotation.getTypeName()
                        : field.getTypeName();
        return switch (field.getTypeName()) {
            case "byte" -> new IntType(id, name, "", 1, !isUnsigned, OverflowMode.ERROR);
            case "short" -> new IntType(id, name, "", 2, !isUnsigned, OverflowMode.ERROR);
            case "char" -> new IntType(id, name, "", 2, false, OverflowMode.ERROR);
            case "boolean" -> new BooleanType(id, name, "");
            case "long", "int" -> new VarIntType(id, name, "", !isUnsigned);
            case "java.lang.String" -> new StringType(id, name, "", "UTF-8");
            case "float" -> new FloatType(id, name, "", Type.FLOAT32);
            case "double" -> new FloatType(id, name, "", getDoubleStorageType());
            default ->
                    throw new IllegalArgumentException(
                            "Unsupported type: "
                                    + name
                                    + ", content type: "
                                    + field.getContentType());
        };
    }

    private Type getDoubleStorageType() {
        // lossy tiers narrow a double only if the value fits (a float16 or float32 would turn a
        // large or tiny value into Infinity or zero), else it keeps a wider type
        if (configuration.removeTypeInformationFromStackFrames()) {
            // reduced config: float16 to squeeze maximum space
            return Type.ADAPTIVE16;
        }
        if (configuration.memoryAsBFloat16()) {
            return Type.ADAPTIVE32;
        }
        return Type.FLOAT64;
    }

    @NotNull
    private ArrayType<?, ?> createArrayType(ValueDescriptor field, Integer id) {
        return createArrayType(field, id, null);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @NotNull
    private ArrayType<?, ?> createArrayType(
            ValueDescriptor field,
            Integer id,
            @Nullable Function<Integer, CondensedType<?, ?>> fieldType) {
        EmbeddingType embedding = JFRHashConfig.getEmbeddingType(field);
        TypeIdent innerIdent = TypeIdent.of(field, false);
        var name = field.getTypeName() + "[]";
        var innerType = getTypeOrNull(innerIdent);
        if (innerType != null) {
            return new ArrayType<>(id, name, "", innerType, embedding);
        }
        Integer currentId = fieldTypesCurrentlyAdding.get(innerIdent);
        if (currentId != null) {
            return new ArrayType<>(
                    id,
                    name,
                    "",
                    new LazyType<>(
                            currentId,
                            () ->
                                    Objects.requireNonNull(
                                            getTypeOrNull(innerIdent),
                                            "Type " + innerIdent + " not found in caches"),
                            innerIdent.toString()),
                    embedding);
        }
        return new ArrayType<>(
                id,
                name,
                "",
                fieldType == null
                        ? createTypeAndRegister(field, false)
                        : (CondensedType) out.writeAndStoreType(fieldType),
                embedding);
    }

    @NotNull
    private StructType<RecordedObject, Map<String, Object>> createStructType(
            ValueDescriptor field, Integer id) {
        List<Field<RecordedObject, ?, ?>> fields =
                field.getFields().stream()
                        .<Field<RecordedObject, ?, ?>>map(e -> eventFieldToField(e, false))
                        .collect(java.util.stream.Collectors.toList());
        var name = field.getTypeName();
        if (REDUCED_JFR_TYPES.containsKey(name)) { // Remove fields based on configuration
            var removedFields = ReducedJFRTypes.getRemovedFields(name, configuration, false);
            fields = fields.stream().filter(f -> !removedFields.contains(f.name())).toList();
        }
        // field.getLabel() is the *field's* label in the parent type (e.g. "Array Information" for
        // the 'array' field referencing jdk.types.OldObjectArray), not the referenced type's own
        // @Label. The public JFR API gives no access to the referenced type's own annotations from
        // a ValueDescriptor field reference, so we store null/empty for all three slots. The JSON
        // array shape is kept for symmetry with getEventDescription, but inflate will skip label
        // and description attachment when both are null/empty.
        var description =
                getTypeDescription(null, null, List.of(), inlineStructTypes.contains(name));
        return new StructType<>(id, name, description, fields, members -> members);
    }

    CondensedType<?, ?> getTypeCached(ValueDescriptor field) {
        return getTypeCached(field, field.isArray());
    }

    CondensedType<?, ?> getTypeCached(ValueDescriptor field, boolean isArray) {
        return getTypeOrElse(TypeIdent.of(field), f -> createTypeAndRegister(field, isArray));
    }

    public String getDescription(ValueDescriptor field) {
        // encode all important info in the description
        List<Object> arr = new ArrayList<>();
        arr.add(field.getTypeName());
        arr.add(field.getContentType());
        arr.add(
                new ArrayList<>(
                        field.getAnnotationElements().stream()
                                .map(
                                        a -> {
                                            List<Object> annotation = new ArrayList<>();
                                            annotation.add(a.getTypeName());
                                            annotation.add(new ArrayList<>(a.getValues()));
                                            return (Object) annotation;
                                        })
                                .toList()));
        arr.add(field.getLabel());
        arr.add(field.getDescription());
        arr.add(field.isArray());
        return PrettyPrinter.compactPrint(arr);
    }

    public record ParsedAnnotationElement(String type, List<Object> values) {}

    public record ParsedFieldDescription(
            String type,
            String contentType,
            List<ParsedAnnotationElement> annotations,
            String label,
            String description,
            boolean isArray) {}

    @SuppressWarnings("unchecked")
    public static ParsedFieldDescription parseFieldDescription(String description) {
        List<Object> arr;
        try {
            arr = (List<Object>) JSONParser.parse(description);
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid description: " + description, e);
        }
        return new ParsedFieldDescription(
                (String) arr.get(0),
                arr.get(1) == null ? null : (String) arr.get(1),
                ((List<Object>) arr.get(2))
                        .stream()
                                .map(
                                        o -> {
                                            var a = (List<Object>) o;
                                            return new ParsedAnnotationElement(
                                                    (String) a.get(0), (List<Object>) a.get(1));
                                        })
                                .toList(),
                arr.get(3) == null ? null : (String) arr.get(3),
                arr.get(4) == null ? null : (String) arr.get(4),
                (Boolean) arr.get(5));
    }

    @SuppressWarnings("unchecked")
    public <T extends RecordedObject> Field<T, ?, ?> eventFieldToField(
            ValueDescriptor field, boolean topLevel) {
        String description = getDescription(field);
        EmbeddingType embedding = JFRHashConfig.getEmbeddingType(field);
        var getterAndCachedType = gettObjectFunction(field, topLevel);
        var getter = (Function<T, Object>) getterAndCachedType.getter;
        var ident = TypeIdent.of(field, false);
        var cachedType = getterAndCachedType.cachedType;
        var reductionId = getterAndCachedType.reduction.ordinal();
        if (cachedType != null) {
            return new Field<>(
                    field.getName(), description, cachedType, getter, embedding, reductionId);
        }
        Integer currentId = fieldTypesCurrentlyAdding.get(ident);
        if (currentId != null) {
            return new Field<>(
                    field.getName(),
                    description,
                    new LazyType<>(
                            currentId,
                            () ->
                                    Objects.requireNonNull(
                                            getTypeOrNull(ident),
                                            "Type " + ident + " not found in caches"),
                            ident.toString()),
                    getter,
                    embedding,
                    reductionId);
        }
        return new Field<>(
                field.getName(), description, getTypeCached(field), getter, embedding, reductionId);
    }

    private record GetterAndCachedType(
            Function<RecordedObject, Object> getter,
            @Nullable CondensedType<?, ?> cachedType,
            JFRReduction reduction) {
        GetterAndCachedType(
                Function<RecordedObject, Object> getter, @Nullable CondensedType<?, ?> cachedType) {
            this(getter, cachedType, JFRReduction.NONE);
        }
    }

    private Optional<AnnotationElement> getAnnotationElement(ValueDescriptor field, String name) {
        return field.getAnnotationElements().stream()
                .filter(a -> a.getTypeName().equals(name))
                .findFirst();
    }

    private Optional<String> getDataAmountAnnotationValue(ValueDescriptor field) {
        return getAnnotationElement(field, "jdk.jfr.DataAmount")
                .map(a -> (String) a.getValue("value"));
    }

    private @Nullable GetterAndCachedType getLosslessBytesDataAmountType(
            ValueDescriptor field, Optional<String> dataAmount) {
        if (dataAmount.isEmpty() || !"BYTES".equals(dataAmount.get())) {
            return null;
        }
        var varIntType = getMemoryVarIntType(dataAmount.get());
        return switch (field.getTypeName()) {
            case "byte", "short", "int" -> {
                var acc = UnsafeRecordedObjectAccessor.intField(field.getName(), 0);
                yield new GetterAndCachedType(
                        event -> (long) acc.get(event),
                        varIntType,
                        JFRReduction.DATA_AMOUNT_BYTES_REDUCTION);
            }
            case "long" -> {
                var acc = UnsafeRecordedObjectAccessor.longField(field.getName(), 0L);
                yield new GetterAndCachedType(
                        event -> acc.get(event),
                        varIntType,
                        JFRReduction.DATA_AMOUNT_BYTES_REDUCTION);
            }
            default -> null;
        };
    }

    private @Nullable GetterAndCachedType getBFloat16DataAmountType(
            ValueDescriptor field, Optional<String> dataAmount) {
        if (!configuration.memoryAsBFloat16() || dataAmount.isEmpty()) {
            return null;
        }
        return switch (field.getTypeName()) {
            case "int" -> {
                var acc = UnsafeRecordedObjectAccessor.intField(field.getName(), 0);
                yield new GetterAndCachedType(
                        event -> (float) acc.get(event), getMemoryFloatType(dataAmount.get()));
            }
            case "long" -> {
                var acc = UnsafeRecordedObjectAccessor.longField(field.getName(), 0L);
                yield new GetterAndCachedType(
                        event -> (float) acc.get(event), getMemoryFloatType(dataAmount.get()));
            }
            default -> null;
        };
    }

    private @Nullable GetterAndCachedType getVarIntDataAmountType(
            ValueDescriptor field, Optional<String> dataAmount) {
        if (dataAmount.isEmpty()) {
            return null;
        }
        var varIntType = getMemoryVarIntType(dataAmount.get());
        return switch (field.getTypeName()) {
            case "int" -> {
                var acc = UnsafeRecordedObjectAccessor.intField(field.getName(), 0);
                yield new GetterAndCachedType(event -> acc.get(event), varIntType);
            }
            case "short" -> {
                var acc = UnsafeRecordedObjectAccessor.intField(field.getName(), 0);
                yield new GetterAndCachedType(event -> (long) (short) acc.get(event), varIntType);
            }
            case "byte" -> {
                var acc = UnsafeRecordedObjectAccessor.intField(field.getName(), 0);
                yield new GetterAndCachedType(event -> (long) (byte) acc.get(event), varIntType);
            }
            case "long" -> {
                var acc = UnsafeRecordedObjectAccessor.longField(field.getName(), 0L);
                yield new GetterAndCachedType(event -> acc.get(event), varIntType);
            }
            default -> null;
        };
    }

    private static Object getDefaultValueForMissingField(ValueDescriptor field) {
        return switch (field.getTypeName()) {
            case "boolean" -> false;
            case "byte" -> (byte) 0;
            case "char" -> (char) 0;
            case "short" -> (short) 0;
            case "int" -> 0;
            case "long" -> 0L;
            case "float" -> 0.0f;
            case "double" -> 0.0d;
            default -> null;
        };
    }

    private static Object getValueOrDefault(
            RecordedObject event, ValueDescriptor field, Function<RecordedObject, Object> getter) {
        try {
            return getter.apply(event);
        } catch (IllegalArgumentException e) {
            // Field missing due to schema evolution between JFR chunks
            return getDefaultValueForMissingField(field);
        }
    }

    private GetterAndCachedType gettObjectFunction(ValueDescriptor field, boolean topLevel) {
        // JMC's ValueDescriptor.getContentType() returns null when a field carries more than one
        // content-type annotation (e.g. @Unsigned + @Timestamp on OldObjectSample.allocationTime),
        // which would drop the tick->epoch conversion. Resolve via our own Annotations, which
        // deprioritizes @Unsigned in favor of the specific content type.
        String contentType = new Annotations(field.getAnnotationElements()).getContentType();
        if (contentType != null && contentType.equals("jdk.jfr.Timestamp")) {
            return new GetterAndCachedType(
                    event -> getValueOrDefault(event, field, e -> e.getInstant(field.getName())),
                    timeStampType,
                    JFRReduction.TIMESTAMP_REDUCTION);
        }
        // Fallback: newer JDK JFR files may have null contentType / missing annotations.
        // Use RecordedEvent.getStartTime() which works regardless of annotations.
        if (contentType == null
                && field.getName().equals("startTime")
                && topLevel
                && field.getTypeName().equals("long")) {
            return new GetterAndCachedType(
                    event -> ((RecordedEvent) event).getStartTime(),
                    timeStampType,
                    JFRReduction.TIMESTAMP_REDUCTION);
        }
        if (contentType != null && contentType.equals("jdk.jfr.Timespan")) {
            return getTimespanType(field, topLevel);
        }
        // Fallback: duration field without @Timespan annotation
        if (contentType == null
                && field.getName().equals("duration")
                && topLevel
                && field.getTypeName().equals("long")) {
            return getTimespanType(field, topLevel);
        }
        // BFloat16 for @Percentage floats (e.g., ThreadCPULoad, CPULoad)
        if (configuration.memoryAsBFloat16()
                && field.getTypeName().equals("float")
                && contentType != null
                && contentType.equals("jdk.jfr.Percentage")) {
            return new GetterAndCachedType(
                    event -> getValueOrDefault(event, field, e -> e.getFloat(field.getName())),
                    getPercentageFloatType());
        }
        var dataAmount = getDataAmountAnnotationValue(field);
        var losslessBytesType = getLosslessBytesDataAmountType(field, dataAmount);
        if (losslessBytesType != null) {
            return losslessBytesType;
        }
        var bFloat16DataAmountType = getBFloat16DataAmountType(field, dataAmount);
        if (bFloat16DataAmountType != null) {
            return bFloat16DataAmountType;
        }
        var varIntDataAmountType = getVarIntDataAmountType(field, dataAmount);
        if (varIntDataAmountType != null) {
            return varIntDataAmountType;
        }
        JFRReduction reduction = JFRReduction.NONE;
        if (field.getTypeName().equals("jdk.types.StackTrace")) {
            return new GetterAndCachedType(
                    event -> {
                        var trace =
                                getValueOrDefault(event, field, e -> e.getValue(field.getName()));
                        // doing this in reductions is wasteful
                        return trace == null
                                ? null
                                : ReducedStackTrace.create(
                                        (RecordedStackTrace) trace,
                                        (int)
                                                Math.min(
                                                        configuration.maxStackTraceDepth(),
                                                        Integer.MAX_VALUE));
                    },
                    getReducedStackTraceType(field));
        }
        // The positional accessor returns the RAW internal value from RecordedObject.objects.
        // getValue(name) additionally structifies nested values: arrays become RecordedObject[] and
        // struct-typed fields become RecordedObject, both of which downstream StructType/ArrayType
        // writing requires. The raw path only matches for leaf scalar fields (no sub-fields, not an
        // array) — e.g. String, boxed primitives, class/thread references handled by the accessor's
        // own fallback. Everything else must keep getValue(name).
        boolean leafScalar = field.getFields().isEmpty() && !field.isArray();
        Function<RecordedObject, Object> getter =
                leafScalar
                        ? UnsafeRecordedObjectAccessor.field(field.getName(), null)::get
                        : e -> e.getValue(field.getName());
        return new GetterAndCachedType(
                event -> normalize(getValueOrDefault(event, field, getter)),
                getTypeOrNull(TypeIdent.of(field)),
                reduction);
    }

    private ValueDescriptor getField(ValueDescriptor parent, String fieldName) {
        return parent.getFields().stream()
                .filter(f -> f.getName().equals(fieldName))
                .findFirst()
                .orElseThrow();
    }

    private StructType<?, ?> getReducedStackTraceType(ValueDescriptor field) {
        if (reducedStackTraceType == null) {
            var truncatedField = getField(field, "truncated");
            var framesField = getField(field, "frames");
            reducedStackTraceType =
                    out.writeAndStoreType(
                            id -> {
                                var arrayType =
                                        out.writeAndStoreType(
                                                innerId -> createArrayType(framesField, innerId));
                                return new StructType<>(
                                        id,
                                        "jdk.types.StackTrace",
                                        "Reduced stack trace",
                                        List.of(
                                                new Field<>(
                                                        "truncated",
                                                        getDescription(truncatedField),
                                                        TypeCollection.getDefaultTypeInstance(
                                                                BooleanType.SPECIFIED_TYPE),
                                                        ReducedStackTrace::isTruncated,
                                                        EmbeddingType.INLINE),
                                                new Field<>(
                                                        "frames",
                                                        getDescription(framesField),
                                                        arrayType,
                                                        ReducedStackTrace::getFrames,
                                                        EmbeddingType.INLINE)),
                                        obj -> obj);
                            });
        }
        return reducedStackTraceType;
    }

    @SuppressWarnings("unchecked")
    CondensedType<JFRReduction.ReducedStackTrace, ?> getReducedStackTraceTypePublic(
            ValueDescriptor stackTraceField) {
        return (CondensedType<JFRReduction.ReducedStackTrace, ?>)
                getReducedStackTraceType(stackTraceField);
    }

    private FloatType getMemoryFloatType(String kind) {
        return memoryFloatTypes.computeIfAbsent(
                kind,
                k ->
                        out.writeAndStoreType(
                                id -> new FloatType(id, "memory " + kind, "", Type.BFLOAT16)));
    }

    private FloatType percentageFloatType;

    private FloatType getPercentageFloatType() {
        if (percentageFloatType == null) {
            percentageFloatType =
                    out.writeAndStoreType(id -> new FloatType(id, "percentage", "", Type.FLOAT16));
        }
        return percentageFloatType;
    }

    private VarIntType getMemoryVarIntType(String kind) {
        return memoryVarIntTypes.computeIfAbsent(
                kind,
                k -> {
                    // DataAmount(BYTES) is used by many counters (for example I/O bytesRead)
                    // that are not guaranteed to be 8-byte aligned.
                    long multiplier = 1;
                    return out.writeAndStoreType(
                            id -> new VarIntType(id, "memory varint " + k, "", true, multiplier));
                });
    }

    private VarIntType getCachedTimespanType(long divisor) {
        return timespanTypePerDivisor.computeIfAbsent(
                divisor,
                d -> out.writeAndStoreType(id -> new VarIntType(id, "timespan", "", true, d)));
    }

    private GetterAndCachedType getTimespanType(ValueDescriptor field, boolean topLevel) {
        long specifiedTicksPerSec = getSpecifiedTicksPerSec(field);
        long ticksPerSec = Math.min(specifiedTicksPerSec, configuration.durationTicksPerSecond());
        // Use the no-arg getDuration() for the built-in event duration field,
        // because getDuration("duration") requires @Timespan annotation which
        // may be missing in some JFR file chunks.
        String fieldName = field.getName();
        boolean builtinDuration = fieldName.equals("duration") && topLevel;
        Function<RecordedObject, Object> getter =
                builtinDuration
                        ? event -> ((RecordedEvent) event).getDuration()
                        : event -> {
                            // JFR uses Long.MIN_VALUE as the "unset" sentinel for @Timespan longs
                            // (e.g. GCConfiguration.pauseTarget = N/A). Routing it through Duration
                            // and TimeUtil.clamp would collapse it to a bogus -365d value, so
                            // detect
                            // the raw sentinel and carry it as Duration.ofNanos(Long.MIN_VALUE),
                            // which JFRReduction.TIMESPAN_REDUCTION preserves losslessly.
                            long raw = event.getLong(fieldName);
                            if (raw == Long.MIN_VALUE) {
                                return Duration.ofNanos(Long.MIN_VALUE);
                            }
                            // JFR uses Long.MAX_VALUE as the "Forever" sentinel for @Timespan
                            // longs (e.g. ActiveRecording.maxAge/recordingDuration). getDuration
                            // returns Duration.ofMillis(Long.MAX_VALUE), which TimeUtil.clamp
                            // collapses to a bogus 365d. Carry it as
                            // Duration.ofNanos(Long.MAX_VALUE)
                            // so JFRReduction.TIMESPAN_REDUCTION can preserve it losslessly.
                            // Also covers near-MAX_VALUE values (e.g. ForkJoinPool uses
                            // Long.MAX_VALUE - N as "wait forever" park deadlines) — any raw
                            // nanosecond value above twice the clamp bound is semantically
                            // "forever"
                            // and would be destroyed by clamp() anyway, so normalise to the
                            // carrier.
                            Duration d = event.getDuration(fieldName);
                            if (d.getSeconds()
                                    > 2L * me.bechberger.util.TimeUtil.MAX_DURATION_SECONDS) {
                                return Duration.ofNanos(Long.MAX_VALUE);
                            }
                            return d;
                        };
        return new GetterAndCachedType(
                getter,
                getCachedTimespanType(1_000_000_000 / ticksPerSec),
                JFRReduction.TIMESPAN_REDUCTION);
    }

    VarIntType getDurationType() {
        long ticksPerSec = configuration.durationTicksPerSecond();
        return getCachedTimespanType(1_000_000_000 / ticksPerSec);
    }

    boolean isEffectivelyZeroDuration(long ticks) {
        long ticksPerSec = configuration.durationTicksPerSecond();
        long multiplier = 1_000_000_000 / ticksPerSec;
        return ticks < multiplier && ticks > -multiplier;
    }

    private static long getSpecifiedTicksPerSec(ValueDescriptor field) {
        String ticksAnnotationValue =
                (String)
                        field.getAnnotationElements().stream()
                                .filter(a -> a.getTypeName().equals("jdk.jfr.Timespan"))
                                .findFirst()
                                .map(a -> a.getValue("value"))
                                .orElse(Timespan.NANOSECONDS);
        return switch (ticksAnnotationValue) {
            case Timespan.NANOSECONDS, Timespan.TICKS -> 1_000_000_000;
            case Timespan.MICROSECONDS -> 1_000_000;
            case Timespan.MILLISECONDS -> 1_000;
            case Timespan.SECONDS -> 1;
            default ->
                    throw new IllegalArgumentException(
                            "Unsupported timespan: " + ticksAnnotationValue);
        };
    }

    String getEventDescription(EventType type) {
        var description =
                getTypeDescription(
                        type.getLabel(), type.getDescription(), type.getAnnotationElements());
        // LOSSLESS keeps the setting descriptors (enabled, threshold, ...) of the event type, as
        // the
        // fourth element; the lossy tiers do not carry them
        if (configuration.isLossless()) {
            var settings = new ArrayList<Object>();
            for (var setting : type.getSettingDescriptors()) {
                var entry = new ArrayList<Object>();
                entry.add(setting.getName());
                entry.add(setting.getTypeName());
                entry.add(setting.getDefaultValue());
                entry.add(annotationsAsJson(setting.getAnnotationElements()));
                // the label, description and content type of a setting are the ones of its type
                // (jdk.settings.Enabled, ...) when the descriptor has none of its own
                entry.add(setting.getLabel());
                entry.add(setting.getDescription());
                entry.add(setting.getContentType());
                settings.add(entry);
            }
            if (!settings.isEmpty()) {
                description =
                        description.substring(0, description.length() - 1)
                                + ","
                                + PrettyPrinter.compactPrint(settings)
                                + "]";
            }
        }
        // marks the type as an event type, so inflation can write the metadata of event types
        // without events (the description is a JSON array that ends here)
        return description.substring(0, description.length() - 1) + ",\"" + EVENT_MARKER + "\"]";
    }

    private static List<Object> annotationsAsJson(List<AnnotationElement> annotationElements) {
        List<Object> annotations = new ArrayList<>();
        for (var a : annotationElements) {
            List<Object> annotation = new ArrayList<>();
            annotation.add(a.getTypeName());
            annotation.add(normalizeAnnotationValues(a.getValues()));
            annotations.add(annotation);
        }
        return annotations;
    }

    private static final String EVENT_MARKER = "event";

    /** Is the type description one of an event type (written by {@link #getEventDescription})? */
    public static boolean isEventDescription(@Nullable String description) {
        return description != null && description.endsWith(",\"" + EVENT_MARKER + "\"]");
    }

    /**
     * Encode a type's own {@code @Label}, {@code @Description}, and remaining type-level annotation
     * elements (e.g. {@code @Experimental}, {@code @Category}) as a parseable JSON array {@code
     * [label, description, [[typeName, [values]], ...]]}. Used for both event types and referenced
     * struct types so inflate can re-attach the type-level {@code @Label} for either (see {@link
     * WritingJFRReader#addEventTypeAnnotations}). Older readers stop at index 1 and ignore the
     * annotations element.
     */
    String getTypeDescription(
            String label, String description, List<AnnotationElement> annotationElements) {
        return getTypeDescription(label, description, annotationElements, false);
    }

    /**
     * As {@link #getTypeDescription(String, String, List)}, with a fourth element {@code true} for
     * a struct type written inline (see {@link #isInlineStructDescription(String)})
     */
    String getTypeDescription(
            String label,
            String description,
            List<AnnotationElement> annotationElements,
            boolean inline) {
        var arr = new ArrayList<>();
        arr.add(label);
        arr.add(description);
        List<Object> annotations =
                annotationElements.stream()
                        .map(
                                a -> {
                                    List<Object> annotation = new ArrayList<>();
                                    annotation.add(a.getTypeName());
                                    annotation.add(normalizeAnnotationValues(a.getValues()));
                                    return (Object) annotation;
                                })
                        .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        arr.add(annotations);
        if (inline) {
            arr.add(true);
        }
        return PrettyPrinter.compactPrint(arr);
    }

    /**
     * Is the type description one of a struct type that the source recording wrote inline instead
     * of into a constant pool?
     */
    public static boolean isInlineStructDescription(@Nullable String description) {
        if (description == null || !description.endsWith(",true]")) {
            return false;
        }
        try {
            var arr = Util.asList(JSONParser.parse(description));
            return arr.size() > 3 && Boolean.TRUE.equals(arr.get(3));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Normalize annotation values into JSON-serializable form. Most values are scalars, but some
     * (e.g. {@code @Category}) carry a {@code String[]}; the JSON printer can't serialize a raw
     * Java array, so unwrap it into a {@link List}.
     */
    private static List<Object> normalizeAnnotationValues(List<Object> values) {
        List<Object> out = new ArrayList<>(values.size());
        for (Object v : values) {
            if (v instanceof Object[] arr) {
                out.add(new ArrayList<>(java.util.Arrays.asList(arr)));
            } else {
                out.add(v);
            }
        }
        return out;
    }

    /** A setting descriptor of an event type, as stored in the type description (LOSSLESS) */
    public record ParsedSetting(
            String name,
            String typeName,
            @Nullable String defaultValue,
            List<ParsedAnnotationElement> annotations,
            @Nullable String label,
            @Nullable String description,
            @Nullable String contentType) {}

    public record ParsedEventDescription(
            String label,
            String description,
            List<ParsedAnnotationElement> annotations,
            List<ParsedSetting> settings) {
        public ParsedEventDescription(
                String label, String description, List<ParsedAnnotationElement> annotations) {
            this(label, description, annotations, List.of());
        }
    }

    @SuppressWarnings("unchecked")
    public static ParsedEventDescription parseEventDescription(String description) {
        List<Object> arr;
        try {
            arr = Util.asList(JSONParser.parse(description));
        } catch (IOException e) {
            throw new IllegalStateException("Invalid description: " + description, e);
        }
        List<ParsedAnnotationElement> annotations = List.of();
        if (arr.size() > 2 && arr.get(2) instanceof List<?> anns) {
            annotations =
                    anns.stream()
                            .map(
                                    o -> {
                                        var a = (List<Object>) o;
                                        return new ParsedAnnotationElement(
                                                (String) a.get(0), (List<Object>) a.get(1));
                                    })
                            .toList();
        }
        List<ParsedSetting> settings = List.of();
        if (arr.size() > 3 && arr.get(3) instanceof List<?> rawSettings) {
            settings =
                    rawSettings.stream()
                            .map(
                                    o -> {
                                        var e = (List<Object>) o;
                                        return new ParsedSetting(
                                                (String) e.get(0),
                                                (String) e.get(1),
                                                (String) e.get(2),
                                                ((List<Object>) e.get(3))
                                                        .stream()
                                                                .map(
                                                                        x -> {
                                                                            var a =
                                                                                    (List<Object>)
                                                                                            x;
                                                                            return new ParsedAnnotationElement(
                                                                                    (String)
                                                                                            a.get(
                                                                                                    0),
                                                                                    (List<Object>)
                                                                                            a.get(
                                                                                                    1));
                                                                        })
                                                                .toList(),
                                                e.size() > 4 ? (String) e.get(4) : null,
                                                e.size() > 5 ? (String) e.get(5) : null,
                                                e.size() > 6 ? (String) e.get(6) : null);
                                    })
                            .toList();
        }
        return new ParsedEventDescription(
                (String) arr.get(0), (String) arr.get(1), annotations, settings);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    /**
     * Pre-registers all event types from the provided list into {@link #eventTypeIdToName} so that
     * {@code jdk.ActiveSetting.id} values can be remapped to event type names even when the {@code
     * jdk.ActiveSetting} events appear before events of the referenced type. Should be called with
     * the result of {@link RecordingFile#readEventTypes()} before processing events.
     */
    public void registerEventTypes(List<? extends jdk.jfr.EventType> types) {
        for (jdk.jfr.EventType t : types) {
            eventTypeIdToName.put(t.getId(), t.getName());
            recordingEventTypeNameToId.put(t.getName(), t.getId());
            recordEventTypeLabel(
                    t, true); // recording metadata is authoritative over JVM static seed
            // Write the full StructType to the CJFR stream so that event types with zero
            // occurrences still have their complete field schema at inflate time. Without this,
            // inflate falls back to a minimal stub (stackTrace/eventThread/startTime only), which
            // causes tools like 'jfr view gc' to fail when they look up e.g.
            // OldGarbageCollection.gcId.
            writeOutEventTypeIfNeeded(t);
        }
    }

    /**
     * Record an event type's {@code @Label} in {@link #eventTypeLabels}, keyed by type name. Skips
     * a null/blank label (leaving the entry absent so the view falls back to the raw name).
     *
     * @param authoritative if true, overwrites any existing entry (recording metadata wins over the
     *     JVM's built-in static seed, which may be from a different JDK version)
     */
    private void recordEventTypeLabel(jdk.jfr.EventType t, boolean authoritative) {
        String label = t.getLabel();
        if (label != null && !label.isEmpty()) {
            boolean experimental =
                    t.getAnnotationElements().stream()
                            .anyMatch(a -> "jdk.jfr.Experimental".equals(a.getTypeName()));
            String fullLabel = experimental ? label + " (Experimental)" : label;
            if (authoritative) {
                eventTypeLabels.put(t.getName(), fullLabel);
            } else {
                eventTypeLabels.putIfAbsent(t.getName(), fullLabel);
            }
        }
    }

    private void recordEventTypeLabel(jdk.jfr.EventType t) {
        recordEventTypeLabel(t, false);
    }

    /**
     * Event types whose {@code id} field carries a JFR class ID that must be remapped to a stable
     * string at condense time so that inflate can write the correct new class ID.
     *
     * <p>See {@link WritingJFRReader} for the inflate-side counterpart.
     */
    public static final Set<String> EVENTS_WITH_TYPE_ID_FIELD =
            Set.of("jdk.ActiveSetting", "jdk.RecordingSetting");

    private StringType activeSettingIdStringType;

    private StringType getActiveSettingIdStringType() {
        if (activeSettingIdStringType == null) {
            activeSettingIdStringType =
                    out.writeAndStoreType(id -> new StringType(id, "event type name", "", "UTF-8"));
        }
        return activeSettingIdStringType;
    }

    StructType<RecordedEvent, Map<String, Object>> createAndRegisterEventStructType(
            EventType eventType) {
        // Register this event type's ID→name mapping for ActiveSetting remapping
        eventTypeIdToName.put(eventType.getId(), eventType.getName());
        recordEventTypeLabel(eventType);
        return out.writeAndStoreType(
                id -> {
                    var removedFields =
                            ReducedJFRTypes.getRemovedFields(
                                    eventType.getName(), configuration, false);
                    var fields =
                            eventType.getFields().stream()
                                    .filter(e -> !removedFields.contains(e.getName()))
                                    .map(
                                            e -> {
                                                // Remap id field in ActiveSetting/RecordingSetting:
                                                // store event type name instead of numeric class ID
                                                if (e.getName().equals("id")
                                                        && EVENTS_WITH_TYPE_ID_FIELD.contains(
                                                                eventType.getName())) {
                                                    return this
                                                            .<RecordedEvent>
                                                                    createActiveSettingIdField(e);
                                                }
                                                return this.<RecordedEvent>eventFieldToField(
                                                        e, true);
                                            })
                                    .toList();
                    return new StructType<>(
                            id,
                            eventType.getName(),
                            getEventDescription(eventType),
                            (List<Field<RecordedEvent, ?, ?>>) (List) fields,
                            members -> members);
                });
    }

    /**
     * Creates the {@code id} field for {@code jdk.ActiveSetting} / {@code jdk.RecordingSetting}
     * storing the event type name (String) instead of the original numeric class ID. Inflate can
     * then reverse-look up the new class ID by name.
     */
    @SuppressWarnings("unchecked")
    private <T extends RecordedObject> Field<T, ?, ?> createActiveSettingIdField(
            ValueDescriptor field) {
        String description = getDescription(field);
        StringType stringType = getActiveSettingIdStringType();
        Function<T, Object> getter =
                event -> {
                    long classId = ((RecordedEvent) event).getLong("id");
                    // Look up in our running map; fall back to String.valueOf if unknown
                    return eventTypeIdToName.getOrDefault(classId, String.valueOf(classId));
                };
        return new Field<>(
                field.getName(),
                description,
                stringType,
                getter,
                EmbeddingType.INLINE,
                JFRReduction.NONE.ordinal());
    }

    private void writeConfiguration() {
        var t =
                StructReflectionUtil.createStructWithPrimitiveFields(
                        out.getTypeCollection(), Configuration.class);
        out.writeType(t);
        out.writeMessage(t, configuration);
    }

    private void writeUniverse() {
        if (universeType == null) {
            universeType = universe.getStructType(out.getTypeCollection());
            out.writeType(universeType);
        }
        out.writeMessage(universeType, universe);
    }

    // Positional accessors for the high-volume G1HeapRegionTypeChange from==to check, avoiding a
    // per-event pair of slow getString(name) lookups.
    private static final UnsafeRecordedObjectAccessor.FieldAccessor<Object> G1_REGION_FROM =
            UnsafeRecordedObjectAccessor.field("from", null);
    private static final UnsafeRecordedObjectAccessor.FieldAccessor<Object> G1_REGION_TO =
            UnsafeRecordedObjectAccessor.field("to", null);

    private boolean isUnnecessaryEvent(RecordedEvent event) {
        return switch (event.getEventType().getName()) {
            case "jdk.G1HeapRegionTypeChange" ->
                    // from == to
                    Objects.equals(G1_REGION_FROM.get(event), G1_REGION_TO.get(event));
            default -> false;
        };
    }

    /** Checks if the event should be ignored */
    private boolean ignoreEvent(RecordedEvent event) {
        if (configuration.ignoreUnnecessaryEvents()) {
            return isUnnecessaryEvent(event) || deduplication.recordAndCheckIfDuplicate(event);
        }
        return false;
    }

    public void writeConfigurationAndUniverseIfNeeded(long startTimeNanos) {
        if (!wroteConfiguration) {
            writeConfiguration();
            wroteConfiguration = true;
            universe.setStartTimeNanos(startTimeNanos);
            universe.setLastStartTimeNanos(universe.getStartTimeNanos());
            writeUniverse();
        }
    }

    /**
     * Records the source recording's {@code gmtOffset} (milliseconds east of UTC) so it is
     * persisted with the universe and can be re-injected at inflate. Must be called before {@link
     * #writeConfigurationAndUniverseIfNeeded}. {@link Universe#GMT_OFFSET_UNSET} leaves it unset.
     */
    public void setGmtOffsetMillis(long gmtOffsetMillis) {
        universe.setGmtOffsetMillis(gmtOffsetMillis);
    }

    /** Struct types that the source recording writes inline, see {@link #setInlineStructTypes} */
    private Set<String> inlineStructTypes = Set.of();

    /**
     * Sets the struct types that the source recording writes inline instead of into a constant pool
     * (e.g. {@code jdk.types.MetaspaceSizes}), as read by {@link #readChunkInlineStructTypes(Path)}
     * or {@link #currentJVMInlineStructTypes()}. Their condensed type is marked, so inflate writes
     * them inline too: JMC only exposes inline structs as attributes like {@code metaspace:used}.
     * Must be called before the first event.
     */
    public void setInlineStructTypes(Set<String> inlineStructTypes) {
        this.inlineStructTypes = Set.copyOf(inlineStructTypes);
    }

    public void processEvent(RecordedEvent event) {
        if (ignoreEvent(event)) {
            return;
        }
        footerCollector.collect(event);
        writeConfigurationAndUniverseIfNeeded(toNanoSeconds(event.getStartTime()));
        if (out.isClosed()) {
            return;
        }
        var type =
                eventTypeMap.computeIfAbsent(
                        event.getEventType(), this::createAndRegisterEventStructType);
        processFieldTypesToAdd();

        if (eventCombiner.processEvent(event)) {
            return;
        }
        out.writeMessage(type, event);
    }

    /**
     * Writes the {@link StructType} for the event type to the underlying output if it is not
     * already written
     */
    public void writeOutEventTypeIfNeeded(EventType eventType) {
        eventTypeMap.computeIfAbsent(eventType, this::createAndRegisterEventStructType);
    }

    /** Reset deduplication state, call between processing different JFR files */
    public void resetDeduplication() {
        deduplication.reset();
    }

    public void processJFRFile(RecordingFile r) {
        try {
            registerEventTypes(r.readEventTypes());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        while (r.hasMoreEvents()) {
            try {
                processEvent(r.readEvent());
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        close();
    }

    /**
     * Reads the recording start time (nanos since epoch) from the JFR chunk header. The chunk
     * header stores the actual recording start at byte offset 32.
     */
    public static long readChunkStartTimeNanos(Path jfrFile) throws IOException {
        try (var raf = new java.io.RandomAccessFile(jfrFile.toFile(), "r")) {
            raf.seek(32); // skip magic(4) + version(4) + chunkSize(8) + cpOffset(8) + metaOffset(8)
            return raf.readLong();
        }
    }

    /**
     * Reads the source recording's {@code gmtOffset} (milliseconds east of UTC) from the JFR chunk
     * metadata region, so it can be preserved across a condense→inflate roundtrip (otherwise the
     * inflated file loses its timezone and {@code jfr print} renders every timestamp in UTC).
     *
     * <p>The JFR metadata event lives at chunk-header offset 0x18 (byte 24). Its layout mirrors
     * what the JMC writer produces: a LEB128 event size + type id, then the header longs
     * (startTime, duration, metadataId), then a LEB128 string-constant pool, then the element tree.
     * The root element's children include a {@code <region>} element whose {@code gmtOffset} and
     * optional {@code dst} attributes carry the standard offset and daylight-saving adjustment as
     * decimal millisecond strings. This returns their <em>sum</em> (the effective offset {@code jfr
     * print} renders), e.g. {@code 7200000} for CEST (gmtOffset 3600000 + dst 3600000). Returns
     * {@link Universe#GMT_OFFSET_UNSET} if the file has no region gmtOffset or cannot be parsed.
     */
    public static long readChunkGmtOffsetMillis(Path jfrFile) {
        try {
            byte[] data = java.nio.file.Files.readAllBytes(jfrFile);
            if (data.length < 32
                    || data[0] != 'F'
                    || data[1] != 'L'
                    || data[2] != 'R'
                    || data[3] != 0) {
                return Universe.GMT_OFFSET_UNSET;
            }
            long metaOff = readLongRaw(data, 24); // chunk-header metadataOffset
            if (metaOff <= 0 || metaOff >= data.length) {
                return Universe.GMT_OFFSET_UNSET;
            }
            long[] cursor = {metaOff};
            readVarLong(data, cursor); // event size
            readVarLong(data, cursor); // event type id (0 = metadata)
            readVarLong(data, cursor); // startTime
            readVarLong(data, cursor); // duration
            readVarLong(data, cursor); // metadataId
            long stringCount = readVarLong(data, cursor);
            if (stringCount < 0 || stringCount > data.length) {
                return Universe.GMT_OFFSET_UNSET;
            }
            String[] strings = new String[(int) stringCount];
            for (int i = 0; i < stringCount; i++) {
                strings[i] = readMetadataString(data, cursor);
            }
            String gmtOffset = findRegionGmtOffset(data, cursor, strings);
            if (gmtOffset == null) {
                return Universe.GMT_OFFSET_UNSET;
            }
            return Long.parseLong(gmtOffset.trim());
        } catch (RuntimeException | java.io.IOException e) {
            return Universe.GMT_OFFSET_UNSET;
        }
    }

    /**
     * Reads the struct types that the JFR file writes inline instead of into a constant pool, from
     * the metadata of its first chunk: the types of the fields without the {@code constantPool}
     * attribute (e.g. {@code jdk.types.MetaspaceSizes}, {@code jdk.types.VirtualSpace}). Returns an
     * empty set if the metadata can't be read.
     */
    public static Set<String> readChunkInlineStructTypes(Path jfrFile) {
        try (var raf = new java.io.RandomAccessFile(jfrFile.toFile(), "r")) {
            byte[] header = new byte[32];
            if (raf.length() < 32) {
                return Set.of();
            }
            raf.readFully(header);
            if (header[0] != 'F' || header[1] != 'L' || header[2] != 'R' || header[3] != 0) {
                return Set.of();
            }
            long metaOff = readLongRaw(header, 24);
            if (metaOff <= 0 || metaOff >= raf.length()) {
                return Set.of();
            }
            raf.seek(metaOff);
            byte[] sizeBytes = new byte[(int) Math.min(10, raf.length() - metaOff)];
            raf.readFully(sizeBytes);
            long size = readVarLong(sizeBytes, new long[] {0});
            if (size <= 0 || metaOff + size > raf.length() || size > Integer.MAX_VALUE) {
                return Set.of();
            }
            byte[] data = new byte[(int) size];
            raf.seek(metaOff);
            raf.readFully(data);
            return inlineStructTypesFromMetadata(data);
        } catch (RuntimeException | IOException e) {
            return Set.of();
        }
    }

    /**
     * See {@link #readChunkInlineStructTypes(Path)}, {@code data} starts with the metadata event
     */
    static Set<String> inlineStructTypesFromMetadata(byte[] data) throws IOException {
        long[] cursor = {0};
        readVarLong(data, cursor); // event size
        readVarLong(data, cursor); // event type id (0 = metadata)
        readVarLong(data, cursor); // startTime
        readVarLong(data, cursor); // duration
        readVarLong(data, cursor); // metadataId
        long stringCount = readVarLong(data, cursor);
        if (stringCount < 0 || stringCount > data.length) {
            return Set.of();
        }
        String[] strings = new String[(int) stringCount];
        for (int i = 0; i < stringCount; i++) {
            strings[i] = readMetadataString(data, cursor);
        }
        Map<String, String> classNames = new HashMap<>();
        Set<String> inlineIds = new HashSet<>();
        Set<String> pooledIds = new HashSet<>();
        collectFieldClasses(data, cursor, strings, classNames, inlineIds, pooledIds);
        Set<String> result = new HashSet<>();
        for (String id : inlineIds) {
            String name = classNames.get(id);
            if (name != null && !pooledIds.contains(id) && !name.equals("java.lang.String")) {
                result.add(name);
            }
        }
        return result;
    }

    /**
     * Walks the metadata element tree: {@code class} elements map their {@code id} to their {@code
     * name}, {@code field} elements reference the {@code class} id of their type and carry {@code
     * constantPool="true"} if the value is a constant pool reference.
     */
    private static void collectFieldClasses(
            byte[] data,
            long[] cursor,
            String[] strings,
            Map<String, String> classNames,
            Set<String> inlineIds,
            Set<String> pooledIds) {
        String element = metadataString(strings, readVarLong(data, cursor));
        long attrCount = readVarLong(data, cursor);
        Map<String, String> attributes = new HashMap<>();
        for (long i = 0; i < attrCount; i++) {
            String key = metadataString(strings, readVarLong(data, cursor));
            String value = metadataString(strings, readVarLong(data, cursor));
            if (key != null) {
                attributes.put(key, value);
            }
        }
        if ("class".equals(element) && attributes.get("id") != null) {
            classNames.put(attributes.get("id"), attributes.get("name"));
        } else if ("field".equals(element) && attributes.get("class") != null) {
            ("true".equals(attributes.get("constantPool")) ? pooledIds : inlineIds)
                    .add(attributes.get("class"));
        }
        long childCount = readVarLong(data, cursor);
        for (long i = 0; i < childCount; i++) {
            collectFieldClasses(data, cursor, strings, classNames, inlineIds, pooledIds);
        }
    }

    private static @Nullable String metadataString(String[] strings, long index) {
        return index >= 0 && index < strings.length ? strings[(int) index] : null;
    }

    private static volatile @Nullable Set<String> currentJVMInlineStructTypes;

    /**
     * The struct types this JVM's JFR writes inline (see {@link
     * #readChunkInlineStructTypes(Path)}), for recordings without a file, like a {@code
     * RecordingStream}: read from a short, empty recording, once.
     */
    public static Set<String> currentJVMInlineStructTypes() {
        var result = currentJVMInlineStructTypes;
        if (result != null) {
            return result;
        }
        Path tmp = null;
        try (var recording = new jdk.jfr.Recording()) {
            tmp = java.nio.file.Files.createTempFile("cjfr-metadata", ".jfr");
            recording.setToDisk(true);
            recording.start();
            recording.stop();
            recording.dump(tmp);
            result = readChunkInlineStructTypes(tmp);
        } catch (IOException | RuntimeException e) {
            result = Set.of();
        } finally {
            if (tmp != null) {
                try {
                    java.nio.file.Files.deleteIfExists(tmp);
                } catch (IOException ignored) {
                    // best effort
                }
            }
        }
        currentJVMInlineStructTypes = result;
        return result;
    }

    private static long readLongRaw(byte[] data, int offset) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (data[offset + i] & 0xffL);
        }
        return v;
    }

    /** Reads one LEB128 varint (7 bits/byte, little-endian, high bit = continue). */
    private static long readVarLong(byte[] data, long[] cursor) {
        long result = 0;
        int shift = 0;
        int pos = (int) cursor[0];
        while (true) {
            int b = data[pos++] & 0xff;
            result |= (long) (b & 0x7f) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        cursor[0] = pos;
        return result;
    }

    /**
     * Reads a string length and checks that the data can hold it (every character takes at least
     * one byte), so a corrupt length cannot make the reader allocate gigabytes
     */
    private static int checkedMetadataLength(byte[] data, long[] cursor)
            throws java.io.IOException {
        long len = readVarLong(data, cursor);
        if (len < 0 || len > data.length - cursor[0]) {
            throw new java.io.IOException("Corrupt metadata string length: " + len);
        }
        return (int) len;
    }

    /**
     * Reads a single metadata-pool string. JMC encodes an encoding byte then a payload: 0=null,
     * 1=empty, 3=UTF-8 (varint length + bytes), 4=char array (varint length + varint chars),
     * 5=Latin-1 (varint length + bytes).
     */
    private static String readMetadataString(byte[] data, long[] cursor)
            throws java.io.IOException {
        if (cursor[0] < 0 || cursor[0] >= data.length) {
            throw new java.io.IOException("Metadata string beyond the end of the data");
        }
        int enc = data[(int) cursor[0]++] & 0xff;
        switch (enc) {
            case 0:
                return null;
            case 1:
                return "";
            case 3:
                {
                    int len = checkedMetadataLength(data, cursor);
                    int pos = (int) cursor[0];
                    String s = new String(data, pos, len, java.nio.charset.StandardCharsets.UTF_8);
                    cursor[0] = pos + len;
                    return s;
                }
            case 4:
                {
                    int len = checkedMetadataLength(data, cursor);
                    StringBuilder sb = new StringBuilder(len);
                    for (int i = 0; i < len; i++) {
                        sb.append((char) readVarLong(data, cursor));
                    }
                    return sb.toString();
                }
            case 5:
                {
                    int len = checkedMetadataLength(data, cursor);
                    int pos = (int) cursor[0];
                    String s =
                            new String(
                                    data, pos, len, java.nio.charset.StandardCharsets.ISO_8859_1);
                    cursor[0] = pos + len;
                    return s;
                }
            default:
                throw new java.io.IOException("Unknown metadata string encoding: " + enc);
        }
    }

    /**
     * Walks the metadata element tree (each element: nameIdx, attrCount, (keyIdx,valIdx)*,
     * childCount, children*) and returns the {@code region} element's <em>effective</em> UTC offset
     * in milliseconds: {@code gmtOffset + dst}. JFR stores the standard-time offset in {@code
     * gmtOffset} and the daylight-saving adjustment separately in {@code dst}; {@code jfr print}
     * renders wall-clock time as the sum, so a summer recording (e.g. CEST = gmtOffset 3600000 +
     * dst 3600000) must carry the combined 7200000 to render correctly. Returns null if no region
     * carries a gmtOffset.
     */
    private static String findRegionGmtOffset(byte[] data, long[] cursor, String[] strings) {
        long nameIdx = readVarLong(data, cursor);
        long attrCount = readVarLong(data, cursor);
        String gmtOffset = null;
        String dst = null;
        for (long i = 0; i < attrCount; i++) {
            long keyIdx = readVarLong(data, cursor);
            long valIdx = readVarLong(data, cursor);
            if (keyIdx >= 0 && keyIdx < strings.length && valIdx >= 0 && valIdx < strings.length) {
                String key = strings[(int) keyIdx];
                if ("gmtOffset".equals(key)) {
                    gmtOffset = strings[(int) valIdx];
                } else if ("dst".equals(key)) {
                    dst = strings[(int) valIdx];
                }
            }
        }
        String effective = combineOffsetAndDst(gmtOffset, dst);
        long childCount = readVarLong(data, cursor);
        for (long i = 0; i < childCount; i++) {
            String childGmt = findRegionGmtOffset(data, cursor, strings);
            if (childGmt != null && effective == null) {
                effective = childGmt;
            }
        }
        return effective;
    }

    /**
     * Sums the standard {@code gmtOffset} and the daylight-saving {@code dst} (both decimal
     * millisecond strings, dst optional) into the effective offset string that {@code jfr print}
     * renders. Returns null if gmtOffset is absent/unparseable.
     */
    private static String combineOffsetAndDst(String gmtOffset, String dst) {
        if (gmtOffset == null) {
            return null;
        }
        try {
            long total = Long.parseLong(gmtOffset.trim());
            if (dst != null) {
                total += Long.parseLong(dst.trim());
            }
            return Long.toString(total);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Be sure to close the output stream after writing all events */
    public void processJFRFile(Path file) {
        setInlineStructTypes(readChunkInlineStructTypes(file));
        try {
            universe.setGmtOffsetMillis(readChunkGmtOffsetMillis(file));
            writeConfigurationAndUniverseIfNeeded(readChunkStartTimeNanos(file));
        } catch (IOException e) {
            // fall back to first-event start time
        }
        try (var r = new RecordingFile(file)) {
            processJFRFile(r);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        writeConfigurationAndUniverseIfNeeded(defaultStartTimeNanos); // ensure universe is written
        eventCombiner.close();
        var footer =
                footerCollector
                        .build(
                                universe.getStartTimeNanos() / 1000,
                                universe.getDuration().toNanos() / 1000)
                        .withEventTypeLabels(Map.copyOf(eventTypeLabels))
                        .withEventTypeJfrIds(Map.copyOf(recordingEventTypeNameToId));
        out.writeFooter(footer); // closes the compression wrapper, then writes the footer
    }

    public boolean isClosed() {
        return closed.get();
    }

    public long estimateSize() {
        return out.estimateSize();
    }

    /** Predicted on-disk (compressed) size without forcing a flush. */
    public long estimateOnDiskSize() {
        return out.estimateOnDiskSize();
    }

    /** Flush buffered bytes through the compressor so {@link #estimateSize()} is accurate. */
    public void flush() {
        out.flush();
    }

    public Duration getDuration() {
        return universe.getDuration();
    }

    public EventDeduplication getDeduplication() {
        return deduplication;
    }

    /** Total uncompressed (pre-compression) bytes written so far. */
    public long getUncompressedBytes() {
        return out.getUncompressedBytes();
    }

    public CondensedOutputStream getOutputStream() {
        return out;
    }
}
