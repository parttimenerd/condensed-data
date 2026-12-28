package me.bechberger.jfr;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;
import me.bechberger.jfr.SchemaTransitions.Kind;
import org.jetbrains.annotations.Nullable;

/**
 * Declarative migrations for schema changes that the type matrix of {@link SchemaTransitions}
 * cannot know: a renamed field or event type, a default for a field that older segments do not
 * have, a named conversion of the values of a field, a dropped field, a field that is required. The
 * registry applies them while it merges layouts, so a combined file has <em>one</em> field with the
 * values of all segments.
 *
 * <p>Rules are keyed by the <em>new</em> names: the type and field as they are called now. A rule
 * can be limited to segments that started before an instant ({@code .before(instant)}), for a
 * change that happened at a known time. Build them with {@link #builder()}, or load them from a
 * properties resource, see {@link #fromProperties(Properties)}. The rules found in the resources
 * {@value #RESOURCE} of the class path are the {@linkplain #defaults() defaults} of every {@link
 * SchemaRegistry}.
 *
 * <pre>{@code
 * var migrations = SchemaMigrations.builder()
 *     .renameField("app.Request", "durationMs", "duration")
 *     .convert("app.Request", "duration", "ms-to-ns", Kind.of(Base.LONG))
 *     .defaultValue("app.Request", "route", "unknown")
 *     .build();
 * }</pre>
 *
 * Properties format, one rule per key {@code migration.N} (numbered, applied in that order), the
 * value is a command with space separated arguments (use double quotes around an argument with
 * spaces), optionally ending in {@code before=<ISO instant>}:
 *
 * <pre>
 * migration.1 = rename-type old.Name new.Name
 * migration.2 = rename-field app.Request durationMs duration
 * migration.3 = convert app.Request duration ms-to-ns long
 * migration.4 = default app.Request route unknown
 * migration.5 = drop app.Request legacy before=2026-01-01T00:00:00Z
 * migration.6 = required app.Request route
 * migration.7 = optional app.Request route
 * </pre>
 */
public final class SchemaMigrations {

    public static final String RESOURCE = "META-INF/condensed-data/schema-migrations.properties";

    /** What a rule does */
    enum Action {
        RENAME_TYPE,
        RENAME_FIELD,
        DEFAULT,
        CONVERT,
        DROP,
        REQUIRED,
        OPTIONAL
    }

    /**
     * One rule
     *
     * @param action what it does
     * @param type the type (the new name); for a type rename the old name is {@code from}
     * @param field the field (the new name); for a field rename the old name is {@code from}
     * @param from the old name of a rename
     * @param argument the default text, or the converter name
     * @param outputKind the kind a converter produces
     * @param before only segments that started before this instant, null: all
     */
    record Rule(
            Action action,
            String type,
            @Nullable String field,
            @Nullable String from,
            @Nullable String argument,
            @Nullable Kind outputKind,
            @Nullable Instant before) {

        boolean appliesTo(@Nullable Instant segmentStart) {
            return before == null || segmentStart == null || segmentStart.isBefore(before);
        }

        String describe() {
            return action.name().toLowerCase().replace('_', '-')
                    + " "
                    + type
                    + (field != null ? " " + field : "")
                    + (from != null ? " (from " + from + ")" : "")
                    + (argument != null ? " " + argument : "")
                    + (before != null ? " before " + before : "");
        }
    }

    // ------------------------------------------------------------ converters

    private static final Map<String, UnaryOperator<Object>> CONVERTERS = new ConcurrentHashMap<>();

    static {
        registerConverter("identity", v -> v);
        registerConverter("string-to-number", SchemaMigrations::stringToNumber);
        registerConverter("number-to-string", v -> String.valueOf(v));
        registerConverter("trim", v -> v instanceof String s ? s.trim() : v);
        registerConverter("lowercase", v -> v instanceof String s ? s.toLowerCase() : v);
        registerConverter("uppercase", v -> v instanceof String s ? s.toUpperCase() : v);
        registerConverter("ms-to-ns", v -> scale(v, 1_000_000L, true));
        registerConverter("us-to-ns", v -> scale(v, 1_000L, true));
        registerConverter("s-to-ms", v -> scale(v, 1_000L, true));
        registerConverter("ns-to-ms", v -> scale(v, 1_000_000L, false));
        registerConverter("ns-to-us", v -> scale(v, 1_000L, false));
        registerConverter("ms-to-s", v -> scale(v, 1_000L, false));
    }

    /**
     * Registers a named converter for {@link Builder#convert}: it takes the value of a field of an
     * older segment (a Long, Double, Boolean, String, ...) and returns the converted value, or
     * {@link SchemaTransitions#CONFLICT} if it cannot. {@code scale:<factor>} and {@code
     * divide:<divisor>} always exist.
     */
    public static void registerConverter(String name, UnaryOperator<Object> converter) {
        CONVERTERS.put(name, converter);
    }

    static @Nullable UnaryOperator<Object> converter(String name) {
        if (name.startsWith("scale:")) {
            try {
                double factor = Double.parseDouble(name.substring(6));
                boolean whole = factor == Math.rint(factor);
                return v -> whole ? scale(v, (long) factor, true) : scaleDouble(v, factor);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (name.startsWith("divide:")) {
            try {
                long divisor = Long.parseLong(name.substring(7));
                if (divisor == 0) {
                    return null;
                }
                return v -> scale(v, divisor, false);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return CONVERTERS.get(name);
    }

    private static Object scale(Object value, long factor, boolean multiply) {
        if (value instanceof Number n && !(value instanceof Double) && !(value instanceof Float)) {
            long v = n.longValue();
            if (multiply) {
                try {
                    return Math.multiplyExact(v, factor);
                } catch (ArithmeticException e) {
                    return SchemaTransitions.CONFLICT;
                }
            }
            return Math.floorDiv(v, factor);
        }
        if (value instanceof Number n) {
            return multiply ? n.doubleValue() * factor : n.doubleValue() / factor;
        }
        return SchemaTransitions.CONFLICT;
    }

    private static Object scaleDouble(Object value, double factor) {
        return value instanceof Number n
                ? (Object) (n.doubleValue() * factor)
                : SchemaTransitions.CONFLICT;
    }

    private static Object stringToNumber(Object value) {
        if (value instanceof Number) {
            return value;
        }
        if (!(value instanceof String text)) {
            return SchemaTransitions.CONFLICT;
        }
        String s = text.trim();
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            // maybe a floating point number
        }
        try {
            return Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return SchemaTransitions.CONFLICT;
        }
    }

    // ------------------------------------------------------------ the rules

    private final List<Rule> rules;
    private final Map<String, String> typeRenames = new HashMap<>();

    private SchemaMigrations(List<Rule> rules) {
        this.rules = List.copyOf(rules);
        for (Rule rule : rules) {
            if (rule.action() == Action.RENAME_TYPE) {
                typeRenames.put(rule.from(), rule.type());
            }
        }
    }

    private static final SchemaMigrations NONE = new SchemaMigrations(List.of());

    /** No migrations */
    public static SchemaMigrations none() {
        return NONE;
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    private static volatile @Nullable SchemaMigrations defaults;

    /**
     * The migrations of the resources {@value #RESOURCE} of the class path (all of them, in the
     * order the class loader finds them), loaded once; none if there are none.
     */
    public static SchemaMigrations defaults() {
        var current = defaults;
        if (current == null) {
            synchronized (SchemaMigrations.class) {
                current = defaults;
                if (current == null) {
                    current = fromResources(Thread.currentThread().getContextClassLoader());
                    defaults = current;
                }
            }
        }
        return current;
    }

    /** Forgets the loaded {@linkplain #defaults() defaults} (for tests and reloading) */
    public static void resetDefaults() {
        defaults = null;
    }

    /** Loads all resources {@value #RESOURCE} of the class loader (null: this class's) */
    public static SchemaMigrations fromResources(@Nullable ClassLoader loader) {
        ClassLoader cl = loader != null ? loader : SchemaMigrations.class.getClassLoader();
        Builder builder = builder();
        try {
            Enumeration<URL> urls = cl.getResources(RESOURCE);
            for (URL url : Collections.list(urls)) {
                try (InputStream in = url.openStream()) {
                    var properties = new Properties();
                    properties.load(in);
                    builder.addAll(properties, url.toString());
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read " + RESOURCE, e);
        }
        return builder.build();
    }

    /** Loads the rules of a properties file */
    public static SchemaMigrations fromFile(Path file) throws IOException {
        var properties = new Properties();
        try (var in = Files.newInputStream(file)) {
            properties.load(in);
        }
        return builder().addAll(properties, file.toString()).build();
    }

    /** Loads the rules of properties, see the class comment for the format */
    public static SchemaMigrations fromProperties(Properties properties) {
        return builder().addAll(properties, "properties").build();
    }

    /** These migrations and then the rules of the other */
    public SchemaMigrations and(SchemaMigrations other) {
        var all = new ArrayList<>(rules);
        all.addAll(other.rules);
        return validated(all);
    }

    public static Builder builder() {
        return new Builder();
    }

    List<Rule> rules() {
        return rules;
    }

    // ------------------------------------------------------------ queries (used by the registry)

    /** The current name of a type (follows renames, also chains) */
    public String canonicalType(String name) {
        String current = name;
        Set<String> seen = new HashSet<>();
        while (typeRenames.containsKey(current) && seen.add(current)) {
            current = typeRenames.get(current);
        }
        return current;
    }

    /** The current name of a field of a type (the type is given by its current name) */
    public String canonicalField(String type, String field) {
        String current = field;
        Set<String> seen = new HashSet<>();
        boolean again = true;
        while (again && seen.add(current)) {
            again = false;
            for (Rule rule : rules) {
                if (rule.action() == Action.RENAME_FIELD
                        && rule.type().equals(type)
                        && rule.from().equals(current)) {
                    current = rule.field();
                    again = true;
                    break;
                }
            }
        }
        return current;
    }

    /** The rule of an action for the field that applies to a segment, if any */
    @Nullable
    Rule rule(Action action, String type, String field, @Nullable Instant segmentStart) {
        Rule found = null;
        for (Rule rule : rules) {
            if (rule.action() == action
                    && rule.type().equals(type)
                    && field.equals(rule.field())
                    && rule.appliesTo(segmentStart)) {
                // a rule with a limit wins over one without
                if (found == null || rule.before() != null) {
                    found = rule;
                }
            }
        }
        return found;
    }

    /** The old names under which the field was known (all renames that lead to it) */
    List<String> aliases(String type, String field) {
        List<String> aliases = new ArrayList<>();
        Set<String> frontier = new HashSet<>(Set.of(field));
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Rule rule : rules) {
                if (rule.action() == Action.RENAME_FIELD
                        && rule.type().equals(type)
                        && frontier.contains(rule.field())
                        && !aliases.contains(rule.from())) {
                    aliases.add(rule.from());
                    frontier.add(rule.from());
                    grew = true;
                }
            }
        }
        return aliases;
    }

    // ------------------------------------------------------------ building

    /** Collects rules */
    public static final class Builder {
        private final List<Rule> rules = new ArrayList<>();

        private Builder add(Rule rule) {
            rules.add(rule);
            return this;
        }

        /** The event or struct type {@code old} is now called {@code current} */
        public Builder renameType(String old, String current) {
            return add(new Rule(Action.RENAME_TYPE, current, null, old, null, null, null));
        }

        /**
         * The field {@code old} of the type is now called {@code current}: one field with the
         * values of both
         */
        public Builder renameField(String type, String old, String current) {
            return add(new Rule(Action.RENAME_FIELD, type, current, old, null, null, null));
        }

        /**
         * The value of a field that a segment does not have, as text (converted to the kind of the
         * field)
         */
        public Builder defaultValue(String type, String field, String text) {
            return add(new Rule(Action.DEFAULT, type, field, null, text, null, null));
        }

        /**
         * Convert the values of the field with a named converter (see {@link #registerConverter});
         * the kind it produces
         */
        public Builder convert(String type, String field, String converter, Kind outputKind) {
            return add(new Rule(Action.CONVERT, type, field, null, converter, outputKind, null));
        }

        /** The field is dropped: its values are discarded without a conflict */
        public Builder dropField(String type, String field) {
            return add(new Rule(Action.DROP, type, field, null, null, null, null));
        }

        /** A segment without the field (and without a default) is a conflict */
        public Builder required(String type, String field) {
            return add(new Rule(Action.REQUIRED, type, field, null, null, null, null));
        }

        /** A segment without the field gets null or zero (the default of every field) */
        public Builder optional(String type, String field) {
            return add(new Rule(Action.OPTIONAL, type, field, null, null, null, null));
        }

        /** Limits the rule added last to the segments that started before the instant */
        public Builder before(Instant instant) {
            if (rules.isEmpty()) {
                throw new IllegalStateException("No rule to limit");
            }
            Rule last = rules.remove(rules.size() - 1);
            rules.add(
                    new Rule(
                            last.action(),
                            last.type(),
                            last.field(),
                            last.from(),
                            last.argument(),
                            last.outputKind(),
                            instant));
            return this;
        }

        /**
         * Adds the numbered rules of properties
         *
         * @param source for error messages
         */
        public Builder addAll(Properties properties, String source) {
            Map<Integer, String> numbered = new TreeMap<>();
            for (String key : properties.stringPropertyNames()) {
                if (!key.startsWith("migration.")) {
                    throw new IllegalArgumentException(
                            source + ": unknown key '" + key + "', expected migration.<number>");
                }
                try {
                    numbered.put(Integer.parseInt(key.substring(10)), properties.getProperty(key));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                            source + ": '" + key + "' is not migration.<number>");
                }
            }
            numbered.forEach((n, line) -> addLine(line, source + " migration." + n));
            return this;
        }

        private void addLine(String line, String where) {
            List<String> tokens = tokenize(line);
            Instant before = null;
            if (!tokens.isEmpty() && tokens.get(tokens.size() - 1).startsWith("before=")) {
                String text = tokens.remove(tokens.size() - 1).substring(7);
                try {
                    before = Instant.parse(text);
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException(
                            where + ": '" + text + "' is not an ISO instant");
                }
            }
            if (tokens.isEmpty()) {
                throw new IllegalArgumentException(where + ": empty rule");
            }
            String command = tokens.get(0);
            int count = tokens.size() - 1;
            try {
                switch (command) {
                    case "rename-type" -> {
                        expect(where, command, count, 2);
                        renameType(tokens.get(1), tokens.get(2));
                    }
                    case "rename-field" -> {
                        expect(where, command, count, 3);
                        renameField(tokens.get(1), tokens.get(2), tokens.get(3));
                    }
                    case "default" -> {
                        expect(where, command, count, 3);
                        defaultValue(tokens.get(1), tokens.get(2), tokens.get(3));
                    }
                    case "convert" -> {
                        expect(where, command, count, 4);
                        convert(
                                tokens.get(1),
                                tokens.get(2),
                                tokens.get(3),
                                Kind.parse(tokens.get(4)));
                    }
                    case "drop" -> {
                        expect(where, command, count, 2);
                        dropField(tokens.get(1), tokens.get(2));
                    }
                    case "required" -> {
                        expect(where, command, count, 2);
                        required(tokens.get(1), tokens.get(2));
                    }
                    case "optional" -> {
                        expect(where, command, count, 2);
                        optional(tokens.get(1), tokens.get(2));
                    }
                    default ->
                            throw new IllegalArgumentException(
                                    where + ": unknown command '" + command + "'");
                }
            } catch (IllegalArgumentException e) {
                if (e.getMessage() != null && e.getMessage().startsWith(where)) {
                    throw e;
                }
                throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
            }
            if (before != null) {
                before(before);
            }
        }

        private static void expect(String where, String command, int actual, int expected) {
            if (actual != expected) {
                throw new IllegalArgumentException(
                        where
                                + ": "
                                + command
                                + " takes "
                                + expected
                                + " arguments, got "
                                + actual);
            }
        }

        private static List<String> tokenize(String line) {
            List<String> tokens = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean quoted = false;
            boolean has = false;
            for (char c : line.trim().toCharArray()) {
                if (c == '"') {
                    quoted = !quoted;
                    has = true;
                } else if (Character.isWhitespace(c) && !quoted) {
                    if (has) {
                        tokens.add(current.toString());
                        current.setLength(0);
                        has = false;
                    }
                } else {
                    current.append(c);
                    has = true;
                }
            }
            if (has) {
                tokens.add(current.toString());
            }
            return tokens;
        }

        /** Validates the rules; conflicting rules are an {@link IllegalArgumentException} */
        public SchemaMigrations build() {
            return validated(rules);
        }
    }

    private static SchemaMigrations validated(List<Rule> rules) {
        // unknown converters and duplicate or contradicting rules are errors, not silent choices
        Map<String, Rule> seen = new LinkedHashMap<>();
        Map<String, String> typeRenames = new HashMap<>();
        Map<String, String> fieldRenames = new HashMap<>();
        for (Rule rule : rules) {
            if (rule.action() == Action.CONVERT && converter(rule.argument()) == null) {
                throw new IllegalArgumentException(
                        "Unknown converter '" + rule.argument() + "' in: " + rule.describe());
            }
            if (rule.action() == Action.DEFAULT && rule.argument() == null) {
                throw new IllegalArgumentException(
                        "Default without a value in: " + rule.describe());
            }
            if (rule.action() == Action.RENAME_TYPE) {
                if (rule.from().equals(rule.type())) {
                    throw new IllegalArgumentException(
                            "Rename to the same name: " + rule.describe());
                }
                String other = typeRenames.put(rule.from(), rule.type());
                if (other != null && !other.equals(rule.type())) {
                    throw new IllegalArgumentException(
                            "Conflicting renames of type "
                                    + rule.from()
                                    + ": to "
                                    + other
                                    + " and to "
                                    + rule.type());
                }
            }
            if (rule.action() == Action.RENAME_FIELD) {
                if (rule.from().equals(rule.field())) {
                    throw new IllegalArgumentException(
                            "Rename to the same name: " + rule.describe());
                }
                String key = rule.type() + "." + rule.from();
                String other = fieldRenames.put(key, rule.field());
                if (other != null && !other.equals(rule.field())) {
                    throw new IllegalArgumentException(
                            "Conflicting renames of field "
                                    + key
                                    + ": to "
                                    + other
                                    + " and to "
                                    + rule.field());
                }
            }
            String key =
                    rule.action()
                            + "|"
                            + rule.type()
                            + "|"
                            + rule.field()
                            + "|"
                            + rule.from()
                            + "|"
                            + rule.before();
            if (seen.containsKey(key)
                    && rule.action() != Action.RENAME_TYPE
                    && rule.action() != Action.RENAME_FIELD) {
                throw new IllegalArgumentException(
                        "Conflicting rules: "
                                + seen.get(key).describe()
                                + " and "
                                + rule.describe());
            }
            seen.put(key, rule);
        }
        // renames must not form a cycle
        for (String start : typeRenames.keySet()) {
            Set<String> chain = new HashSet<>();
            String current = start;
            while (typeRenames.containsKey(current)) {
                if (!chain.add(current)) {
                    throw new IllegalArgumentException("Cyclic type renames at " + start);
                }
                current = typeRenames.get(current);
            }
        }
        for (String start : fieldRenames.keySet()) {
            Set<String> chain = new HashSet<>();
            String type = start.substring(0, start.lastIndexOf('.'));
            String current = start.substring(start.lastIndexOf('.') + 1);
            while (fieldRenames.containsKey(type + "." + current)) {
                if (!chain.add(current)) {
                    throw new IllegalArgumentException("Cyclic field renames at " + start);
                }
                current = fieldRenames.get(type + "." + current);
            }
        }
        // contradicting actions on one field
        Map<String, Set<Action>> perField = new HashMap<>();
        for (Rule rule : rules) {
            if (rule.field() == null) {
                continue;
            }
            perField.computeIfAbsent(rule.type() + "." + rule.field(), k -> new HashSet<>())
                    .add(rule.action());
        }
        perField.forEach(
                (field, actions) -> {
                    if (actions.contains(Action.DROP)
                            && (actions.contains(Action.CONVERT)
                                    || actions.contains(Action.DEFAULT)
                                    || actions.contains(Action.REQUIRED))) {
                        throw new IllegalArgumentException(
                                "Conflicting rules for "
                                        + field
                                        + ": a dropped field cannot also be converted, defaulted or"
                                        + " required");
                    }
                    if (actions.contains(Action.REQUIRED) && actions.contains(Action.OPTIONAL)) {
                        throw new IllegalArgumentException(
                                "Conflicting rules for " + field + ": required and optional");
                    }
                });
        return new SchemaMigrations(rules);
    }

    @Override
    public String toString() {
        return rules.stream().map(Rule::describe).toList().toString();
    }
}
