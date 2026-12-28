package me.bechberger.jfr;

import static me.bechberger.condensed.types.TypeCollection.normalize;
import static me.bechberger.util.TimeUtil.clamp;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.Map.Entry;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jdk.jfr.EventType;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.CondensedOutputStream.OverflowMode;
import me.bechberger.condensed.ReadList;
import me.bechberger.condensed.ReadStruct;
import me.bechberger.condensed.Universe.EmbeddingType;
import me.bechberger.condensed.types.*;
import me.bechberger.condensed.types.ArrayType.WrappedArrayType;
import me.bechberger.condensed.types.StructType.Field;
import me.bechberger.jfr.EventReconstitutor.Reconstitutor;
import me.bechberger.jfr.JFREventCombiner.MapEntry.ArrayValue;
import me.bechberger.jfr.JFREventCombiner.MapEntry.MapValue;
import me.bechberger.jfr.JFREventCombiner.MapEntry.SingleValue;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/** Contains combiners for JFR events to reduce the amount of data written to the stream */
public class JFREventCombiner extends EventCombiner {

    /**
     * A typed field value
     *
     * @param <O> event that this field is part of
     * @param <R> type of the value
     */
    static class MapPartValue<O, R> {
        private final String name;
        private final @Nullable BiFunction<CondensedOutputStream, EventType, CondensedType<R, R>>
                typeCreator;
        private final Function<O, R> getter;

        public MapPartValue(
                String name,
                @Nullable
                        BiFunction<CondensedOutputStream, EventType, CondensedType<R, R>>
                                typeCreator,
                Function<O, R> getter) {
            this.name = name;
            this.typeCreator = typeCreator;
            this.getter = getter;
        }

        public CondensedType<R, ?> createType(CondensedOutputStream out, EventType eventType) {
            if (typeCreator == null) {
                throw new IllegalStateException("No type creator for " + name);
            }
            return typeCreator.apply(out, eventType);
        }

        @Override
        public String toString() {
            return name;
        }

        public R getValue(O object) {
            return getter.apply(object);
        }
    }

    /**
     * Node in the map hierarchy
     *
     * @param <O> event object type
     * @param <V> type of the value of the current node
     */
    public sealed interface MapEntry<O, V> {

        CondensedType<V, ?> createType(CondensedOutputStream out, EventType eventType);

        V defaultValue();

        /** Single value as an entry of a map */
        record SingleValue<O, V>(
                JFREventCombiner.MapPartValue<O, V> val,
                BiFunction<V, V, V> combiner,
                Supplier<V> defaultValueSupplier)
                implements MapEntry<O, V> {

            SingleValue(JFREventCombiner.MapPartValue<O, V> val) {
                this(val, (a, b) -> b, () -> null);
            }

            @Override
            public V defaultValue() {
                return defaultValueSupplier.get();
            }

            @Override
            public <V2 extends V> V insert(V2 valueInMap, O object) {
                return combiner.apply(valueInMap, val.getValue(object));
            }

            @Override
            public CondensedType<V, ?> createType(CondensedOutputStream out, EventType eventType) {
                return val.createType(out, eventType);
            }

            @Override
            public String toString() {
                return "{" + "val=" + val + '}';
            }
        }

        /** Array of values as an entry of a map */
        record ArrayValue<O, V>(MapPartValue<O, V> val, BiFunction<List<V>, V, List<V>> combiner)
                implements MapEntry<O, List<V>> {

            /**
             * Create an array value with a combiner that adds the value to the list
             *
             * @param val value definition
             */
            ArrayValue(MapPartValue<O, V> val) {
                this(
                        val,
                        (a, b) -> {
                            a.add(b);
                            return a;
                        });
            }

            @Override
            public List<V> defaultValue() {
                return new ArrayList<>();
            }

            @Override
            public <V2 extends List<V>> List<V> insert(V2 valueInMap, O object) {
                return combiner.apply(valueInMap, val.getValue(object));
            }

            @Override
            public CondensedType<List<V>, ?> createType(
                    CondensedOutputStream out, EventType eventType) {
                return out.writeAndStoreType(
                        id ->
                                new ArrayType<>(
                                        id,
                                        val.toString() + "[]",
                                        "",
                                        val.createType(out, eventType)));
            }
        }

        /** Map of values as an entry of a map, represented as a list of (key, value) tuples */
        record MapValue<O, K, V>(
                MapPartValue<O, ? extends K> key,
                MapEntry<O, V> value,
                Function<Map<K, V>, List<Entry<K, V>>> mapToList,
                EmbeddingType keyEmbedding)
                implements MapEntry<O, Map<K, V>> {

            MapValue(
                    MapPartValue<O, ? extends K> key,
                    MapEntry<O, V> value,
                    Function<Map<K, V>, List<Entry<K, V>>> mapToList) {
                this(key, value, mapToList, EmbeddingType.INLINE);
            }

            MapValue(MapPartValue<O, ? extends K> key, MapEntry<O, V> value) {
                this(key, value, map -> new ArrayList<>(map.entrySet()), EmbeddingType.INLINE);
            }

            /**
             * Store the map key by reference so repeated keys (e.g. a small fixed vocabulary of
             * phase names) cost a varint index into a per-type cache instead of being serialized in
             * full every time.
             */
            MapValue<O, K, V> withKeyByReference() {
                return new MapValue<>(key, value, mapToList, EmbeddingType.REFERENCE);
            }

            @Override
            public Map<K, V> defaultValue() {
                return new HashMap<>();
            }

            @Override
            public <V2 extends Map<K, V>> V2 insert(V2 map, O object) {
                var keyValue = key.getValue(object);
                if (!map.containsKey(keyValue)) {
                    map.put(keyValue, value.insert(value.defaultValue(), object));
                } else {
                    var oldValue = map.get(keyValue);
                    V newValue = value.insert(oldValue, object);
                    if (newValue != oldValue) {
                        map.put(keyValue, newValue);
                    }
                }
                return map;
            }

            @Override
            @SuppressWarnings("unchecked")
            public CondensedType<Map<K, V>, ?> createType(
                    CondensedOutputStream out, EventType eventType) {
                // a map type is essentially a list of key-value pairs
                StructType<Map.Entry<K, V>, Object> pairType =
                        out.writeAndStoreType(
                                id ->
                                        new StructType<>(
                                                id,
                                                "{" + key.toString() + "," + value.toString() + "}",
                                                List.of(
                                                        new Field<>(
                                                                "key",
                                                                "",
                                                                (CondensedType<?, Object>)
                                                                        key.createType(
                                                                                out, eventType),
                                                                Entry::getKey,
                                                                keyEmbedding),
                                                        new Field<>(
                                                                "value",
                                                                "",
                                                                (CondensedType<?, Object>)
                                                                        value.createType(
                                                                                out, eventType),
                                                                Entry::getValue))));
                return out.writeAndStoreType(
                        id -> new WrappedArrayType<>(new ArrayType<>(id, pairType), mapToList));
            }

            @Override
            public String toString() {
                return "{" + "key=" + key + ", value=" + value + '}';
            }
        }

        /**
         * Insert the object into the map
         *
         * @param valueInMap value that is already in the map
         * @param object object to get the value from
         * @return new value to insert into the map
         */
        <V2 extends V> V insert(V2 valueInMap, O object);
    }

    /** Implementations have to implement the type of their underlying value */
    public sealed interface DefinedObject<O> {
        /** Insert the object into the map */
        void insert(O object);
    }

    /** Root of the {@link MapValue} hierarchy with the associated map */
    static final class DefinedMap<O> extends AbstractMap<Object, Object>
            implements DefinedObject<O> {

        private final MapValue<O, ?, ?> valueDefinition;
        private final Map<?, ?> map = new HashMap<>();

        public DefinedMap(MapValue<O, ?, ?> valueDefinition) {
            this.valueDefinition = valueDefinition;
        }

        public DefinedMap(MapValue<O, ?, ?> valueDefinition, O initial) {
            this(valueDefinition);
            insert(initial);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        public void insert(O object) {
            valueDefinition.insert((Map) map, object);
        }

        public Map<?, ?> getMap() {
            return map;
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public @NotNull Set<Entry<Object, Object>> entrySet() {
            return (Set<Entry<Object, Object>>) (Set) map.entrySet();
        }
    }

    /**
     * Root of the {@link ArrayValue} hierarchy with the associated list
     *
     * @param <O> type of the object that is inserted
     */
    static final class DefinedArray<O> extends AbstractList<Object> implements DefinedObject<O> {

        private final ArrayValue<O, ?> valueDefinition;
        private final List<?> list = new ArrayList<>();

        public DefinedArray(ArrayValue<O, ?> valueDefinition) {
            this.valueDefinition = valueDefinition;
        }

        public DefinedArray(ArrayValue<O, ?> valueDefinition, O initial) {
            this(valueDefinition);
            insert(initial);
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        @Override
        public void insert(O object) {
            valueDefinition.insert((List) list, object);
        }

        @Override
        public Object get(int index) {
            return list.get(index);
        }

        @Override
        public int size() {
            return list.size();
        }
    }

    public interface JFRObjectState {
        Instant startTime();

        DefinedObject<RecordedEvent> map();
    }

    /**
     * A combiner of JFR events, that combines events according to a {@link MapValue} hierarchy
     *
     * @param <T> type of the token that is used to identify the state
     * @param <S> type of the state
     */
    public abstract static class AbstractCombiner<T, S extends JFRObjectState>
            implements Combiner<T, S> {

        final String typeName;
        final Configuration configuration;
        final BasicJFRWriter basicJFRWriter;
        private final MapEntry<RecordedEvent, ?> valueDefinition;
        private final String topLevelFieldName;

        public AbstractCombiner(
                String typeName,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                MapEntry<RecordedEvent, ?> valueDefinition) {
            this(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    getDefaultFieldName(valueDefinition),
                    valueDefinition);
        }

        private static String getDefaultFieldName(MapEntry<?, ?> valueDefinition) {
            if (valueDefinition instanceof MapEntry.SingleValue<?, ?>) {
                return ((SingleValue<?, ?>) valueDefinition).val.name;
            } else if (valueDefinition instanceof MapEntry.ArrayValue<?, ?>) {
                return ((ArrayValue<?, ?>) valueDefinition).val.name;
            } else if (valueDefinition instanceof MapEntry.MapValue<?, ?, ?>) {
                return ((MapValue<?, ?, ?>) valueDefinition).key.name;
            } else {
                throw new IllegalArgumentException(
                        "Unknown value definition type " + valueDefinition);
            }
        }

        /**
         * @param typeName name of the combined event type
         */
        public AbstractCombiner(
                String typeName,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                String topLevelFieldName,
                MapEntry<RecordedEvent, ?> valueDefinition) {
            this.typeName = typeName;
            this.configuration = configuration;
            this.basicJFRWriter = basicJFRWriter;
            this.valueDefinition = valueDefinition;
            this.topLevelFieldName = topLevelFieldName;
        }

        public Instant getStartTimestamp(S state) {
            return state.startTime();
        }

        public List<Field<S, ?, ?>> getAdditionalFields(EventType eventType) {
            return List.of();
        }

        @Override
        @SuppressWarnings({"rawtypes", "unchecked"})
        public StructType<S, ?> createCombinedStateType(
                CondensedOutputStream out, EventType eventType) {

            List<Field<S, ?, ?>> fields =
                    new ArrayList<>(
                            List.of(
                                    new Field<>(
                                            "startTime",
                                            basicJFRWriter.getDescription(
                                                    eventType.getField("startTime")),
                                            (CondensedType<Instant, Instant>)
                                                    basicJFRWriter.getTypeCached(
                                                            eventType.getField("startTime")),
                                            this::getStartTimestamp,
                                            EmbeddingType.INLINE,
                                            JFRReduction.TIMESTAMP_REDUCTION.ordinal()),
                                    new Field<S, Object, Object>(
                                            topLevelFieldName,
                                            eventType.getField(topLevelFieldName) != null
                                                    ? basicJFRWriter.getDescription(
                                                            eventType.getField(topLevelFieldName))
                                                    : "",
                                            (CondensedType)
                                                    valueDefinition.createType(out, eventType),
                                            JFRObjectState::map)));
            fields.addAll(getAdditionalFields(eventType));

            String eventDesc = basicJFRWriter.getEventDescription(eventType);
            return out.writeAndStoreType(
                    id -> new StructType<>(id, typeName, eventDesc, fields, r -> (S) r));
        }

        @Override
        public void combine(T token, S state, RecordedEvent event) {
            state.map().insert(event);
        }

        @SuppressWarnings("unchecked")
        public <D extends MapEntry<RecordedEvent, ?>> D getValueDefinition() {
            return (D) valueDefinition;
        }
    }

    /** Construct a typed valued event from it's fields */
    public abstract static class EventBuilder<E, S extends EventBuilder<E, S>> {
        private final ReadStruct combinedReadEvent;
        private final String eventTypeName;
        private final Map<String, Object> map;

        public EventBuilder(ReadStruct combinedReadEvent, String eventTypeName) {
            this.eventTypeName = eventTypeName;
            this.combinedReadEvent = combinedReadEvent;
            this.map = new HashMap<>();
            this.map.put("startTime", combinedReadEvent.get("startTime"));
        }

        @SuppressWarnings("unchecked")
        private S thisBuilder() {
            return (S) this;
        }

        protected ReadStruct getCombinedReadEvent() {
            return combinedReadEvent;
        }

        public S put(String field, Object value) {
            // Convert Long nanosecond values back to Duration for duration fields
            // so that ViewCommand JSON and WritingJFRReader handle them consistently
            if (field.equals("duration") && value instanceof Number n) {
                value = Duration.ofNanos(n.longValue());
            }
            map.put(field, normalize(value));
            return thisBuilder();
        }

        public S put(String keyField, String valueField, Map.Entry<?, ?> value) {
            put(keyField, value.getKey());
            put(valueField, value.getValue());
            return thisBuilder();
        }

        public S put(String field1, Object value1, String field2, Object value2) {
            put(field1, value1);
            put(field2, value2);
            return thisBuilder();
        }

        public S put(
                String field1,
                Object value1,
                String field2,
                Object value2,
                String field3,
                Object value3) {
            put(field1, value1);
            put(field2, value2);
            put(field3, value3);
            return thisBuilder();
        }

        public S put(
                String field1,
                Object value1,
                String field2,
                Object value2,
                String field3,
                Object value3,
                String field4,
                Object value4) {
            put(field1, value1);
            put(field2, value2);
            put(field3, value3);
            put(field4, value4);
            return thisBuilder();
        }

        /**
         * Put a value from the combined event into the map
         *
         * @param field field name in both the combined event and the result event
         */
        public S put(String field) {
            put(field, combinedReadEvent.get(field));
            return thisBuilder();
        }

        /**
         * Add standard fields (duration, stackTrace and eventThread) if they are missing and are
         * present in the result event type. If the combined event does not contain one of the
         * fields, then set its value to 0/null
         */
        public S addStandardFieldsIfNeeded() {
            for (var fieldName : List.of("duration", "stackTrace", "eventThread")) {
                if (!map.containsKey(fieldName)) {
                    if (combinedReadEvent.hasField(fieldName)) {
                        map.put(fieldName, combinedReadEvent.get(fieldName));
                    } else if (fieldName.equals("duration")) {
                        map.put(fieldName, Duration.ZERO);
                    } else {
                        map.put(fieldName, null);
                    }
                }
            }
            return thisBuilder();
        }

        public abstract E build();

        /**
         * Create a fresh builder of the same concrete type but with a different event type name.
         */
        public abstract EventBuilder<E, ?> newBuilderWithTypeName(String newTypeName);

        public String getEventTypeName() {
            return eventTypeName;
        }

        Map<String, Object> getMap() {
            return map;
        }

        @SuppressWarnings("unchecked")
        StructType<?, ReadStruct> checkType(CondensedType<?, ?> condensedType) {
            if (condensedType == null) {
                throw new IllegalArgumentException("Type " + eventTypeName + " not found");
            }
            var missingFields =
                    ((StructType<?, ?>) condensedType)
                            .getFields().stream()
                                    .map(Field::name)
                                    .filter(f -> !getMap().containsKey(f))
                                    .toList();
            if (!missingFields.isEmpty()) {
                if (missingFields.contains("duration")
                        || missingFields.contains("stackTrace")
                        || missingFields.contains("eventThread")) {
                    throw new IllegalArgumentException(
                            "Fields "
                                    + missingFields
                                    + " are missing in reconstitued event "
                                    + eventTypeName
                                    + " maybe call addStandardFieldsIfNeeded() before build()");
                }
                throw new IllegalArgumentException(
                        "Fields "
                                + missingFields
                                + " are missing in reconstitued event "
                                + eventTypeName);
            }
            return (StructType<?, ReadStruct>) condensedType;
        }
    }

    /** A reconstitutor of JFR events, the inverse of {@link JFREventCombiner.AbstractCombiner} */
    public abstract static class AbstractReconstitutor<C extends Combiner<?, ?>> {

        private final String eventTypeName;

        /**
         * Creates a new instance
         *
         * @param eventTypeName type name of the resulting event
         */
        public AbstractReconstitutor(String eventTypeName) {
            this.eventTypeName = eventTypeName;
            if (eventTypeName.contains(".combined.")) {
                throw new AssertionError(
                        "Don't use the combined event type name here, try "
                                + eventTypeName.replace(".combined.", "."));
            }
        }

        public String getEventTypeName() {
            return eventTypeName;
        }

        public List<String> getEventTypeNames() {
            return List.of(eventTypeName);
        }

        public Reconstitutor<C, ReadStruct> createReadStructReconstitutor(
                TypeCollection typeCollection) {
            return new Reconstitutor<>() {
                @Override
                public List<String> getEventTypeNames() {
                    return List.of(eventTypeName);
                }

                @Override
                public List<ReadStruct> reconstitute(
                        StructType<?, ?> resultEventType, ReadStruct combinedReadEvent) {
                    return AbstractReconstitutor.this.reconstitute(
                            resultEventType,
                            combinedReadEvent,
                            new ReadStructEventBuilder(
                                    combinedReadEvent, eventTypeName, typeCollection));
                }
            };
        }

        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            return List.of();
        }

        /**
         * State that spans the combined events of one inflation session (for reconstitutors that
         * replay running values), null for stateless reconstitutors. Reconstitutors are shared
         * between sessions, so the state must not live in them.
         */
        public @Nullable Object createSessionState() {
            return null;
        }

        /** As {@link #reconstitute(StructType, ReadStruct, EventBuilder)} with the session state */
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder,
                @Nullable Object sessionState) {
            return reconstitute(resultEventType, combinedReadEvent, builder);
        }

        /** Construct a ReadStruct event from it's fields */
        public static class ReadStructEventBuilder
                extends EventBuilder<ReadStruct, ReadStructEventBuilder> {

            private final TypeCollection typeCollection;

            public ReadStructEventBuilder(
                    ReadStruct combinedReadEvent,
                    String eventTypeName,
                    TypeCollection typeCollection) {
                super(combinedReadEvent, eventTypeName);
                this.typeCollection = typeCollection;
            }

            @Override
            public ReadStruct build() {
                var condensedType = typeCollection.getTypeOrNull(getEventTypeName());
                return new ReadStruct(checkType(condensedType), new HashMap<>(getMap()));
            }

            @Override
            public EventBuilder<ReadStruct, ?> newBuilderWithTypeName(String newTypeName) {
                return new ReadStructEventBuilder(
                        getCombinedReadEvent(), newTypeName, typeCollection);
            }
        }
    }

    /** The observations stored for one key: a list of them, or one value */
    static List<Object> observations(@Nullable Object value) {
        if (value instanceof ReadList<?> list) {
            return new ArrayList<Object>(list);
        }
        return java.util.Collections.singletonList(value);
    }

    record GCIdToken(long gcId) {}

    record GCIdState(Instant startTime, long gcId, JFREventCombiner.DefinedMap<RecordedEvent> map)
            implements JFREventCombiner.JFRObjectState {}

    /** GC id based combiner */
    abstract static class GCIdBasedCombiner
            extends JFREventCombiner.AbstractCombiner<GCIdToken, GCIdState> {

        public GCIdBasedCombiner(
                String typeName,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                MapValue<RecordedEvent, ?, ?> valueDefinition) {
            super(typeName, configuration, basicJFRWriter, valueDefinition);
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<Field<GCIdState, ?, ?>> getAdditionalFields(EventType eventType) {
            return List.of(
                    new Field<>(
                            "gcId",
                            "",
                            (CondensedType<Long, Long>)
                                    basicJFRWriter.getTypeCached(eventType.getField("gcId")),
                            s -> s.gcId));
        }

        @Override
        public GCIdState createInitialState(GCIdToken token, RecordedEvent event) {
            var state = new DefinedMap<>(getValueDefinition(), event);
            return new GCIdState(event.getStartTime(), token.gcId(), state);
        }

        @Override
        public GCIdToken createToken(RecordedEvent event) {
            return new GCIdToken(event.getLong("gcId"));
        }
    }

    /**
     * Combines TLAB allocation events by the next GC id and object class.
     *
     * <p>This is intentionally lossy with respect to eventThread/stackTrace and exact timestamps,
     * matching the behavior of the existing ObjectAllocationSample combiner.
     */
    static class BasicObjectAllocationCombiner
            extends AbstractCombiner<ObjectAllocationSampleToken, ObjectAllocationSampleState> {

        private final GCIdPerTimestamp gcIdPerTimestamp;

        public BasicObjectAllocationCombiner(
                String typeName,
                boolean hasTLABSize,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                GCIdPerTimestamp gcIdPerTimestamp) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration, hasTLABSize));
            this.gcIdPerTimestamp = gcIdPerTimestamp;
        }

        @Override
        public void combine(
                ObjectAllocationSampleToken token,
                ObjectAllocationSampleState state,
                RecordedEvent event) {
            state.updateEndTimestamp(event.getStartTime());
            super.combine(token, state, event);
        }

        @Override
        public Instant getStartTimestamp(ObjectAllocationSampleState state) {
            return state.endTimestamp;
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<Field<ObjectAllocationSampleState, ?, ?>> getAdditionalFields(
                EventType eventType) {
            return List.of(
                    new Field<>(
                            "nextGCId",
                            "",
                            TypeCollection.getDefaultTypeInstance(VarIntType.SPECIFIED_TYPE),
                            s -> s.nextGCId),
                    new Field<>(
                            "endTime",
                            "",
                            (CondensedType<Instant, Instant>)
                                    basicJFRWriter.getTypeCached(eventType.getField("startTime")),
                            s -> s.endTimestamp,
                            EmbeddingType.INLINE,
                            JFRReduction.TIMESTAMP_REDUCTION.ordinal()));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration, boolean hasTLABSize) {
            BiFunction<CondensedOutputStream, EventType, CondensedType<Object, Object>>
                    allocationSizeCreator =
                            (out, eventType) ->
                                    (CondensedType<Object, Object>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("allocationSize"));

            MapEntry<RecordedEvent, Object> allocationSizeValue =
                    configuration.sumObjectSizes()
                            ? new SingleValue<RecordedEvent, Object>(
                                    new MapPartValue<>(
                                            "allocationSize",
                                            allocationSizeCreator,
                                            e -> e.getLong("allocationSize")),
                                    (a, b) -> (long) a + (long) b,
                                    () -> 0L)
                            : (MapEntry<RecordedEvent, Object>)
                                    (MapEntry)
                                            new ArrayValue<RecordedEvent, Object>(
                                                    new MapPartValue<>(
                                                            "allocationSize",
                                                            allocationSizeCreator,
                                                            e -> e.getLong("allocationSize")));

            MapEntry<RecordedEvent, ?> values;
            if (hasTLABSize) {
                values =
                        (MapEntry)
                                new MapValue<>(
                                        new MapPartValue<>(
                                                "tlabSize",
                                                (out, eventType) ->
                                                        (CondensedType<Object, Object>)
                                                                basicJFRWriter.getTypeCached(
                                                                        eventType.getField(
                                                                                "tlabSize")),
                                                e -> e.getLong("tlabSize")),
                                        allocationSizeValue);
            } else {
                values = allocationSizeValue;
            }

            return new MapValue<>(
                    new MapPartValue<>(
                            "objectClass",
                            (out, eventType) ->
                                    (CondensedType<RecordedClass, RecordedClass>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("objectClass")),
                            e -> e.getClass("objectClass")),
                    values);
        }

        @Override
        public ObjectAllocationSampleState createInitialState(
                ObjectAllocationSampleToken token, RecordedEvent event) {
            var state = new DefinedMap<>(getValueDefinition(), event);
            return new ObjectAllocationSampleState(token.nextGCId(), state, event.getStartTime());
        }

        @Override
        public ObjectAllocationSampleToken createToken(RecordedEvent event) {
            return new ObjectAllocationSampleToken(
                    gcIdPerTimestamp.getClosestGCId(event.getStartTime()));
        }
    }

    static class BasicObjectAllocationReconstitutor
            extends AbstractReconstitutor<BasicObjectAllocationCombiner> {

        public BasicObjectAllocationReconstitutor(String eventTypeName) {
            super(eventTypeName);
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.addStandardFieldsIfNeeded();
            boolean hasTLABSize = resultEventType.hasField("tlabSize");

            return combinedReadEvent.asMapEntryList("objectClass").stream()
                    .flatMap(
                            classEntry -> {
                                builder.put("objectClass", classEntry.getKey());

                                if (!hasTLABSize) {
                                    var value = classEntry.getValue();
                                    if (value instanceof ReadList<?> sizes) {
                                        return sizes.stream()
                                                .map(
                                                        size ->
                                                                builder.put("allocationSize", size)
                                                                        .build());
                                    }
                                    return Stream.of(builder.put("allocationSize", value).build());
                                }

                                ReadList<?> tlabEntries = (ReadList<?>) classEntry.getValue();
                                return tlabEntries.asMapEntryList().stream()
                                        .flatMap(
                                                tlabEntry -> {
                                                    builder.put("tlabSize", tlabEntry.getKey());
                                                    var value = tlabEntry.getValue();
                                                    if (value instanceof ReadList<?> sizes) {
                                                        return sizes.stream()
                                                                .map(
                                                                        size ->
                                                                                builder.put(
                                                                                                "allocationSize",
                                                                                                size)
                                                                                        .build());
                                                    }
                                                    return Stream.of(
                                                            builder.put("allocationSize", value)
                                                                    .build());
                                                });
                            })
                    .toList();
        }
    }

    /**
     * Groups by object class and tenured-age and, for jdk.PromoteObjectInNewPLAB, by plabSize as
     * well, so plabSize is preserved losslessly (jdk.PromoteObjectOutsidePLAB has no plabSize
     * field). The per-event eventThread is preserved losslessly as an inner grouping key (each GC
     * worker thread gets its own bucket of object sizes).
     */
    static class PromoteObjectCombiner extends GCIdBasedCombiner {

        public PromoteObjectCombiner(
                String typeName,
                boolean hasPlabSize,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration, hasPlabSize));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration, boolean hasPlabSize) {

            // class of object -> (tenured ? 64 : 0) + tenuring age -> [plabSize ->] eventThread ->
            // (array of sizes or summed size). The optional plabSize level (only for
            // jdk.PromoteObjectInNewPLAB) keeps plabSize lossless while still grouping; the
            // eventThread level keeps the promoting GC worker thread lossless.

            BiFunction<CondensedOutputStream, EventType, CondensedType<Object, Object>>
                    objectSizeCreator =
                            (out, eventType) ->
                                    (CondensedType<Object, Object>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("objectSize"));
            JFREventCombiner.MapEntry<RecordedEvent, Object> objectsMapValue =
                    configuration.sumObjectSizes()
                            ? new SingleValue<RecordedEvent, Object>(
                                    new JFREventCombiner.MapPartValue<>(
                                            "objectSize",
                                            objectSizeCreator,
                                            e -> e.getLong("objectSize")),
                                    (a, b) -> (long) a + (long) b,
                                    () -> 0L)
                            : (MapEntry<RecordedEvent, Object>)
                                    (MapEntry)
                                            new ArrayValue<RecordedEvent, Object>(
                                                    new MapPartValue<>(
                                                            "objectSize",
                                                            objectSizeCreator,
                                                            e -> e.getLong("objectSize")));

            // Wrap the object sizes in an eventThread-keyed map so each promoting GC worker thread
            // gets its own bucket and roundtrips exactly. Keyed by reference (a small fixed set of
            // GC worker threads repeats across every gcId).
            MapEntry<RecordedEvent, Object> objectsByThread =
                    (MapEntry<RecordedEvent, Object>)
                            (MapEntry)
                                    new MapValue<>(
                                                    new MapPartValue<RecordedEvent, Object>(
                                                            "eventThread",
                                                            (out, eventType) ->
                                                                    (CondensedType<Object, Object>)
                                                                            basicJFRWriter
                                                                                    .getTypeCached(
                                                                                            eventType
                                                                                                    .getField(
                                                                                                            "eventThread")),
                                                            RecordedEvent::getThread),
                                                    objectsMapValue)
                                            .withKeyByReference();

            // Wrap in a plabSize-keyed map so each distinct plabSize gets its own bucket and
            // roundtrips exactly (PromoteObjectInNewPLAB only; OutsidePLAB has no such field).
            // In sumObjectSizes mode we're already lossy, so quantize plabSize to the nearest
            // lower power-of-2 before using it as a key. This collapses ~5000 unique adaptive
            // PLAB sizes into ≤11 buckets (1KB–1MB range) while still telling you order of
            // magnitude — far cheaper to store than 5000 distinct map keys.
            MapEntry<RecordedEvent, ?> afterAge =
                    hasPlabSize
                            ? (MapEntry)
                                    new MapValue<>(
                                            new MapPartValue<RecordedEvent, Object>(
                                                    "plabSize",
                                                    (out, eventType) ->
                                                            (CondensedType<Object, Object>)
                                                                    basicJFRWriter.getTypeCached(
                                                                            eventType.getField(
                                                                                    "plabSize")),
                                                    e -> {
                                                        long raw = e.getLong("plabSize");
                                                        return configuration.sumObjectSizes()
                                                                ? Long.highestOneBit(
                                                                        Math.max(raw, 1L))
                                                                : raw;
                                                    }),
                                            objectsByThread)
                            : objectsByThread;

            MapPartValue<RecordedEvent, Long> tenuredAndAgeKey =
                    new MapPartValue<>(
                            "tenuredAndAge",
                            (out, eventType) ->
                                    out.writeAndStoreType(
                                            mid ->
                                                    new IntType(
                                                            mid,
                                                            "tenuredAndAge",
                                                            "",
                                                            1,
                                                            false,
                                                            OverflowMode.ERROR)),
                            e -> (e.getBoolean("tenured") ? 64 : 0) + e.getLong("tenuringAge"));

            return new MapValue<RecordedEvent, Object, Object>(
                    new MapPartValue<>(
                            "objectClass",
                            (out, eventType) ->
                                    (CondensedType<RecordedClass, RecordedClass>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("objectClass")),
                            e -> e.getClass("objectClass")),
                    (MapValue)
                            new MapValue<RecordedEvent, Long, Object>(
                                    tenuredAndAgeKey, (MapEntry<RecordedEvent, Object>) afterAge));
        }
    }

    static class PromoteObjectReconstitutor extends AbstractReconstitutor<PromoteObjectCombiner> {

        public PromoteObjectReconstitutor(String combinedEventTypeName) {
            super(combinedEventTypeName);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.addStandardFieldsIfNeeded().put("gcId");
            boolean hasPlabSize = resultEventType.hasField("plabSize");
            return combinedReadEvent.asMapEntryList("objectClass").stream()
                    .flatMap(
                            e -> {
                                builder.put("objectClass", e.getKey());
                                return ((ReadList<?>) e.getValue())
                                        .asMapEntryList().stream()
                                                .flatMap(
                                                        tae -> {
                                                            var tenAndAge = (long) tae.getKey();
                                                            var tenured = tenAndAge >= 64;
                                                            var tenuringAge = tenAndAge % 64;
                                                            builder.put("tenured", tenured);
                                                            builder.put("tenuringAge", tenuringAge);
                                                            if (!hasPlabSize) {
                                                                return emitByThreadOrSizes(
                                                                        builder, tae.getValue());
                                                            }
                                                            return ((ReadList<?>) tae.getValue())
                                                                    .asMapEntryList().stream()
                                                                            .flatMap(
                                                                                    pe -> {
                                                                                        builder.put(
                                                                                                "plabSize",
                                                                                                pe
                                                                                                        .getKey());
                                                                                        return emitByThreadOrSizes(
                                                                                                builder,
                                                                                                pe
                                                                                                        .getValue());
                                                                                    });
                                                        });
                            })
                    .toList();
        }

        /**
         * New format wraps object sizes in an eventThread-keyed map (thread -> sizes). Old format
         * (pre-eventThread fix) stores the sizes directly. Detect a map-pair list and, if present,
         * emit per thread; otherwise fall back to {@link #emitObjectSizes}.
         */
        @SuppressWarnings("unchecked")
        private static <E> Stream<E> emitByThreadOrSizes(EventBuilder<E, ?> builder, Object value) {
            if (value instanceof ReadList<?> list
                    && !list.isEmpty()
                    && list.get(0) instanceof Map<?, ?> pair
                    && pair.containsKey("key")
                    && pair.containsKey("value")) {
                return ((ReadList<?>) value)
                        .asMapEntryList().stream()
                                .flatMap(
                                        te -> {
                                            builder.put("eventThread", te.getKey());
                                            return emitObjectSizes(builder, te.getValue());
                                        });
            }
            return emitObjectSizes(builder, value);
        }

        /** Emits one event per objectSize (single summed value or an array of sizes). */
        @SuppressWarnings("unchecked")
        private static <E> Stream<E> emitObjectSizes(EventBuilder<E, ?> builder, Object sizes) {
            if (sizes instanceof Long) {
                return Stream.of(builder.put("objectSize", sizes).build());
            }
            return ((ReadList<Long>) sizes).stream().map(s -> builder.put("objectSize", s).build());
        }
    }

    /**
     * Merges the per-age jdk.TenuringDistribution events of one GC.
     *
     * <p>With nanosecond timestamps (lossless) every age additionally stores its start time as a
     * zigzag varint delta (ns) relative to the first event, so inflate restores the exact times
     * (format version 3). Other configurations write the size only (unchanged layout).
     */
    static class TenuringDistributionCombiner extends GCIdBasedCombiner {

        /** Start time of the first event of the GC that is currently being combined. */
        private final Instant[] firstStart;

        public TenuringDistributionCombiner(
                String typeName, Configuration configuration, BasicJFRWriter basicJFRWriter) {
            this(typeName, configuration, basicJFRWriter, new Instant[1]);
        }

        private TenuringDistributionCombiner(
                String typeName,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                Instant[] firstStart) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration, firstStart));
            this.firstStart = firstStart;
        }

        static boolean storesStartTimes(Configuration configuration) {
            return configuration.timeStampTicksPerSecond() >= 1_000_000_000L;
        }

        @Override
        public GCIdState createInitialState(GCIdToken token, RecordedEvent event) {
            firstStart[0] = event.getStartTime();
            return super.createInitialState(token, event);
        }

        @Override
        public void combine(GCIdToken token, GCIdState state, RecordedEvent event) {
            firstStart[0] = state.startTime();
            super.combine(token, state, event);
        }

        static long zigzag(long v) {
            return (v << 1) ^ (v >> 63);
        }

        static long unzigzag(long v) {
            return (v >>> 1) ^ -(v & 1);
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration, Instant[] firstStart) {

            // age -> distribution size

            BiFunction<CondensedOutputStream, EventType, CondensedType<Long, Long>>
                    objectSizeCreator =
                            (out, eventType) ->
                                    (CondensedType<Long, Long>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("size"));
            MapPartValue<RecordedEvent, Long> ageKey =
                    new MapPartValue<>(
                            "age",
                            (out, eventType) -> out.writeAndStoreType(VarIntType::new),
                            e -> e.getLong("age"));
            if (!storesStartTimes(configuration)) {
                return new MapValue<>(
                        ageKey,
                        new SingleValue<>(
                                new MapPartValue<>(
                                        "size", objectSizeCreator, e -> e.getLong("size")),
                                Long::sum,
                                () -> 0L),
                        map ->
                                configuration.ignoreZeroSizedTenuredAges()
                                        ? map.entrySet().stream()
                                                .filter(e -> e.getValue() != 0L)
                                                .toList()
                                        : new ArrayList<>(map.entrySet()));
            }
            // value: long[]{size, zigzag(start - firstStart in ns)}
            MapPartValue<RecordedEvent, long[]> sizeAndDelta =
                    new MapPartValue<RecordedEvent, long[]>(
                            "ageEntry",
                            (out, eventType) -> {
                                CondensedType<Long, Long> sizeType =
                                        objectSizeCreator.apply(out, eventType);
                                CondensedType<Long, Long> deltaType =
                                        out.writeAndStoreType(VarIntType::new);
                                return (CondensedType)
                                        out.writeAndStoreType(
                                                id ->
                                                        new StructType<long[], ReadStruct>(
                                                                id,
                                                                "TenuringAgeEntry",
                                                                List.of(
                                                                        new Field<
                                                                                long[], Long, Long>(
                                                                                "size", "",
                                                                                sizeType,
                                                                                v -> v[0]),
                                                                        new Field<
                                                                                long[], Long, Long>(
                                                                                "startDelta",
                                                                                "",
                                                                                deltaType,
                                                                                v -> v[1]))));
                            },
                            e ->
                                    new long[] {
                                        e.getLong("size"),
                                        zigzag(
                                                java.time.temporal.ChronoUnit.NANOS.between(
                                                        firstStart[0], e.getStartTime()))
                                    });
            // every observation of an age (a GC id can report an age more than once, at different
            // times) is kept: a list of (size, start delta) per age
            return new MapValue<RecordedEvent, Long, List<long[]>>(
                    ageKey,
                    new ArrayValue<RecordedEvent, long[]>(sizeAndDelta),
                    map ->
                            configuration.ignoreZeroSizedTenuredAges()
                                    ? map.entrySet().stream()
                                            .filter(
                                                    e ->
                                                            e.getValue().stream()
                                                                    .anyMatch(v -> v[0] != 0L))
                                            .toList()
                                    : new ArrayList<>(map.entrySet()));
        }
    }

    static class TenuringDistributionReconstitutor
            extends AbstractReconstitutor<TenuringDistributionCombiner> {

        public TenuringDistributionReconstitutor() {
            super("jdk.TenuringDistribution");
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            Instant first = combinedReadEvent.getInstant("startTime");
            return combinedReadEvent.<Object, Object>asMapEntryList("age").stream()
                    .flatMap(
                            e ->
                                    observations(e.getValue()).stream()
                                            .map(
                                                    value -> {
                                                        builder.put("age", e.getKey());
                                                        // lossy: the sizes of the age summed;
                                                        // nanosecond timestamps: the size and the
                                                        // start delta of every observation
                                                        if (value instanceof ReadStruct s) {
                                                            builder.put("size", s.get("size"));
                                                            long delta =
                                                                    TenuringDistributionCombiner
                                                                            .unzigzag(
                                                                                    ((Number)
                                                                                                    s
                                                                                                            .get(
                                                                                                                    "startDelta"))
                                                                                            .longValue());
                                                            builder.put(
                                                                    "startTime",
                                                                    first.plusNanos(delta));
                                                        } else {
                                                            builder.put("size", value);
                                                        }
                                                        return builder.build();
                                                    }))
                    .toList();
        }
    }

    /** Combines per GC id, preserving the per-phase eventThread losslessly. */
    static class GCPhasePauseLevelCombiner extends GCIdBasedCombiner {

        public GCPhasePauseLevelCombiner(
                String typeName, Configuration configuration, BasicJFRWriter basicJFRWriter) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration) {

            // phase name -> [{startTime, duration}, ...]

            var phaseEntry =
                    new MapPartValue<RecordedEvent, RecordedEvent>(
                            "phaseEntry",
                            (out, eventType) ->
                                    (CondensedType)
                                            basicJFRWriter
                                                    .getOutputStream()
                                                    .writeAndStoreType(
                                                            id -> {
                                                                List<Field<RecordedEvent, ?, ?>>
                                                                        fields = new ArrayList<>();
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "startTime"),
                                                                                        true));
                                                                fields.add(
                                                                        new Field<>(
                                                                                "duration",
                                                                                "",
                                                                                basicJFRWriter
                                                                                        .getDurationType(),
                                                                                e ->
                                                                                        clamp(
                                                                                                        e
                                                                                                                .getDuration())
                                                                                                .toNanos()));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "eventThread"),
                                                                                        true));
                                                                return new StructType<
                                                                        RecordedEvent, ReadStruct>(
                                                                        id, "GCPhaseEntry", fields);
                                                            }),
                            e -> e);

            return new MapValue<>(
                    new MapPartValue<>(
                            "name",
                            (out, eventType) ->
                                    (CondensedType<String, String>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("name")),
                            e -> e.getString("name")),
                    new ArrayValue<>(phaseEntry),
                    map ->
                            configuration.ignoreTooShortGCPauses()
                                    ? map.entrySet().stream()
                                            .filter(
                                                    e ->
                                                            e.getValue().stream()
                                                                    .anyMatch(
                                                                            d ->
                                                                                    d
                                                                                                    instanceof
                                                                                                    RecordedEvent
                                                                                            && !basicJFRWriter
                                                                                                    .isEffectivelyZeroDuration(
                                                                                                            clamp(
                                                                                                                            ((RecordedEvent)
                                                                                                                                            d)
                                                                                                                                    .getDuration())
                                                                                                                    .toNanos())))
                                            .toList()
                                    : new ArrayList<>(map.entrySet()));
        }
    }

    static class GCPhasePauseLevelReconstitutor
            extends AbstractReconstitutor<JFREventCombiner.GCPhasePauseLevelCombiner> {
        public GCPhasePauseLevelReconstitutor(String eventTypeName) {
            super(eventTypeName);
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            return combinedReadEvent.asMapEntryList("name").stream()
                    .flatMap(
                            e -> {
                                Object value = e.getValue();
                                // Handle both old format (single duration Long / List<Long>) and
                                // new format (List<ReadStruct {startTime, duration}>).
                                if (value instanceof List<?> entries) {
                                    return entries.stream()
                                            .map(
                                                    entry -> {
                                                        if (entry
                                                                instanceof ReadStruct phaseEntry) {
                                                            builder.put("name", e.getKey())
                                                                    .put(
                                                                            "startTime",
                                                                            phaseEntry.get(
                                                                                    "startTime"))
                                                                    .put(
                                                                            "duration",
                                                                            phaseEntry.get(
                                                                                    "duration"));
                                                            // a null thread must reset the
                                                            // builder, not keep the last one
                                                            builder.put(
                                                                    "eventThread",
                                                                    phaseEntry.get("eventThread"));
                                                            return builder.build();
                                                        }
                                                        return builder.put("name", e.getKey())
                                                                .put("duration", entry)
                                                                .build();
                                                    });
                                }
                                return java.util.stream.Stream.of(
                                        builder.put("name", e.getKey())
                                                .put("duration", value)
                                                .build());
                            })
                    .toList();
        }
    }

    /** Combines per GC id */
    static class GCPhaseParallelCombiner extends GCIdBasedCombiner {

        public GCPhaseParallelCombiner(Configuration configuration, BasicJFRWriter basicJFRWriter) {
            super(
                    "jdk.combined.GCPhaseParallel",
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration) {

            if (configuration.aggregateGCPhaseParallelStats()) {
                // Aggregate mode: name -> {count, sumDuration, minDuration, maxDuration}
                // long[]{count=0, sum=1, min=2, max=3} as a 4-element struct.
                // Initial value for a single event: [1, dur, dur, dur]
                // Combiner: add count, sum; take min/max.
                var statsPartValue =
                        new MapPartValue<RecordedEvent, long[]>(
                                "phaseStats",
                                (out, eventType) ->
                                        (CondensedType)
                                                out.writeAndStoreType(
                                                        id ->
                                                                new StructType<long[], ReadStruct>(
                                                                        id,
                                                                        "GCPhaseStats",
                                                                        List.of(
                                                                                new Field<>(
                                                                                        "count",
                                                                                        "",
                                                                                        out
                                                                                                .writeAndStoreType(
                                                                                                        VarIntType
                                                                                                                ::new),
                                                                                        a -> a[0]),
                                                                                new Field<>(
                                                                                        "sumDuration",
                                                                                        "",
                                                                                        (CondensedType<
                                                                                                        Long,
                                                                                                        Long>)
                                                                                                basicJFRWriter
                                                                                                        .getTypeCached(
                                                                                                                eventType
                                                                                                                        .getField(
                                                                                                                                "duration")),
                                                                                        a -> a[1]),
                                                                                new Field<>(
                                                                                        "minDuration",
                                                                                        "",
                                                                                        (CondensedType<
                                                                                                        Long,
                                                                                                        Long>)
                                                                                                basicJFRWriter
                                                                                                        .getTypeCached(
                                                                                                                eventType
                                                                                                                        .getField(
                                                                                                                                "duration")),
                                                                                        a -> a[2]),
                                                                                new Field<>(
                                                                                        "maxDuration",
                                                                                        "",
                                                                                        (CondensedType<
                                                                                                        Long,
                                                                                                        Long>)
                                                                                                basicJFRWriter
                                                                                                        .getTypeCached(
                                                                                                                eventType
                                                                                                                        .getField(
                                                                                                                                "duration")),
                                                                                        a ->
                                                                                                a[
                                                                                                        3])))),
                                e -> {
                                    long dur = e.getDuration().toNanos();
                                    return new long[] {1L, dur, dur, dur};
                                });
                return new MapValue<>(
                                new MapPartValue<>(
                                        "name",
                                        (out, eventType) ->
                                                (CondensedType<String, String>)
                                                        basicJFRWriter.getTypeCached(
                                                                eventType.getField("name")),
                                        e -> e.getString("name")),
                                new SingleValue<>(
                                        statsPartValue,
                                        (a, b) -> {
                                            if (a == null) return b;
                                            a[0] += b[0];
                                            a[1] += b[1];
                                            a[2] = Math.min(a[2], b[2]);
                                            a[3] = Math.max(a[3], b[3]);
                                            return a;
                                        },
                                        () -> null),
                                map -> new ArrayList<>(map.entrySet()))
                        .withKeyByReference();
            }

            // Default mode: name -> array of {[startTime,] [eventThread,] gcWorkerId, duration}
            // In reduced mode the per-worker eventThread and startTime are dropped.
            boolean dropThread = configuration.dropGCWorkerThreadFromGCPhaseParallel();
            boolean dropStartTime = configuration.dropStartTimeFromGCPhaseParallelEntries();
            // spotless:off
            var gcWorkerDuration = new MapPartValue<RecordedEvent, RecordedEvent>(
                    "gcworkerDuration",
                    (out, eventType) -> (CondensedType) basicJFRWriter.getOutputStream().writeAndStoreType(id -> {
                        List<StructType.Field<RecordedEvent, ?, ?>> fields = new ArrayList<>();
                        if (!dropStartTime) {
                            fields.add(basicJFRWriter.eventFieldToField(eventType.getField("startTime"), true));
                        }
                        if (!dropThread) {
                            fields.add(basicJFRWriter.eventFieldToField(eventType.getField("eventThread"), true));
                        }
                        fields.add(basicJFRWriter.eventFieldToField(eventType.getField("gcWorkerId"), true));
                        fields.add(basicJFRWriter.eventFieldToField(eventType.getField("duration"), false));
                        return new StructType<RecordedEvent, ReadStruct>(id, "GCWorker", fields);
                    }),
                    e -> e);
            // spotless:on
            return new MapValue<>(
                            new MapPartValue<>(
                                    "name",
                                    (out, eventType) ->
                                            (CondensedType<String, String>)
                                                    basicJFRWriter.getTypeCached(
                                                            eventType.getField("name")),
                                    e -> e.getString("name")),
                            new ArrayValue<>(gcWorkerDuration),
                            map -> new ArrayList<>(map.entrySet()))
                    .withKeyByReference();
        }
    }

    static class GCPhaseParallelReconstitutor
            extends AbstractReconstitutor<JFREventCombiner.GCPhaseParallelCombiner> {
        public GCPhaseParallelReconstitutor() {
            super("jdk.GCPhaseParallel");
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            return combinedReadEvent.asMapEntryList("name").stream()
                    .flatMap(
                            e -> {
                                Object value = e.getValue();
                                if (value instanceof ReadStruct stats
                                        && stats.get("sumDuration") != null) {
                                    // Aggregate stats format: one synthetic event per (gcId, name)
                                    // with duration = sumDuration, gcWorkerId = 0.
                                    builder.put("name", e.getKey())
                                            .put("gcWorkerId", 0)
                                            .put("duration", stats.get("sumDuration"));
                                    return Stream.of(builder.build());
                                } else if (value instanceof List<?> structs) {
                                    // Array format (lossless/default)
                                    return structs.stream()
                                            .map(
                                                    s -> {
                                                        ReadStruct struct = (ReadStruct) s;
                                                        builder.put("name", e.getKey())
                                                                .put(
                                                                        "gcWorkerId",
                                                                        struct.get("gcWorkerId"))
                                                                .put(
                                                                        "duration",
                                                                        struct.get("duration"));
                                                        Object startTime = struct.get("startTime");
                                                        if (startTime != null) {
                                                            builder.put("startTime", startTime);
                                                        }
                                                        // a null thread must reset the builder
                                                        builder.put(
                                                                "eventThread",
                                                                struct.get("eventThread"));
                                                        return builder.build();
                                                    });
                                } else {
                                    // Old single-struct format (backward compat)
                                    ReadStruct struct = (ReadStruct) value;
                                    builder.put("name", e.getKey())
                                            .put("gcWorkerId", struct.get("gcWorkerId"))
                                            .put("duration", struct.get("duration"));
                                    Object startTime = struct.get("startTime");
                                    if (startTime != null) {
                                        builder.put("startTime", startTime);
                                    }
                                    builder.put("eventThread", struct.get("eventThread"));
                                    return Stream.of(builder.build());
                                }
                            })
                    .toList();
        }
    }

    record ObjectAllocationSampleToken(long nextGCId) {}

    static final class ObjectAllocationSampleState implements JFRObjectState {
        final long nextGCId;
        final DefinedMap<RecordedEvent> map;
        final Instant startTime;
        Instant endTimestamp;

        ObjectAllocationSampleState(
                long nextGCId, DefinedMap<RecordedEvent> map, Instant startTimestamp) {
            this.nextGCId = nextGCId;
            this.map = map;
            this.startTime = startTimestamp;
            this.endTimestamp = startTimestamp;
        }

        @Override
        public DefinedMap<RecordedEvent> map() {
            return map;
        }

        public void updateEndTimestamp(Instant endTimestamp) {
            this.endTimestamp =
                    endTimestamp.compareTo(this.endTimestamp) > 0
                            ? endTimestamp
                            : this.endTimestamp;
        }

        @Override
        public String toString() {
            return "ObjectAllocationSampleState["
                    + "nextGCId="
                    + nextGCId
                    + ", "
                    + "map="
                    + map
                    + ", "
                    + "startTimestamp="
                    + startTime
                    + ']';
        }

        @Override
        public Instant startTime() {
            return startTime;
        }
    }

    /** Throws away the TLAB size and the thread id if available */
    static class ObjectAllocationSampleCombiner
            extends AbstractCombiner<ObjectAllocationSampleToken, ObjectAllocationSampleState> {
        private final GCIdPerTimestamp gcIdPerTimestamp;
        private final boolean losslessMode;

        public ObjectAllocationSampleCombiner(
                String typeName,
                boolean losslessMode,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                GCIdPerTimestamp gcIdPerTimestamp) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration, losslessMode));
            this.gcIdPerTimestamp = gcIdPerTimestamp;
            this.losslessMode = losslessMode;
        }

        @Override
        public void combine(
                ObjectAllocationSampleToken token,
                ObjectAllocationSampleState state,
                RecordedEvent event) {
            state.updateEndTimestamp(event.getStartTime());
            super.combine(token, state, event);
        }

        @Override
        public Instant getStartTimestamp(ObjectAllocationSampleState state) {
            return state.endTimestamp;
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<Field<ObjectAllocationSampleState, ?, ?>> getAdditionalFields(
                EventType eventType) {
            return List.of(
                    new Field<>(
                            "nextGCId",
                            "",
                            TypeCollection.getDefaultTypeInstance(VarIntType.SPECIFIED_TYPE),
                            s -> s.nextGCId),
                    new Field<>(
                            "endTime",
                            "",
                            (CondensedType<Instant, Instant>)
                                    basicJFRWriter.getTypeCached(eventType.getField("startTime")),
                            s -> s.endTimestamp,
                            EmbeddingType.INLINE,
                            JFRReduction.TIMESTAMP_REDUCTION.ordinal()));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration, boolean losslessMode) {

            BiFunction<CondensedOutputStream, EventType, CondensedType<Object, Object>>
                    weightCreator =
                            (out, eventType) ->
                                    (CondensedType<Object, Object>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("weight"));

            // In lossless mode: objectClass -> stackTrace -> eventThread -> [weights]
            // In lossy mode:    objectClass -> (sum or [weights])
            MapEntry<RecordedEvent, Object> leafValue =
                    configuration.sumObjectSizes()
                            ? new SingleValue<RecordedEvent, Object>(
                                    new MapPartValue<>(
                                            "objectSize", weightCreator, e -> e.getLong("weight")),
                                    (a, b) -> (long) a + (long) b,
                                    () -> 0L)
                            : (MapEntry<RecordedEvent, Object>)
                                    (MapEntry)
                                            new ArrayValue<RecordedEvent, Object>(
                                                    new MapPartValue<>(
                                                            "weight",
                                                            weightCreator,
                                                            e -> e.getLong("weight")));

            if (losslessMode) {
                // Wrap leaf weights in an eventThread-keyed map so thread info is preserved.
                // Keyed by reference — thread objects repeat across GC cycles.
                MapEntry<RecordedEvent, Object> threadToWeights =
                        (MapEntry<RecordedEvent, Object>)
                                (MapEntry)
                                        new MapValue<>(
                                                        new MapPartValue<RecordedEvent, Object>(
                                                                "eventThread",
                                                                (out, eventType) ->
                                                                        (CondensedType<
                                                                                        Object,
                                                                                        Object>)
                                                                                basicJFRWriter
                                                                                        .getTypeCached(
                                                                                                eventType
                                                                                                        .getField(
                                                                                                                "eventThread")),
                                                                RecordedEvent::getThread),
                                                        leafValue)
                                                .withKeyByReference();

                // Insert a stackTrace grouping level between objectClass and thread-weights.
                // Events with the same (objectClass, stackTrace, eventThread) are grouped —
                // their weights form an array.
                MapEntry<RecordedEvent, Object> stackToThreadWeights =
                        (MapEntry<RecordedEvent, Object>)
                                (MapEntry)
                                        new MapValue<>(
                                                        new MapPartValue<RecordedEvent, Object>(
                                                                "stackTrace",
                                                                (out, eventType) ->
                                                                        (CondensedType<
                                                                                        Object,
                                                                                        Object>)
                                                                                basicJFRWriter
                                                                                        .getTypeCached(
                                                                                                eventType
                                                                                                        .getField(
                                                                                                                "stackTrace")),
                                                                e -> e.getValue("stackTrace")),
                                                        threadToWeights)
                                                .withKeyByReference();

                return new MapValue<RecordedEvent, Object, Object>(
                        new MapPartValue<>(
                                "objectClass",
                                (out, eventType) ->
                                        (CondensedType<RecordedClass, RecordedClass>)
                                                basicJFRWriter.getTypeCached(
                                                        eventType.getField("objectClass")),
                                e -> e.getClass("objectClass")),
                        stackToThreadWeights);
            }

            return new MapValue<RecordedEvent, Object, Object>(
                    new MapPartValue<>(
                            "objectClass",
                            (out, eventType) ->
                                    (CondensedType<RecordedClass, RecordedClass>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("objectClass")),
                            e -> e.getClass("objectClass")),
                    leafValue);
        }

        @Override
        public ObjectAllocationSampleState createInitialState(
                ObjectAllocationSampleToken token, RecordedEvent event) {
            var state = new DefinedMap<>(getValueDefinition(), event);
            return new ObjectAllocationSampleState(token.nextGCId(), state, event.getStartTime());
        }

        @Override
        public ObjectAllocationSampleToken createToken(RecordedEvent event) {
            return new ObjectAllocationSampleToken(
                    gcIdPerTimestamp.getClosestGCId(event.getStartTime()));
        }
    }

    static class ObjectAllocationSampleReconstitutor
            extends AbstractReconstitutor<ObjectAllocationSampleCombiner> {

        public ObjectAllocationSampleReconstitutor() {
            super("jdk.ObjectAllocationSample");
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("endTime").addStandardFieldsIfNeeded();
            String typeName = combinedReadEvent.getType().getName();
            boolean hasEventThreadLevel =
                    typeName.equals("jdk.combined.ObjectAllocationSampleLosslessV2");
            boolean hasStackTraceLevel =
                    hasEventThreadLevel
                            || typeName.equals("jdk.combined.ObjectAllocationSampleLossless");

            return combinedReadEvent.asMapEntryList("objectClass").stream()
                    .flatMap(
                            entry -> {
                                var objectClass = entry.getKey();
                                if (hasStackTraceLevel) {
                                    // V1/V2 lossless: objectClass -> [{key:stackTrace, value:...}]
                                    return ((ReadList<?>) entry.getValue())
                                            .stream()
                                                    .flatMap(
                                                            item -> {
                                                                @SuppressWarnings("unchecked")
                                                                var pair =
                                                                        (Map<Object, Object>) item;
                                                                var stackTrace = pair.get("key");
                                                                // a null stack trace must
                                                                // reset the builder
                                                                builder.put(
                                                                        "objectClass",
                                                                        objectClass,
                                                                        "stackTrace",
                                                                        stackTrace);
                                                                Object threadOrWeights =
                                                                        pair.get("value");
                                                                if (hasEventThreadLevel) {
                                                                    // V2: value is
                                                                    // [{key:eventThread,
                                                                    // value:[weights]}]
                                                                    return ((ReadList<?>)
                                                                                    threadOrWeights)
                                                                                    .asMapEntryList()
                                                                                    .stream()
                                                                                    .flatMap(
                                                                                            te -> {
                                                                                                var
                                                                                                        thread =
                                                                                                                te
                                                                                                                        .getKey();
                                                                                                builder
                                                                                                        .put(
                                                                                                                "eventThread",
                                                                                                                thread);
                                                                                                return emitWeights(
                                                                                                        builder,
                                                                                                        te
                                                                                                                .getValue());
                                                                                            });
                                                                }
                                                                return emitWeights(
                                                                        builder, threadOrWeights);
                                                            });
                                }
                                // lossy format: objectClass -> weight or [weights]
                                builder.put("objectClass", objectClass);
                                return emitWeights(builder, entry.getValue());
                            })
                    .toList();
        }

        @SuppressWarnings("unchecked")
        private static <E> Stream<E> emitWeights(EventBuilder<E, ?> builder, Object value) {
            if (value instanceof ReadList<?> weights) {
                return ((ReadList<Long>) weights)
                        .stream().map(w -> builder.put("weight", w).build());
            }
            return Stream.of(builder.put("weight", value).build());
        }
    }

    /** Combines GCReferenceStatistics per GC id: gcId -> type -> {startTime, count} */
    static class GCReferenceStatisticsCombiner extends GCIdBasedCombiner {

        public GCReferenceStatisticsCombiner(
                String typeName, Configuration configuration, BasicJFRWriter basicJFRWriter) {
            super(typeName, configuration, basicJFRWriter, createValueDefinition(basicJFRWriter));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter) {
            var refEntry =
                    new MapPartValue<RecordedEvent, RecordedEvent>(
                            "refEntry",
                            (out, eventType) ->
                                    (CondensedType)
                                            basicJFRWriter
                                                    .getOutputStream()
                                                    .writeAndStoreType(
                                                            id -> {
                                                                List<Field<RecordedEvent, ?, ?>>
                                                                        fields = new ArrayList<>();
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "startTime"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "count"),
                                                                                        true));
                                                                return new StructType<
                                                                        RecordedEvent, ReadStruct>(
                                                                        id, "GCRefEntry", fields);
                                                            }),
                            e -> e);
            return new MapValue<>(
                    new MapPartValue<>(
                            "type",
                            (out, eventType) ->
                                    (CondensedType<String, String>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("type")),
                            e -> e.getString("type")),
                    new ArrayValue<>(refEntry),
                    map -> new ArrayList<>(map.entrySet()));
        }
    }

    static class GCReferenceStatisticsReconstitutor
            extends AbstractReconstitutor<GCReferenceStatisticsCombiner> {
        public GCReferenceStatisticsReconstitutor() {
            super("jdk.GCReferenceStatistics");
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            return combinedReadEvent.asMapEntryList("type").stream()
                    .flatMap(
                            e ->
                                    observations(e.getValue()).stream()
                                            .map(
                                                    value -> {
                                                        builder.put("type", e.getKey());
                                                        if (value instanceof ReadStruct refEntry) {
                                                            Object startTime =
                                                                    refEntry.get("startTime");
                                                            if (startTime != null) {
                                                                builder.put("startTime", startTime);
                                                            }
                                                            builder.put(
                                                                    "count", refEntry.get("count"));
                                                        } else {
                                                            builder.put("count", value);
                                                        }
                                                        return builder.build();
                                                    }))
                    .toList();
        }
    }

    /**
     * Combines ZStatisticsCounter and ZStatisticsSampler by next GC id and statistic id.
     *
     * <p>The full value history is retained per id as an array of entries.
     */
    static class ZStatisticsCombiner
            extends AbstractCombiner<ObjectAllocationSampleToken, ObjectAllocationSampleState> {

        private final GCIdPerTimestamp gcIdPerTimestamp;

        public ZStatisticsCombiner(
                String typeName,
                Configuration configuration,
                BasicJFRWriter basicJFRWriter,
                GCIdPerTimestamp gcIdPerTimestamp) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration));
            this.gcIdPerTimestamp = gcIdPerTimestamp;
        }

        @Override
        public void combine(
                ObjectAllocationSampleToken token,
                ObjectAllocationSampleState state,
                RecordedEvent event) {
            state.updateEndTimestamp(event.getStartTime());
            super.combine(token, state, event);
        }

        @Override
        public Instant getStartTimestamp(ObjectAllocationSampleState state) {
            return state.endTimestamp;
        }

        @Override
        @SuppressWarnings("unchecked")
        public List<Field<ObjectAllocationSampleState, ?, ?>> getAdditionalFields(
                EventType eventType) {
            return List.of(
                    new Field<>(
                            "nextGCId",
                            "",
                            TypeCollection.getDefaultTypeInstance(VarIntType.SPECIFIED_TYPE),
                            s -> s.nextGCId),
                    new Field<>(
                            "endTime",
                            "",
                            (CondensedType<Instant, Instant>)
                                    basicJFRWriter.getTypeCached(eventType.getField("startTime")),
                            s -> s.endTimestamp,
                            EmbeddingType.INLINE,
                            JFRReduction.TIMESTAMP_REDUCTION.ordinal()));
        }

        @SuppressWarnings({"rawtypes", "unchecked"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration) {
            // The `value` field of ZStatisticsCounter/Sampler is (near-)cumulative: within one
            // statistic id, each event's value is almost always the previous value plus the
            // event's `increment` (samplers have no increment, so just the previous value). We
            // therefore store `value` as a signed residual = value - prevValue - increment
            // instead of the raw magnitude; ~99.7% of residuals are 0 (one varint byte). This is
            // exact/lossless — the reconstitutor rebuilds value = prevValue + increment + residual
            // by replaying the entries in the same serialized order. The per-id running value is
            // held in this map, captured by the residual getter; getters run at serialization
            // time in the same per-id sequence the reconstitutor replays, so the round-trip is
            // self-consistent regardless of gcId grouping.
            Map<String, Long> prevValueById = new HashMap<>();
            var statisticEntry =
                    new MapPartValue<RecordedEvent, RecordedEvent>(
                            "statisticEntry",
                            (out, eventType) ->
                                    (CondensedType)
                                            basicJFRWriter
                                                    .getOutputStream()
                                                    .writeAndStoreType(
                                                            id -> {
                                                                List<Field<RecordedEvent, ?, ?>>
                                                                        fields = new ArrayList<>();
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "startTime"),
                                                                                        true));
                                                                var durationField =
                                                                        eventType.getField(
                                                                                "duration");
                                                                if (durationField != null) {
                                                                    fields.add(
                                                                            basicJFRWriter
                                                                                    .eventFieldToField(
                                                                                            durationField,
                                                                                            true));
                                                                }
                                                                var eventThreadField =
                                                                        eventType.getField(
                                                                                "eventThread");
                                                                if (eventThreadField != null) {
                                                                    fields.add(
                                                                            basicJFRWriter
                                                                                    .eventFieldToField(
                                                                                            eventThreadField,
                                                                                            true));
                                                                }
                                                                boolean hasIncrement =
                                                                        eventType.getField(
                                                                                        "increment")
                                                                                != null;
                                                                if (hasIncrement) {
                                                                    fields.add(
                                                                            basicJFRWriter
                                                                                    .eventFieldToField(
                                                                                            eventType
                                                                                                    .getField(
                                                                                                            "increment"),
                                                                                            true));
                                                                }
                                                                fields.add(
                                                                        new Field<
                                                                                RecordedEvent,
                                                                                Long,
                                                                                Long>(
                                                                                "value",
                                                                                "",
                                                                                out
                                                                                        .writeAndStoreType(
                                                                                                VarIntType
                                                                                                        ::new),
                                                                                event -> {
                                                                                    String statId =
                                                                                            event
                                                                                                    .getString(
                                                                                                            "id");
                                                                                    long value =
                                                                                            event
                                                                                                    .getLong(
                                                                                                            "value");
                                                                                    long increment =
                                                                                            hasIncrement
                                                                                                    ? event
                                                                                                            .getLong(
                                                                                                                    "increment")
                                                                                                    : 0L;
                                                                                    long prev =
                                                                                            prevValueById
                                                                                                    .getOrDefault(
                                                                                                            statId,
                                                                                                            0L);
                                                                                    prevValueById
                                                                                            .put(
                                                                                                    statId,
                                                                                                    value);
                                                                                    return value
                                                                                            - prev
                                                                                            - increment;
                                                                                }));
                                                                return new StructType<
                                                                        RecordedEvent, ReadStruct>(
                                                                        id,
                                                                        "ZStatisticsEntry",
                                                                        fields);
                                                            }),
                            e -> e);

            return new MapValue<>(
                    new MapPartValue<>(
                            "id",
                            (out, eventType) ->
                                    (CondensedType<String, String>)
                                            basicJFRWriter.getTypeCached(eventType.getField("id")),
                            e -> e.getString("id")),
                    new ArrayValue<>(statisticEntry));
        }

        @Override
        public ObjectAllocationSampleState createInitialState(
                ObjectAllocationSampleToken token, RecordedEvent event) {
            var state = new DefinedMap<>(getValueDefinition(), event);
            return new ObjectAllocationSampleState(token.nextGCId(), state, event.getStartTime());
        }

        @Override
        public ObjectAllocationSampleToken createToken(RecordedEvent event) {
            return new ObjectAllocationSampleToken(
                    gcIdPerTimestamp.getClosestGCId(event.getStartTime()));
        }
    }

    static class ZStatisticsReconstitutor extends AbstractReconstitutor<ZStatisticsCombiner> {

        // Running value per statistic id, mirroring the writer's residual encoding (see
        // ZStatisticsCombiner.createValueDefinition). `value` is stored as a signed residual
        // = value - prevValue - increment; we rebuild value = prevValue + increment + residual,
        // replaying entries in the same serialized order the writer produced them.
        //
        // This state must persist across reconstitute() calls *within one recording* (the writer's
        // per-combiner running value spans gcId-grouped combined events) but must be FRESH for each
        // recording. Reconstitutor instances are shared for the whole JVM (static `recons` map), so
        // the state can NOT live on the instance — that leaks the last value of one inflate into
        // the
        // next. Instead we allocate a fresh map per reconstitution session
        // (createReadStructReconstitutor is called once per CondensedInputStream) and thread it
        // through reconstitute().
        public ZStatisticsReconstitutor(String eventTypeName) {
            super(eventTypeName);
        }

        @Override
        public @Nullable Object createSessionState() {
            return new HashMap<Object, Long>();
        }

        @Override
        @SuppressWarnings("unchecked")
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder,
                @Nullable Object sessionState) {
            return reconstituteWithState(
                    resultEventType,
                    combinedReadEvent,
                    builder,
                    (Map<Object, Long>) Objects.requireNonNull(sessionState));
        }

        @Override
        public Reconstitutor<ZStatisticsCombiner, ReadStruct> createReadStructReconstitutor(
                TypeCollection typeCollection) {
            Map<Object, Long> prevValueById = new HashMap<>();
            String typeName = getEventTypeName();
            return new Reconstitutor<>() {
                @Override
                public List<String> getEventTypeNames() {
                    return List.of(typeName);
                }

                @Override
                public List<ReadStruct> reconstitute(
                        StructType<?, ?> resultEventType, ReadStruct combinedReadEvent) {
                    return reconstituteWithState(
                            resultEventType,
                            combinedReadEvent,
                            new ReadStructEventBuilder(combinedReadEvent, typeName, typeCollection),
                            prevValueById);
                }
            };
        }

        private <E> List<E> reconstituteWithState(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder,
                Map<Object, Long> prevValueById) {
            return combinedReadEvent.asMapEntryList("id").stream()
                    .flatMap(
                            idEntry -> {
                                Object id = idEntry.getKey();
                                ReadList<?> entries = (ReadList<?>) idEntry.getValue();
                                return entries.stream()
                                        .map(
                                                entry -> {
                                                    ReadStruct data = (ReadStruct) entry;
                                                    builder.put("startTime", data.get("startTime"));
                                                    if (data.hasField("duration")) {
                                                        builder.put(
                                                                "duration", data.get("duration"));
                                                    }
                                                    builder.put("id", id);
                                                    if (resultEventType.hasField("eventThread")) {
                                                        builder.put(
                                                                "eventThread",
                                                                data.hasField("eventThread")
                                                                        ? data.get("eventThread")
                                                                        : null);
                                                    }
                                                    long increment = 0L;
                                                    if (resultEventType.hasField("increment")) {
                                                        Object inc = data.get("increment");
                                                        increment =
                                                                inc == null
                                                                        ? 0L
                                                                        : ((Number) inc)
                                                                                .longValue();
                                                        builder.put("increment", inc);
                                                    }
                                                    long residual =
                                                            ((Number) data.get("value"))
                                                                    .longValue();
                                                    long prev = prevValueById.getOrDefault(id, 0L);
                                                    long value = prev + increment + residual;
                                                    prevValueById.put(id, value);
                                                    builder.put("value", value);
                                                    builder.addStandardFieldsIfNeeded();
                                                    return builder.build();
                                                });
                            })
                    .toList();
        }
    }

    /**
     * Combines ObjectCount (or ObjectCountAfterGC) per GC id: gcId -> objectClass -> (count,
     * totalSize) struct
     */
    static class ObjectCountCombiner extends GCIdBasedCombiner {

        public ObjectCountCombiner(
                String typeName, Configuration configuration, BasicJFRWriter basicJFRWriter) {
            super(typeName, configuration, basicJFRWriter, createValueDefinition(basicJFRWriter));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter) {
            // every row of an object class is kept (a GC id can report a class more than once, at
            // different times and from different threads): start time, thread, count, total size
            var countAndSize =
                    new MapPartValue<RecordedEvent, RecordedEvent>(
                            "countAndSize",
                            (out, eventType) ->
                                    (CondensedType)
                                            basicJFRWriter
                                                    .getOutputStream()
                                                    .writeAndStoreType(
                                                            id -> {
                                                                List<Field<RecordedEvent, ?, ?>>
                                                                        fields = new ArrayList<>();
                                                                for (String name :
                                                                        List.of(
                                                                                "startTime",
                                                                                "eventThread",
                                                                                "count",
                                                                                "totalSize")) {
                                                                    if (eventType.getField(name)
                                                                            != null) {
                                                                        fields.add(
                                                                                basicJFRWriter
                                                                                        .eventFieldToField(
                                                                                                eventType
                                                                                                        .getField(
                                                                                                                name),
                                                                                                true));
                                                                    }
                                                                }
                                                                return new StructType<
                                                                        RecordedEvent, ReadStruct>(
                                                                        id,
                                                                        "ObjectCountData",
                                                                        fields);
                                                            }),
                            e -> e);
            return new MapValue<>(
                    new MapPartValue<>(
                            "objectClass",
                            (out, eventType) ->
                                    (CondensedType<Object, Object>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("objectClass")),
                            e -> e.getValue("objectClass")),
                    new ArrayValue<>(countAndSize),
                    map -> new ArrayList<>(map.entrySet()));
        }
    }

    static class ObjectCountReconstitutor extends AbstractReconstitutor<ObjectCountCombiner> {

        public ObjectCountReconstitutor(String eventTypeName) {
            super(eventTypeName);
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            return combinedReadEvent.asMapEntryList("objectClass").stream()
                    .flatMap(
                            e ->
                                    observations(e.getValue()).stream()
                                            .map(
                                                    value -> {
                                                        ReadStruct data = (ReadStruct) value;
                                                        builder.put("objectClass", e.getKey());
                                                        if (data.get("startTime") != null) {
                                                            builder.put(
                                                                    "startTime",
                                                                    data.get("startTime"));
                                                        }
                                                        // a row without a thread has none, it
                                                        // does not get the previous row's
                                                        builder.put(
                                                                "eventThread",
                                                                data.hasField("eventThread")
                                                                        ? data.get("eventThread")
                                                                        : null);
                                                        return builder.put(
                                                                        "count", data.get("count"))
                                                                .put(
                                                                        "totalSize",
                                                                        data.get("totalSize"))
                                                                .build();
                                                    }))
                    .toList();
        }
    }

    /**
     * Combines MetaspaceChunkFreeListSummary per GC id: gcId -> (when + metadataType) -> struct of
     * all chunk fields
     */
    static class MetaspaceChunkFreeListSummaryCombiner extends GCIdBasedCombiner {

        public MetaspaceChunkFreeListSummaryCombiner(
                String typeName, Configuration configuration, BasicJFRWriter basicJFRWriter) {
            super(
                    typeName,
                    configuration,
                    basicJFRWriter,
                    createValueDefinition(basicJFRWriter, configuration));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter, Configuration configuration) {
            var chunkData =
                    new MapPartValue<RecordedEvent, RecordedEvent>(
                            "chunkData",
                            (out, eventType) ->
                                    (CondensedType)
                                            basicJFRWriter
                                                    .getOutputStream()
                                                    .writeAndStoreType(
                                                            id -> {
                                                                List<Field<RecordedEvent, ?, ?>>
                                                                        fields = new ArrayList<>();
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "startTime"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "when"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "metadataType"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "specializedChunks"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "specializedChunksTotalSize"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "smallChunks"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "smallChunksTotalSize"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "mediumChunks"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "mediumChunksTotalSize"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "humongousChunks"),
                                                                                        true));
                                                                fields.add(
                                                                        basicJFRWriter
                                                                                .eventFieldToField(
                                                                                        eventType
                                                                                                .getField(
                                                                                                        "humongousChunksTotalSize"),
                                                                                        true));
                                                                if (eventType.getField(
                                                                                "eventThread")
                                                                        != null) {
                                                                    fields.add(
                                                                            basicJFRWriter
                                                                                    .eventFieldToField(
                                                                                            eventType
                                                                                                    .getField(
                                                                                                            "eventThread"),
                                                                                            true));
                                                                }
                                                                return new StructType<
                                                                        RecordedEvent, ReadStruct>(
                                                                        id,
                                                                        "MetaspaceChunkData",
                                                                        fields);
                                                            }),
                            e -> e);

            // Use array (list) since there are typically 4 entries per GC (before/after x
            // metadata/class)
            return new MapValue<>(
                    new MapPartValue<>(
                            "whenAndType",
                            (out, eventType) ->
                                    (CondensedType<String, String>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("when")),
                            // the full key: a 32-bit hash of it can collide
                            e -> e.getString("when") + "\u0000" + e.getString("metadataType")),
                    new ArrayValue<>(chunkData),
                    map -> new ArrayList<>(map.entrySet()));
        }
    }

    static class MetaspaceChunkFreeListSummaryReconstitutor
            extends AbstractReconstitutor<MetaspaceChunkFreeListSummaryCombiner> {
        public MetaspaceChunkFreeListSummaryReconstitutor() {
            super("jdk.MetaspaceChunkFreeListSummary");
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            return combinedReadEvent.asMapEntryList("whenAndType").stream()
                    .flatMap(e -> observations(e.getValue()).stream())
                    .map(
                            value -> {
                                ReadStruct data = (ReadStruct) value;
                                Object startTime = data.get("startTime");
                                if (startTime != null) {
                                    builder.put("startTime", startTime);
                                }
                                // a row without a thread must not get the previous row's
                                builder.put(
                                        "eventThread",
                                        data.hasField("eventThread")
                                                ? data.get("eventThread")
                                                : null);
                                return builder.put("when", data.get("when"))
                                        .put("metadataType", data.get("metadataType"))
                                        .put("specializedChunks", data.get("specializedChunks"))
                                        .put(
                                                "specializedChunksTotalSize",
                                                data.get("specializedChunksTotalSize"))
                                        .put("smallChunks", data.get("smallChunks"))
                                        .put(
                                                "smallChunksTotalSize",
                                                data.get("smallChunksTotalSize"))
                                        .put("mediumChunks", data.get("mediumChunks"))
                                        .put(
                                                "mediumChunksTotalSize",
                                                data.get("mediumChunksTotalSize"))
                                        .put("humongousChunks", data.get("humongousChunks"))
                                        .put(
                                                "humongousChunksTotalSize",
                                                data.get("humongousChunksTotalSize"))
                                        .build();
                            })
                    .toList();
        }
    }

    /**
     * Combines GCHeapSummary, G1HeapSummary, MetaspaceSummary, and PSHeapSummary per GC id.
     *
     * <p>Each of these event types fires exactly twice per GC (Before + After). This combiner
     * groups the observations by gcId and {@code when}, a list per key (a GC id can report a phase
     * more than once), with the event thread of each observation.
     */
    static class GCHeapSummaryPairCombiner extends GCIdBasedCombiner {

        public GCHeapSummaryPairCombiner(
                String typeName, Configuration configuration, BasicJFRWriter basicJFRWriter) {
            super(typeName, configuration, basicJFRWriter, createValueDefinition(basicJFRWriter));
        }

        @SuppressWarnings({"unchecked", "rawtypes"})
        private static MapValue<RecordedEvent, ?, ?> createValueDefinition(
                BasicJFRWriter basicJFRWriter) {
            // Inner struct: all event fields except gcId, eventThread, and when (the map key).
            // The start time is kept: the After GC event is emitted at the end of the pause, not
            // at the combined event's (Before GC) start time. The set of fields varies per event
            // type, so we enumerate them dynamically at type-registration time.
            var payloadEntry =
                    new MapPartValue<RecordedEvent, RecordedEvent>(
                            "payload",
                            (out, eventType) ->
                                    (CondensedType)
                                            basicJFRWriter
                                                    .getOutputStream()
                                                    .writeAndStoreType(
                                                            id -> {
                                                                List<Field<RecordedEvent, ?, ?>>
                                                                        fields = new ArrayList<>();
                                                                var skipFields =
                                                                        Set.of(
                                                                                "gcId",
                                                                                "when",
                                                                                "duration",
                                                                                "stackTrace");
                                                                for (var f :
                                                                        eventType.getFields()) {
                                                                    if (!skipFields.contains(
                                                                            f.getName())) {
                                                                        fields.add(
                                                                                basicJFRWriter
                                                                                        .eventFieldToField(
                                                                                                f,
                                                                                                true));
                                                                    }
                                                                }
                                                                return new StructType<
                                                                        RecordedEvent, ReadStruct>(
                                                                        id,
                                                                        "GCHeapSummaryPayload",
                                                                        fields);
                                                            }),
                            e -> e);
            return new MapValue<>(
                    new MapPartValue<>(
                            "when",
                            (out, eventType) ->
                                    (CondensedType<String, String>)
                                            basicJFRWriter.getTypeCached(
                                                    eventType.getField("when")),
                            e -> e.getString("when")),
                    new ArrayValue<>(payloadEntry),
                    map -> new ArrayList<>(map.entrySet()));
        }
    }

    static class GCHeapSummaryPairReconstitutor
            extends AbstractReconstitutor<GCHeapSummaryPairCombiner> {

        public GCHeapSummaryPairReconstitutor(String eventTypeName) {
            super(eventTypeName);
        }

        @Override
        public <E> List<E> reconstitute(
                StructType<?, ?> resultEventType,
                ReadStruct combinedReadEvent,
                EventBuilder<E, ?> builder) {
            builder.put("gcId").addStandardFieldsIfNeeded();
            return combinedReadEvent.asMapEntryList("when").stream()
                    .flatMap(
                            e ->
                                    observations(e.getValue()).stream()
                                            .map(
                                                    value -> {
                                                        builder.put("when", e.getKey());
                                                        ReadStruct payload = (ReadStruct) value;
                                                        // a row without a thread has none
                                                        builder.put("eventThread", null);
                                                        for (String fieldName :
                                                                payload.getType().getFieldNames()) {
                                                            builder.put(
                                                                    fieldName,
                                                                    payload.get(fieldName));
                                                        }
                                                        return builder.build();
                                                    }))
                    .toList();
        }
    }

    enum PSHeapSummaryWhen {
        BEFORE,
        AFTER
    }

    private final Configuration configuration;
    private final @Nullable BasicJFRWriter basicJFRWriter;
    private final GCIdPerTimestamp gcIdPerTimestamp;
    private final Map<String, Boolean> hasEventGCField = new HashMap<>();

    /** Cache size that is enough to make the effect of event reordering negligible */
    public static final int DEFAULT_CACHE_SIZE = 10;

    public JFREventCombiner(
            CondensedOutputStream out,
            Configuration configuration,
            @Nullable BasicJFRWriter basicJFRWriter) {
        this(out, configuration, basicJFRWriter, DEFAULT_CACHE_SIZE);
    }

    public JFREventCombiner(
            CondensedOutputStream out,
            Configuration configuration,
            @Nullable BasicJFRWriter basicJFRWriter,
            int cacheSize) {
        super(out, cacheSize);
        this.configuration = configuration;
        this.basicJFRWriter = basicJFRWriter;
        this.gcIdPerTimestamp = new GCIdPerTimestamp();
    }

    @Override
    public boolean processEvent(RecordedEvent event) {
        // capture gc information
        var hasGCId =
                hasEventGCField.computeIfAbsent(
                        event.getEventType().getName(),
                        n -> event.getEventType().getField("gcId") != null);
        if (hasGCId) {
            // record the GC ID for the timestamp
            gcIdPerTimestamp.put(event.getStartTime(), event.getLong("gcId"));
        }
        return super.processEvent(event);
    }

    /**
     * Emits the state wrapper header object message and then afterwards the state object message
     */
    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    public void stateWriter(StructType<?, ?> type, Object state) {
        out.writeMessage((StructType) type, state);
    }

    public void putIfNotThere(EventType eventType, Supplier<Combiner<?, ?>> combinerSupplier) {
        super.putIfNotThere(
                eventType,
                combinerSupplier,
                () -> {
                    if (basicJFRWriter != null) {
                        basicJFRWriter.writeOutEventTypeIfNeeded(eventType);
                    }
                });
    }

    public void put(EventType eventType, Combiner<?, ?> combiner) {
        super.put(
                eventType,
                combiner,
                () -> {
                    if (basicJFRWriter != null) {
                        basicJFRWriter.writeOutEventTypeIfNeeded(eventType);
                    }
                });
    }

    @Override
    void processNewEventType(EventType eventType) {
        if (!configuration.eventCombinersEnabled()) {
            return;
        }
        if (configuration.combinePLABPromotionEvents()) {
            String name = null;
            boolean hasPlabSize = false;
            if (eventType.getName().equals("jdk.PromoteObjectInNewPLAB")) {
                name = "jdk.combined.PromoteObjectInNewPLAB";
                hasPlabSize = true;
            } else if (eventType.getName().equals("jdk.PromoteObjectOutsidePLAB")) {
                name = "jdk.combined.PromoteObjectOutsidePLAB";
            }
            if (name != null) {
                put(
                        eventType,
                        new JFREventCombiner.PromoteObjectCombiner(
                                name, hasPlabSize, configuration, basicJFRWriter));
            }
        }
        if (configuration.combineObjectAllocationSampleEvents()) {
            if (eventType.getName().equals("jdk.ObjectAllocationSample")) {
                put(
                        eventType,
                        new JFREventCombiner.ObjectAllocationSampleCombiner(
                                "jdk.combined.ObjectAllocationSample",
                                false,
                                configuration,
                                basicJFRWriter,
                                gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.ObjectAllocationInNewTLAB")) {
                put(
                        eventType,
                        new JFREventCombiner.BasicObjectAllocationCombiner(
                                "jdk.combined.ObjectAllocationInNewTLAB",
                                true,
                                configuration,
                                basicJFRWriter,
                                gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.ObjectAllocationOutsideTLAB")) {
                put(
                        eventType,
                        new JFREventCombiner.BasicObjectAllocationCombiner(
                                "jdk.combined.ObjectAllocationOutsideTLAB",
                                false,
                                configuration,
                                basicJFRWriter,
                                gcIdPerTimestamp));
            }
        }
        if (configuration.combineObjectAllocationSampleLossless()
                && !configuration.combineObjectAllocationSampleEvents()) {
            if (eventType.getName().equals("jdk.ObjectAllocationSample")) {
                put(
                        eventType,
                        new JFREventCombiner.ObjectAllocationSampleCombiner(
                                "jdk.combined.ObjectAllocationSampleLosslessV2",
                                true,
                                configuration,
                                basicJFRWriter,
                                gcIdPerTimestamp));
            }
        }
        if (configuration.combineEventsWithoutDataLoss()) {
            if (eventType.getName().equals("jdk.TenuringDistribution")) {
                put(
                        eventType,
                        new JFREventCombiner.TenuringDistributionCombiner(
                                "jdk.combined.TenuringDistribution",
                                configuration,
                                basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhasePauseLevel1")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhasePauseLevel1", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhasePauseLevel2")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhasePauseLevel2", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhasePauseLevel3")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhasePauseLevel3", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhasePauseLevel4")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhasePauseLevel4", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhaseConcurrentLevel1")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhaseConcurrentLevel1",
                                configuration,
                                basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhasePause")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhasePause", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhaseConcurrent")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhasePauseLevelCombiner(
                                "jdk.combined.GCPhaseConcurrent", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCPhaseParallel")) {
                put(
                        eventType,
                        new JFREventCombiner.GCPhaseParallelCombiner(
                                configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.GCReferenceStatistics")) {
                put(
                        eventType,
                        new JFREventCombiner.GCReferenceStatisticsCombiner(
                                "jdk.combined.GCReferenceStatistics",
                                configuration,
                                basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.ZStatisticsCounter")) {
                put(
                        eventType,
                        new JFREventCombiner.ZStatisticsCombiner(
                                "jdk.combined.ZStatisticsCounter",
                                configuration,
                                basicJFRWriter,
                                gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.ZStatisticsSampler")) {
                put(
                        eventType,
                        new JFREventCombiner.ZStatisticsCombiner(
                                "jdk.combined.ZStatisticsSampler",
                                configuration,
                                basicJFRWriter,
                                gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.ObjectCount")) {
                put(
                        eventType,
                        new JFREventCombiner.ObjectCountCombiner(
                                "jdk.combined.ObjectCount", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.ObjectCountAfterGC")) {
                put(
                        eventType,
                        new JFREventCombiner.ObjectCountCombiner(
                                "jdk.combined.ObjectCountAfterGC", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.MetaspaceChunkFreeListSummary")) {
                put(
                        eventType,
                        new JFREventCombiner.MetaspaceChunkFreeListSummaryCombiner(
                                "jdk.combined.MetaspaceChunkFreeListSummary",
                                configuration,
                                basicJFRWriter));
            }
        }
        if (configuration.combineGCHeapSummaryPairs()) {
            if (eventType.getName().equals("jdk.GCHeapSummary")) {
                put(
                        eventType,
                        new JFREventCombiner.GCHeapSummaryPairCombiner(
                                "jdk.combined.GCHeapSummary", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.G1HeapSummary")) {
                put(
                        eventType,
                        new JFREventCombiner.GCHeapSummaryPairCombiner(
                                "jdk.combined.G1HeapSummary", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.MetaspaceSummary")) {
                put(
                        eventType,
                        new JFREventCombiner.GCHeapSummaryPairCombiner(
                                "jdk.combined.MetaspaceSummary", configuration, basicJFRWriter));
            }
            if (eventType.getName().equals("jdk.PSHeapSummary")) {
                put(
                        eventType,
                        new JFREventCombiner.GCHeapSummaryPairCombiner(
                                "jdk.combined.PSHeapSummary", configuration, basicJFRWriter));
            }
        }
        if (configuration.combineG1HeapRegionTypeChangeEvents()) {
            if (eventType.getName().equals("jdk.G1HeapRegionTypeChange")) {
                put(
                        eventType,
                        CombinerSpec.Specs.g1HeapRegionTypeChange()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.G1HeapRegionInformation")) {
                put(
                        eventType,
                        CombinerSpec.Specs.g1HeapRegionInformation()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
        }
        if (configuration.combineExceptionEvents()) {
            if (eventType.getName().equals("jdk.JavaExceptionThrow")) {
                put(
                        eventType,
                        CombinerSpec.Specs.javaExceptionThrow("jdk.JavaExceptionThrow")
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.JavaErrorThrow")) {
                put(
                        eventType,
                        CombinerSpec.Specs.javaExceptionThrow("jdk.JavaErrorThrow")
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
        }
        if (configuration.combineExceptionEventsLossless()
                && !configuration.combineExceptionEvents()) {
            if (eventType.getName().equals("jdk.JavaExceptionThrow")) {
                put(
                        eventType,
                        CombinerSpec.Specs.javaExceptionThrowLossless(
                                        "jdk.JavaExceptionThrow",
                                        "jdk.combined.JavaExceptionThrowLossless")
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.JavaErrorThrow")) {
                put(
                        eventType,
                        CombinerSpec.Specs.javaExceptionThrowLossless(
                                        "jdk.JavaErrorThrow", "jdk.combined.JavaErrorThrowLossless")
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
        }
        if (configuration.combineBlockingEvents()) {
            if (eventType.getName().equals("jdk.ThreadPark")) {
                put(
                        eventType,
                        CombinerSpec.Specs.threadParkV2()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.ThreadSleep")) {
                put(
                        eventType,
                        CombinerSpec.Specs.threadSleepV2()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.JavaMonitorEnter")) {
                put(
                        eventType,
                        CombinerSpec.Specs.javaMonitorEnterV2()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.JavaMonitorWait")) {
                put(
                        eventType,
                        CombinerSpec.Specs.javaMonitorWaitV2()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
        }
        if (configuration.combineThreadParkLossless() && !configuration.combineBlockingEvents()) {
            if (eventType.getName().equals("jdk.ThreadPark")) {
                put(
                        eventType,
                        CombinerSpec.Specs.threadParkLossless()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
        }
        if (configuration.combineExecutionSampleEvents()) {
            if (eventType.getName().equals("jdk.ExecutionSample")) {
                put(
                        eventType,
                        CombinerSpec.Specs.executionSample()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
            if (eventType.getName().equals("jdk.NativeMethodSample")) {
                put(
                        eventType,
                        CombinerSpec.Specs.nativeMethodSample()
                                .createCombiner(configuration, basicJFRWriter, gcIdPerTimestamp));
            }
        }
    }

    @SuppressWarnings("rawtypes")
    private static final Map<CombinedEventType, AbstractReconstitutor> recons;

    static {
        @SuppressWarnings("rawtypes")
        var m = new HashMap<CombinedEventType, AbstractReconstitutor>();
        m.put(
                CombinedEventType.OBJECT_ALLOCATION_SAMPLE,
                new ObjectAllocationSampleReconstitutor());
        m.put(
                CombinedEventType.OBJECT_ALLOCATION_SAMPLE_LOSSLESS,
                new ObjectAllocationSampleReconstitutor());
        m.put(
                CombinedEventType.OBJECT_ALLOCATION_SAMPLE_LOSSLESS_V2,
                new ObjectAllocationSampleReconstitutor());
        m.put(
                CombinedEventType.OBJECT_ALLOCATION_IN_NEW_TLAB,
                new BasicObjectAllocationReconstitutor("jdk.ObjectAllocationInNewTLAB"));
        m.put(
                CombinedEventType.OBJECT_ALLOCATION_OUTSIDE_TLAB,
                new BasicObjectAllocationReconstitutor("jdk.ObjectAllocationOutsideTLAB"));
        m.put(
                CombinedEventType.PROMOTE_OBJECT_IN_NEW_PLAB,
                new PromoteObjectReconstitutor("jdk.PromoteObjectInNewPLAB"));
        m.put(
                CombinedEventType.PROMOTE_OBJECT_OUTSIDE_PLAB,
                new PromoteObjectReconstitutor("jdk.PromoteObjectOutsidePLAB"));
        m.put(
                CombinedEventType.GC_PHASE_PAUSE_LEVEL1,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhasePauseLevel1"));
        m.put(
                CombinedEventType.GC_PHASE_PAUSE_LEVEL2,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhasePauseLevel2"));
        m.put(
                CombinedEventType.GC_PHASE_PAUSE_LEVEL3,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhasePauseLevel3"));
        m.put(
                CombinedEventType.GC_PHASE_PAUSE_LEVEL4,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhasePauseLevel4"));
        m.put(
                CombinedEventType.GC_PHASE_CONCURRENT_LEVEL1,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhaseConcurrentLevel1"));
        m.put(
                CombinedEventType.GC_PHASE_PAUSE,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhasePause"));
        m.put(
                CombinedEventType.GC_PHASE_CONCURRENT,
                new GCPhasePauseLevelReconstitutor("jdk.GCPhaseConcurrent"));
        m.put(CombinedEventType.TENURING_DISTRIBUTION, new TenuringDistributionReconstitutor());
        m.put(CombinedEventType.GC_PHASE_PARALLEL, new GCPhaseParallelReconstitutor());
        m.put(CombinedEventType.GC_REFERENCE_STATISTICS, new GCReferenceStatisticsReconstitutor());
        m.put(
                CombinedEventType.Z_STATISTICS_COUNTER,
                new ZStatisticsReconstitutor("jdk.ZStatisticsCounter"));
        m.put(
                CombinedEventType.Z_STATISTICS_SAMPLER,
                new ZStatisticsReconstitutor("jdk.ZStatisticsSampler"));
        m.put(CombinedEventType.OBJECT_COUNT, new ObjectCountReconstitutor("jdk.ObjectCount"));
        m.put(
                CombinedEventType.OBJECT_COUNT_AFTER_GC,
                new ObjectCountReconstitutor("jdk.ObjectCountAfterGC"));
        m.put(
                CombinedEventType.METASPACE_CHUNK_FREE_LIST_SUMMARY,
                new MetaspaceChunkFreeListSummaryReconstitutor());
        m.put(
                CombinedEventType.GC_HEAP_SUMMARY,
                new GCHeapSummaryPairReconstitutor("jdk.GCHeapSummary"));
        m.put(
                CombinedEventType.G1_HEAP_SUMMARY,
                new GCHeapSummaryPairReconstitutor("jdk.G1HeapSummary"));
        m.put(
                CombinedEventType.METASPACE_SUMMARY,
                new GCHeapSummaryPairReconstitutor("jdk.MetaspaceSummary"));
        m.put(
                CombinedEventType.PS_HEAP_SUMMARY,
                new GCHeapSummaryPairReconstitutor("jdk.PSHeapSummary"));
        m.put(
                CombinedEventType.G1_HEAP_REGION_TYPE_CHANGE,
                CombinerSpec.Specs.g1HeapRegionTypeChange().createReconstitutor());
        m.put(
                CombinedEventType.G1_HEAP_REGION_INFORMATION,
                CombinerSpec.Specs.g1HeapRegionInformation().createReconstitutor());
        m.put(
                CombinedEventType.JAVA_EXCEPTION_THROW,
                CombinerSpec.Specs.javaExceptionThrow("jdk.JavaExceptionThrow")
                        .createReconstitutor());
        m.put(
                CombinedEventType.JAVA_ERROR_THROW,
                CombinerSpec.Specs.javaExceptionThrow("jdk.JavaErrorThrow").createReconstitutor());
        m.put(
                CombinedEventType.JAVA_EXCEPTION_THROW_LOSSLESS,
                CombinerSpec.Specs.javaExceptionThrowLossless(
                                "jdk.JavaExceptionThrow", "jdk.combined.JavaExceptionThrowLossless")
                        .createReconstitutor());
        m.put(
                CombinedEventType.JAVA_ERROR_THROW_LOSSLESS,
                CombinerSpec.Specs.javaExceptionThrowLossless(
                                "jdk.JavaErrorThrow", "jdk.combined.JavaErrorThrowLossless")
                        .createReconstitutor());
        m.put(CombinedEventType.THREAD_PARK, CombinerSpec.Specs.threadPark().createReconstitutor());
        m.put(
                CombinedEventType.THREAD_PARK_LOSSLESS,
                CombinerSpec.Specs.threadParkLossless().createReconstitutor());
        m.put(
                CombinedEventType.THREAD_PARK_V2,
                CombinerSpec.Specs.threadParkV2().createReconstitutor());
        m.put(
                CombinedEventType.THREAD_SLEEP,
                CombinerSpec.Specs.threadSleep().createReconstitutor());
        m.put(
                CombinedEventType.THREAD_SLEEP_V2,
                CombinerSpec.Specs.threadSleepV2().createReconstitutor());
        m.put(
                CombinedEventType.JAVA_MONITOR_ENTER,
                CombinerSpec.Specs.javaMonitorEnter().createReconstitutor());
        m.put(
                CombinedEventType.JAVA_MONITOR_ENTER_V2,
                CombinerSpec.Specs.javaMonitorEnterV2().createReconstitutor());
        m.put(
                CombinedEventType.JAVA_MONITOR_WAIT,
                CombinerSpec.Specs.javaMonitorWait().createReconstitutor());
        m.put(
                CombinedEventType.JAVA_MONITOR_WAIT_V2,
                CombinerSpec.Specs.javaMonitorWaitV2().createReconstitutor());
        m.put(
                CombinedEventType.EXECUTION_SAMPLE,
                CombinerSpec.Specs.executionSample().createReconstitutor());
        m.put(
                CombinedEventType.NATIVE_METHOD_SAMPLE,
                CombinerSpec.Specs.nativeMethodSample().createReconstitutor());
        recons = Collections.unmodifiableMap(m);
    }

    @SuppressWarnings("rawtypes")
    static Map<CombinedEventType, AbstractReconstitutor> getRecons() {
        return recons;
    }

    public static class JFREventReadStructReconstitutor extends EventReconstitutor<ReadStruct> {

        @SuppressWarnings({"rawtypes", "unchecked"})
        public JFREventReadStructReconstitutor(CondensedInputStream inputStream) {
            super(
                    recons.entrySet().stream()
                            .collect(
                                    Collectors.toMap(
                                            e ->
                                                    ((Map.Entry<
                                                                            CombinedEventType,
                                                                            AbstractReconstitutor>)
                                                                    e)
                                                            .getKey()
                                                            .getCombinedTypeName(),
                                            e ->
                                                    ((Map.Entry<
                                                                            CombinedEventType,
                                                                            AbstractReconstitutor>)
                                                                    e)
                                                            .getValue()
                                                            .createReadStructReconstitutor(
                                                                    inputStream
                                                                            .getTypeCollection()))));
        }
    }
}
