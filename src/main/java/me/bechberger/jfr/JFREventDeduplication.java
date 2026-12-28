package me.bechberger.jfr;

import java.util.List;
import java.util.Objects;
import jdk.jfr.consumer.RecordedEvent;

/**
 * Deduplication for all events that represent (mostly) static properties, like flags or settings.
 */
public class JFREventDeduplication extends EventDeduplication {

    private final List<String> FLAG_EVENTS =
            List.of(
                    "jdk.IntFlag",
                    "jdk.UnsignedIntFlag",
                    "jdk.BooleanFlag",
                    "jdk.StringFlag",
                    "jdk.DoubleFlag",
                    "jdk.LongFlag",
                    "jdk.UnsignedLongFlag");
    private final List<String> SINGLETON_EVENTS =
            List.of(
                    "jdk.GCSurvivorConfiguration",
                    "jdk.GCTLABConfiguration",
                    "jdk.GCHeapConfiguration",
                    "jdk.YoungGenerationConfiguration",
                    "jdk.CPUInformation",
                    "jdk.OSInformation",
                    "jdk.JVMInformation",
                    "jdk.VirtualizationInformation",
                    "jdk.CodeCacheConfiguration",
                    "jdk.CPUTimeStampCounter",
                    "jdk.CompilerConfiguration");

    /**
     * Returns a stable, value-based string key from a field. JFR RecordedObject uses identity-based
     * equals/hashCode, so complex-type fields cannot be used as HashMap keys directly. Using
     * toString() gives a stable representation across JFR chunks.
     */
    private static String stableKey(RecordedEvent event, String field) {
        var value = event.getValue(field);
        return value == null ? "null" : value.toString();
    }

    public JFREventDeduplication(Configuration configuration) {
        // Statically-valued events: their payload never changes across a recording, so dropping
        // repeated observations loses no per-timestamp information. Deduped for ALL presets,
        // including "lossless".
        FLAG_EVENTS.forEach(this::putFlag);
        SINGLETON_EVENTS.forEach(this::putSingleton);

        // ModuleRequire: token = (source.name, requiredModule.name) — stable string key
        put(
                "jdk.ModuleRequire",
                e -> stableKey(e, "source") + "|" + stableKey(e, "requiredModule"),
                (a, b) -> true);
        // ModuleResolution: token = (exportedPackage, targetModule) — stable string key
        put(
                "jdk.ModuleResolution",
                e -> stableKey(e, "exportedPackage") + "|" + stableKey(e, "targetModule"),
                (a, b) -> true);

        // Per-chunk repeated events with a key field
        put("jdk.InitialEnvironmentVariable", "key", "value");
        put("jdk.InitialSystemProperty", "key", "value");
        put("jdk.InitialSecurityProperty", "key", "value");
        put("jdk.ActiveSetting", e -> e.getLong("id") + "/" + e.getString("name"), "value");
        // ModuleExport: token = (exportedPackage.name, targetModule.name) — stable string key
        put(
                "jdk.ModuleExport",
                e -> stableKey(e, "exportedPackage") + "|" + stableKey(e, "targetModule"),
                (a, b) -> true);

        // Agent events: endChunk, identical across chunks
        put("jdk.JavaAgent", "name", "options", "dynamic");
        put("jdk.NativeAgent", "name", "options", "dynamic", "path");

        // DeprecatedInvocation: endChunk, keyed by (method, invocationTime) — same call site
        // re-emitted at every chunk boundary; different call sites (same method, different time)
        // must NOT be merged.
        put(
                "jdk.DeprecatedInvocation",
                e -> stableKey(e, "method") + "|" + stableKey(e, "invocationTime"),
                (a, b) -> true);

        // FinalizerStatistics can legitimately repeat with identical payload across
        // different timestamps/chunks. Dropping these observations changes event counts
        // after condense+inflate roundtrips, so keep all entries.

        // ClassLoaderStatistics can also repeat unchanged across chunks and those
        // observations are still semantically relevant in strict round-trips.

        // Periodic time-series events: they are emitted repeatedly with (often) identical
        // payloads but at distinct timestamps. Deduping them is lossy — it drops those distinct
        // observations. The "lossless" preset must preserve every observation, so we only
        // register these de-duplicators for the non-lossless presets.
        if (!isLosslessPreset(configuration)) {
            registerPeriodicTimeSeries();
        }
    }

    /**
     * A lossless configuration (see {@link Configuration#isLossless()}, not its name) promises that
     * every event with a distinct timestamp survives a condense→inflate roundtrip, so it must not
     * deduplicate periodic time-series observations.
     */
    private static boolean isLosslessPreset(Configuration configuration) {
        return configuration != null && configuration.isLossless();
    }

    private void registerPeriodicTimeSeries() {
        // Periodic events that repeat per chunk with same values
        put(
                "jdk.NetworkUtilization",
                e -> stableKey(e, "networkInterface"),
                (a, b) ->
                        a.getLong("readRate") == b.getLong("readRate")
                                && a.getLong("writeRate") == b.getLong("writeRate"));
        put(
                "jdk.CompilerQueueUtilization",
                "compiler",
                "addedRate",
                "removedRate",
                "queueSize",
                "peakQueueSize",
                "addedCount",
                "removedCount",
                "totalAddedCount",
                "totalRemovedCount",
                "compilerThreadCount");
        put(
                "jdk.DirectBufferStatistics",
                e -> 0,
                (a, b) ->
                        a.getLong("maxCapacity") == b.getLong("maxCapacity")
                                && a.getLong("count") == b.getLong("count")
                                && a.getLong("totalCapacity") == b.getLong("totalCapacity")
                                && a.getLong("memoryUsed") == b.getLong("memoryUsed"));
        put("jdk.GCHeapMemoryPoolUsage", "name", "used", "committed", "max");

        // jdk.G1HeapRegionInformation is a set-valued periodic snapshot: every everyChunk tick
        // emits the COMPLETE per-region census. A region whose (index,type,start,used) is
        // unchanged since an earlier tick is still a member of the later snapshot, so row-deduping
        // across timestamps drops those rows and corrupts the completeness of every snapshot after
        // the first (there is no inflate-side re-expansion). Same failure mode as
        // jdk.JavaThreadStatistics below — keep all rows. (Bug 466)

        // NativeMemoryUsage is periodic (everyChunk), dedup by memory type
        put("jdk.NativeMemoryUsage", "type", "reserved", "committed");
        putSingleton("jdk.NativeMemoryUsageTotal");

        // NativeLibrary is periodic (everyChunk), dedup by name+addresses if unchanged
        put("jdk.NativeLibrary", "name", "baseAddress", "topAddress");

        // NativeLibraryLoad is a lifecycle event that can repeat (same library tried multiple
        // times, e.g. failed load retries). Dedup by (name, success) only for non-lossless.
        put("jdk.NativeLibraryLoad", "name", "success");

        // SystemProcess is emitted at each chunk boundary (snapshot of all running processes).
        // Dedup by (pid, commandLine) for non-lossless only.
        put("jdk.SystemProcess", "pid", "commandLine");

        // PhysicalMemory and SwapSpace are periodic: usedSize changes per chunk.
        putSingleton("jdk.PhysicalMemory");
        putSingleton("jdk.SwapSpace");

        // Singleton periodic events (one value per chunk, dedup if unchanged)
        putSingleton("jdk.GCConfiguration");
        putSingleton("jdk.ClassLoadingStatistics");
        // jdk.JavaThreadStatistics feeds the thread-count view — deduping same-value events
        // drops time-series rows from the view, making it appear the recording had fewer
        // data points than it did.  Keep all distinct-timestamp observations.
        putSingleton("jdk.CompilerStatistics");
        putSingleton("jdk.SymbolTableStatistics");
        putSingleton("jdk.StringTableStatistics");
        putSingleton("jdk.ResidentSetSize");

        // GC-related singleton periodic events
        putSingleton("jdk.ExceptionStatistics");
        putSingleton("jdk.GCHeapMemoryUsage");

        // ThreadCPULoad: per-thread, stable string token for eventThread
        put(
                "jdk.ThreadCPULoad",
                e -> stableKey(e, "eventThread"),
                (a, b) ->
                        Float.compare(a.getFloat("user"), b.getFloat("user")) == 0
                                && Float.compare(a.getFloat("system"), b.getFloat("system")) == 0);

        // CPULoad: singleton periodic, may repeat between chunks
        putSingleton("jdk.CPULoad");

        // ThreadAllocationStatistics: per-thread periodic, dedup when allocated bytes unchanged
        put(
                "jdk.ThreadAllocationStatistics",
                e -> stableKey(e, "thread"),
                (a, b) -> a.getLong("allocated") == b.getLong("allocated"));

        // FinalizerStatistics can legitimately repeat with identical payload across
        // different timestamps/chunks. Dropping these observations changes event counts
        // after condense+inflate roundtrips, so keep all entries.

        // JavaMonitorStatistics: singleton periodic event
        putSingleton("jdk.JavaMonitorStatistics");

        // ClassLoaderStatistics can also repeat unchanged across chunks and those
        // observations are still semantically relevant in strict round-trips.

        // CodeCacheStatistics: per code blob type
        put(
                "jdk.CodeCacheStatistics",
                e -> e.getString("codeBlobType"),
                (a, b) -> {
                    var type = a.getEventType();
                    for (var field : type.getFields()) {
                        var fieldName = field.getName();
                        if (fieldName.equals("startTime") || fieldName.equals("endTime")) {
                            continue;
                        }
                        if (!Objects.equals(a.getValue(fieldName), b.getValue(fieldName))) {
                            return false;
                        }
                    }
                    return true;
                });
    }

    private void putFlag(String flagType) {
        put(flagType, e -> e.getString("name"), "value");
    }

    private void putSingleton(String flagType) {
        put(
                flagType,
                e -> 0,
                (a, b) -> {
                    var type = a.getEventType();
                    for (var field : type.getFields()) {
                        var fieldName = field.getName();
                        if (fieldName.equals("startTime") || fieldName.equals("endTime")) {
                            continue;
                        }
                        if (!Objects.equals(a.getValue(fieldName), b.getValue(fieldName))) {
                            return false;
                        }
                    }
                    return true;
                });
    }
}
