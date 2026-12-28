package me.bechberger.jfr;

import static me.bechberger.jfr.SchemaTestSegments.combine;
import static me.bechberger.jfr.SchemaTestSegments.fields;
import static me.bechberger.jfr.SchemaTestSegments.segment;
import static me.bechberger.jfr.SchemaTestSegments.values;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import me.bechberger.jfr.SchemaTransitions.Base;
import me.bechberger.jfr.SchemaTransitions.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.flightrecorder.writer.api.Types.Builtin;

/** Declarative migrations: every rule across 2 to 4 segments, chains, conflicts, with the matrix */
class SchemaMigrationsTest {

    static final String T = "cd.Mig";

    @TempDir Path dir;

    private Path seg(
            int position,
            java.util.Map<String, Builtin> fields,
            java.util.Map<String, Object> values)
            throws Exception {
        return segment(dir, "s" + position + "-" + System.nanoTime(), position, T, fields, values);
    }

    @Test
    void renamedFieldIsOneFieldWithTheValuesOfAllSegments() throws Exception {
        var m = SchemaMigrations.builder().renameField(T, "old", "current").build();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(0, fields("old", Builtin.LONG), values("old", 1L)),
                        seg(1, fields("current", Builtin.LONG), values("current", 2L)),
                        seg(2, fields("old", Builtin.LONG), values("old", 3L)));
        assertThat(events.get(0).getEventType().getField("old")).isNull();
        assertThat(events).extracting(e -> e.getLong("current")).containsExactly(1L, 2L, 3L);
    }

    @Test
    void renamedEventTypeIsOneTypeWithTheEventsOfAllSegments() throws Exception {
        var m = SchemaMigrations.builder().renameType("cd.OldMig", T).build();
        Path a = segment(dir, "a", 0, "cd.OldMig", fields("v", Builtin.LONG), values("v", 1L));
        Path b = segment(dir, "b", 1, T, fields("v", Builtin.LONG), values("v", 2L));
        var events = combine(dir, T, m, a, b);
        assertThat(events).extracting(e -> e.getLong("v")).containsExactly(1L, 2L);
        assertThat(combine(dir, "cd.OldMig", m, a, b)).isEmpty();
    }

    @Test
    void defaultValueReplacesNullAndZeroInSegmentsWithoutTheField() throws Exception {
        var m =
                SchemaMigrations.builder()
                        .defaultValue(T, "route", "unknown")
                        .defaultValue(T, "retries", "3")
                        .build();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(0, fields("x", Builtin.LONG), values("x", 1L)),
                        seg(
                                1,
                                fields(
                                        "x",
                                        Builtin.LONG,
                                        "route",
                                        Builtin.STRING,
                                        "retries",
                                        Builtin.INT),
                                values("x", 2L, "route", "/a", "retries", 0)),
                        seg(2, fields("x", Builtin.LONG), values("x", 3L)));
        assertThat(events)
                .extracting(e -> e.getString("route"))
                .containsExactly("unknown", "/a", "unknown");
        assertThat(events).extracting(e -> e.getInt("retries")).containsExactly(3, 0, 3);
    }

    @Test
    void namedConverterConvertsTheValuesOfOlderSegments() throws Exception {
        var m =
                SchemaMigrations.builder()
                        .convert(T, "elapsed", "ms-to-ns", Kind.of(Base.LONG))
                        .before(Instant.ofEpochSecond(0, SchemaTestSegments.BASE + 15_000_000_000L))
                        .build();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(0, fields("elapsed", Builtin.LONG), values("elapsed", 5L)),
                        seg(1, fields("elapsed", Builtin.LONG), values("elapsed", 6L)),
                        seg(2, fields("elapsed", Builtin.LONG), values("elapsed", 7_000_000L)));
        // the rule is for the segments that started before position 1.5: the first two
        assertThat(events)
                .extracting(e -> e.getLong("elapsed"))
                .containsExactly(5_000_000L, 6_000_000L, 7_000_000L);
    }

    @Test
    void stringToNumberAndTheTypeMatrixWorkTogether() throws Exception {
        var m =
                SchemaMigrations.builder()
                        .convert(T, "n", "string-to-number", Kind.of(Base.LONG))
                        .before(Instant.ofEpochSecond(0, SchemaTestSegments.BASE + 5_000_000_000L))
                        .build();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(0, fields("n", Builtin.STRING), values("n", "41")),
                        seg(1, fields("n", Builtin.INT), values("n", 42)),
                        seg(2, fields("n", Builtin.LONG), values("n", 43L)));
        assertThat(events).extracting(e -> e.getLong("n")).containsExactly(41L, 42L, 43L);
    }

    @Test
    void droppedFieldIsDiscardedWithoutAConflict() throws Exception {
        var registry =
                new SchemaRegistry(SchemaMigrations.builder().dropField(T, "legacy").build());
        var m = registry.migrations();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(
                                0,
                                fields("keep", Builtin.LONG, "legacy", Builtin.STRING),
                                values("keep", 1L, "legacy", "x")),
                        seg(1, fields("keep", Builtin.LONG), values("keep", 2L)));
        assertThat(events.get(0).getEventType().getField("legacy")).isNull();
        assertThat(events).extracting(e -> e.getLong("keep")).containsExactly(1L, 2L);
    }

    @Test
    void requiredFieldMissingInASegmentIsReportedOptionalIsNot() throws Exception {
        var required = SchemaMigrations.builder().required(T, "r").build();
        var registry = new SchemaRegistry(required);
        Path a = seg(0, fields("r", Builtin.LONG, "x", Builtin.LONG), values("r", 1L, "x", 1L));
        Path b = seg(1, fields("x", Builtin.LONG), values("x", 2L));
        Path out = dir.resolve("req.jfr");
        try (var reader = CombiningJFRReader.fromPaths(List.of(a, b)).setMigrations(required)) {
            var writer = new WritingJFRReader(reader, Files.newOutputStream(out));
            while (writer.readNextJFREvent() != null) {}
            writer.close();
            assertThat(writer.getSchemaConflicts())
                    .anySatisfy(
                            c -> {
                                assertThat(c.field()).isEqualTo("r");
                                assertThat(c.reason()).contains("required");
                            });
        }
        var optional = SchemaMigrations.builder().optional(T, "r").build();
        try (var reader = CombiningJFRReader.fromPaths(List.of(a, b)).setMigrations(optional)) {
            var writer = new WritingJFRReader(reader, Files.newOutputStream(out));
            while (writer.readNextJFREvent() != null) {}
            writer.close();
            assertThat(writer.getSchemaConflicts()).isEmpty();
        }
        assertThat(registry.migrations()).isSameAs(required);
    }

    @Test
    void ruleChainRenameThenConvertAcrossFourSegments() throws Exception {
        var m =
                SchemaMigrations.builder()
                        .renameField(T, "durationMs", "span")
                        .renameField(T, "elapsedMs", "durationMs")
                        .convert(T, "span", "ms-to-ns", Kind.of(Base.LONG))
                        .before(Instant.ofEpochSecond(0, SchemaTestSegments.BASE + 15_000_000_000L))
                        .defaultValue(T, "span", "-1")
                        .build();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(0, fields("elapsedMs", Builtin.LONG), values("elapsedMs", 1L)),
                        seg(1, fields("durationMs", Builtin.LONG), values("durationMs", 2L)),
                        seg(2, fields("span", Builtin.LONG), values("span", 3_000_000L)),
                        seg(3, fields("other", Builtin.LONG), values("other", 4L)));
        // elapsedMs -> durationMs -> duration, converted for the segments before 1.5; the last has
        // none: default
        assertThat(events)
                .extracting(e -> e.getLong("span"))
                .containsExactly(1_000_000L, 2_000_000L, 3_000_000L, -1L);
    }

    @Test
    void conflictingRulesAreRejectedWithAClearError() {
        assertThatThrownBy(
                        () ->
                                SchemaMigrations.builder()
                                        .renameField(T, "a", "b")
                                        .renameField(T, "a", "c")
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Conflicting renames of field");
        assertThatThrownBy(
                        () ->
                                SchemaMigrations.builder()
                                        .renameField(T, "a", "b")
                                        .renameField(T, "b", "a")
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cyclic");
        assertThatThrownBy(
                        () ->
                                SchemaMigrations.builder()
                                        .dropField(T, "a")
                                        .defaultValue(T, "a", "1")
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dropped field");
        assertThatThrownBy(
                        () -> SchemaMigrations.builder().required(T, "a").optional(T, "a").build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required and optional");
        assertThatThrownBy(
                        () ->
                                SchemaMigrations.builder()
                                        .defaultValue(T, "a", "1")
                                        .defaultValue(T, "a", "2")
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Conflicting rules");
        assertThatThrownBy(
                        () ->
                                SchemaMigrations.builder()
                                        .convert(T, "a", "no-such-converter", Kind.of(Base.LONG))
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown converter");
        assertThatThrownBy(
                        () ->
                                SchemaMigrations.builder()
                                        .renameType("x", "y")
                                        .renameType("y", "x")
                                        .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cyclic type renames");
    }

    @Test
    void rulesLoadFromProperties() {
        var p = new Properties();
        p.setProperty("migration.1", "rename-type cd.OldMig cd.Mig");
        p.setProperty("migration.2", "rename-field cd.Mig durationMs span");
        p.setProperty(
                "migration.10", "convert cd.Mig span ms-to-ns long before=2026-01-01T00:00:10Z");
        p.setProperty("migration.3", "default cd.Mig route \"no route\"");
        p.setProperty("migration.4", "drop cd.Mig legacy");
        var m = SchemaMigrations.fromProperties(p);
        assertThat(m.canonicalType("cd.OldMig")).isEqualTo("cd.Mig");
        assertThat(m.canonicalField("cd.Mig", "durationMs")).isEqualTo("span");
        assertThat(m.toString())
                .contains("default cd.Mig route no route")
                .contains("before 2026-01-01T00:00:10Z");
        p.setProperty("migration.5", "explode cd.Mig x");
        assertThatThrownBy(() -> SchemaMigrations.fromProperties(p))
                .hasMessageContaining("unknown command 'explode'");
        var bad = new Properties();
        bad.setProperty("rename", "x");
        assertThatThrownBy(() -> SchemaMigrations.fromProperties(bad))
                .hasMessageContaining("expected migration.<number>");
    }

    @Test
    void customConvertersCanBeRegistered() throws Exception {
        SchemaMigrations.registerConverter(
                "plus-one",
                v -> v instanceof Long l ? (Object) (l + 1) : SchemaTransitions.CONFLICT);
        var m =
                SchemaMigrations.builder()
                        .convert(T, "n", "plus-one", Kind.of(Base.LONG))
                        .before(Instant.ofEpochSecond(0, SchemaTestSegments.BASE + 5_000_000_000L))
                        .build();
        var events =
                combine(
                        dir,
                        T,
                        m,
                        seg(0, fields("n", Builtin.LONG), values("n", 1L)),
                        seg(1, fields("n", Builtin.LONG), values("n", 10L)));
        assertThat(events).extracting(e -> e.getLong("n")).containsExactly(2L, 10L);
    }
}
