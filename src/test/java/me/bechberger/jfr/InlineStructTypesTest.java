package me.bechberger.jfr;

import static org.junit.jupiter.api.Assertions.*;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import jdk.jfr.Recording;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openjdk.jmc.common.item.IItem;
import org.openjdk.jmc.common.item.IItemCollection;
import org.openjdk.jmc.common.item.IItemIterable;
import org.openjdk.jmc.common.item.ItemFilters;
import org.openjdk.jmc.common.unit.IQuantity;
import org.openjdk.jmc.common.util.IPreferenceValueProvider;
import org.openjdk.jmc.flightrecorder.JfrLoaderToolkit;
import org.openjdk.jmc.flightrecorder.jdk.JdkAttributes;
import org.openjdk.jmc.flightrecorder.rules.IResult;
import org.openjdk.jmc.flightrecorder.rules.jdk.memory.IncreasingMetaspaceLiveSetRule;

/**
 * The JDK writes some struct types inline instead of into a constant pool (e.g. {@code
 * jdk.types.MetaspaceSizes} in {@code jdk.MetaspaceSummary}). JMC only exposes inline structs as
 * attributes like {@code metaspace:used}: inflate wrote every struct into a constant pool, so JMC's
 * rule IncreasingMetaspaceLiveSet failed with a NullPointerException.
 */
public class InlineStructTypesTest {

    @TempDir Path dir;

    private Path jfr;

    @BeforeEach
    void record() throws Exception {
        jfr = dir.resolve("gc.jfr");
        try (var r = new Recording()) {
            r.enable("jdk.MetaspaceSummary");
            r.enable("jdk.GCHeapSummary");
            r.enable("jdk.GarbageCollection");
            r.start();
            for (int i = 0; i < 3; i++) {
                System.gc();
            }
            r.stop();
            r.dump(jfr);
        }
    }

    private Path condenseAndInflate(Path jfr) throws Exception {
        Path cjfr = dir.resolve("gc.cjfr");
        try (OutputStream os = Files.newOutputStream(cjfr);
                var out =
                        new CondensedOutputStream(
                                os,
                                new StartMessage(
                                        me.bechberger.jfr.cli.Constants.FORMAT_VERSION,
                                        "test",
                                        "0",
                                        Configuration.LOSSLESS.name(),
                                        me.bechberger.condensed.Compression.DEFAULT))) {
            var w = new BasicJFRWriter(out, Configuration.LOSSLESS);
            w.processJFRFile(jfr);
            w.close();
        }
        Path inflated = dir.resolve("gc.inflated.jfr");
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), inflated);
        }
        return inflated;
    }

    private static List<IQuantity> metaspaceUsed(Path jfr) throws Exception {
        IItemCollection items =
                JfrLoaderToolkit.loadEvents(jfr.toFile())
                        .apply(ItemFilters.type("jdk.MetaspaceSummary"));
        List<IQuantity> result = new ArrayList<>();
        for (IItemIterable iterable : items) {
            var accessor = JdkAttributes.GC_METASPACE_USED.getAccessor(iterable.getType());
            assertNotNull(accessor, "metaspace:used attribute of " + iterable.getType());
            for (IItem item : iterable) {
                result.add(accessor.getMember(item));
            }
        }
        return result;
    }

    @Test
    void metadataNamesTheInlineStructTypes() {
        var inline = BasicJFRWriter.readChunkInlineStructTypes(jfr);
        assertTrue(inline.contains("jdk.types.MetaspaceSizes"), inline.toString());
        assertTrue(inline.contains("jdk.types.VirtualSpace"), inline.toString());
        assertFalse(inline.contains("java.lang.Thread"), inline.toString());
        assertFalse(inline.contains("jdk.types.StackTrace"), inline.toString());
        assertEquals(inline, BasicJFRWriter.currentJVMInlineStructTypes());
    }

    @Test
    void jmcSeesTheMetaspaceAttributesAfterARoundTrip() throws Exception {
        var original = metaspaceUsed(jfr);
        assertFalse(original.isEmpty());
        assertEquals(original, metaspaceUsed(condenseAndInflate(jfr)));
    }

    @Test
    void increasingMetaspaceLiveSetRuleEvaluates() throws Exception {
        var items = JfrLoaderToolkit.loadEvents(condenseAndInflate(jfr).toFile());
        var evaluation =
                new IncreasingMetaspaceLiveSetRule()
                        .createEvaluation(items, IPreferenceValueProvider.DEFAULT_VALUES, null);
        evaluation.run();
        IResult result = evaluation.get();
        assertNotNull(result);
    }
}
