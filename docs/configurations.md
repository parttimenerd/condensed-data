---
title: Configuration Reference
---

# Configuration Reference

!!! success "Default is usually right"
    For 95% of production deployments, use `default` (the agent default)
    with `LZ4FRAMED` compression (also the default). You do not need to change this.
    The rest of this page exists for the 5% who need tighter compression or full
    nanosecond fidelity.

## Two independent axes

`cjfr` has **two orthogonal knobs**, and it helps to keep them separate:

1. **Condenser config** (`--condenser-config`) — *what data is reduced.* This is a
   one-way, lossy transform applied while reading JFR events: dropping precision,
   combining events, trimming stacks. Reduced data cannot be recovered on inflation.
2. **Compression** (`--compression`, `--compression-level`) — *how the resulting
   byte stream is packed.* This is fully lossless and reversible; it only affects
   file size and CPU, never the data that comes back out.

You can mix any config with any compression. The condenser config is the bigger
size lever; compression on top is incremental.

## Condenser Configurations

The `--condenser-config` flag controls how aggressively JFR events are reduced.
All configurations produce valid `.cjfr` files. Loss is one-way: data reduced
during condensing cannot be recovered on inflation.

For GC profiling, `default` is the right choice for almost all production
deployments; it preserves all GC pause durations, heap sizes, promotion data,
and allocation rates at millisecond precision, which is far more than enough for
GC tuning and capacity planning.

### `lossless`

Full fidelity. Every event that is written has exactly the fields it had in the
recording, nanosecond `startTime` and microsecond-or-finer duration included.
Combining events (see [Combined events](#combined-events)) only changes how they
are stored; inflate restores them field for field.

**What "lossless" guarantees:** for every event type the condenser writes, condense
followed by inflate returns the same events with the same field values, including
the exact start time of every single event, and the same stack traces (unlimited
depth, with line numbers and BCI).

**What it intentionally does not keep:**

- Repeated copies of static configuration events inside one recording are
  written once (JVM and OS information, flags, system properties, environment
  variables, module and agent events, `jdk.ActiveSetting`, ...). Their payload is
  identical, so only the repetition is lost, which is the case for all presets.
- `jdk.G1HeapRegionTypeChange` events with `from == to` carry no information and
  are dropped.
- The order of events that are combined into one record (for example the ages of
  one GC) is the order in which they were stored, not the order of the source file.
- `jdk.G1HeapRegionTypeChange` events are grouped per transition and do not store
  a start time of their own (the event is off in `default.jfc` and `profile.jfc`).
- Files written by a version before format version 3 contain
  `jdk.TenuringDistribution` events whose ages all share the first age's start
  time. They still inflate as before; that shift cannot be undone.

Periodic time series (`jdk.NetworkUtilization`, `jdk.GCHeapMemoryUsage`, ...) are
**not** reduced to change-only in this preset: every observation is kept.

**Sizes (with LZ4FRAMED, the default compression):** ~8–42% of the original JFR. Lower for gc_details-heavy recordings (~17% on G1 renaissance); higher for sparse gc-only profiles (~41%).

**Use when:**
- You need exact nanosecond timestamps
- You need source-file line numbers and bytecode index (BCI) in stack frames
- You need per-allocation object sizes in TLAB/PLAB events
- You need stacks deeper than 32 frames
- You are doing forensic analysis or benchmarking

**Preserved:** nanosecond timestamps, microsecond durations, full stack traces (unlimited depth), exact memory sizes (lossless integer), all allocation events, all exception events, all PLAB promotion events.

**Removed:** provably empty events (e.g. G1HeapRegionTypeChange events with no change) and repeated copies of static configuration events.

---

### `default`

Conservative lossy compression. Human-readable precision is fully preserved.
Loses sub-millisecond timestamp precision, BCI/line numbers in stacks, and very
short or zero-valued GC data.

**Sizes (with LZ4FRAMED, the default compression):** ~4–17% of the original JFR. Lower for gc_details-heavy recordings (~7% on G1 renaissance); higher for sparse gc-only profiles (~17%).

**Use when:**
- Production long-term storage and capacity planning
- GC tuning (pause durations, heap sizes, promotion data are all accurate)
- You want a ~2× size saving over `lossless` with minimal analytical impact

**Defaults to:** the Java agent (`-javaagent:cjfr.jar=start,...`)

**Changes from `lossless`:**

| Field | `lossless` | `default` |
|---|---|---|
| Timestamp resolution | nanosecond | millisecond |
| Duration resolution | nanosecond | microsecond |
| Memory sizes | lossless integer | bfloat16 (~0.4% relative error, e.g. ±4 MB on a 1 GB heap) |
| Stack depth limit | unlimited | 32 frames |
| BCI / source line in stacks | yes | no |
| Zero-count tenured ages | included | dropped |
| Sub-threshold GC pauses | included | dropped |
| PLAB promotion events (`jdk.PromoteObject*PLAB`) | per-event, start times exact | combined per GC, one start time per record |
| Unnecessary addresses | included | dropped |

*bfloat16: 16-bit brain floating-point format used for heap size fields. PLAB: Promotion Local Allocation Buffer; per-thread buffer used during young-to-old promotion in G1GC. BCI: bytecode index (position within a method's bytecode, used for precise source-line mapping).*

---

### `reduced`

Aggressive lossy compression. Suitable for bulk archival and fleet-wide
recordings where storage cost outweighs per-event granularity.

**Sizes (with LZ4FRAMED, the default compression):** ~1–11% of the original JFR. Lower for gc_details-heavy recordings (~4% on G1, ~1.4% on ZGC renaissance); higher for sparse gc-only profiles (~11%).

**Use when:**
- Fleet-wide continuous recording where storage is expensive
- You only need aggregate metrics (total GC time, pause percentiles, heap trend)
- You can tolerate losing per-allocation object sizes and per-exception events

**Changes from `default`:**

| Field | `default` | `reduced` |
|---|---|---|
| Stack depth limit | 32 frames | 16 frames |
| Type info in stack frames | yes | no |
| ObjectAllocationSample events | per-event | combined into buckets |
| TLAB/PLAB allocation sizes | per-event | summed |
| Exception events | per-event | combined (same exception class) |
| G1 heap region changes | per-event | combined |
| MonitorEnter / ThreadPark | per-event | combined |

*TLAB: Thread-Local Allocation Buffer; fast-path per-thread allocation region; TLAB/PLAB events record individual object allocation sizes. Combined means only the total bytes allocated per rotation interval is preserved.*

---

### Config Summary Table

| Feature | `lossless` | `default` | `reduced` |
|---|---|---|---|
| Size (% of JFR, with LZ4FRAMED) | 8–42% | 4–17% | 1–11% |
| Nanosecond timestamps | ✓ | ✗ (ms) | ✗ (ms) |
| Source line / BCI in stacks | ✓ | ✗ | ✗ |
| Stack depth | unlimited | 32 | 16 |
| Per-allocation object size | ✓ | ✓ | ✗ (summed) |
| Per-exception events | ✓ | ✓ | ✗ (combined) |
| GC pause durations | ✓ | ✓ | ✓ |
| Heap sizes | ✓ | ✓ (bfloat16) | ✓ (bfloat16) |
| Safe for `cjfr inflate` | ✓ | ✓* | ✓* |

*Inflated output reflects the reduced precision (e.g. ms-resolution timestamps,
no BCI). Inflation does not restore lost data; it only converts the format.

---

### Raw flag table

The boolean reduction flags behind each preset, generated from the code
(`Configuration.toFlagTable()`) and verified in `ConfigurationDocTest`. **Do not
edit this table manually** — it is regenerated automatically by the test suite:

<!-- BEGIN GENERATED FLAG TABLE -->
| flag | lossless | default | reduced |
| --- | --- | --- | --- |
| memoryAsBFloat16 | no | yes | yes |
| ignoreUnnecessaryEvents | yes | yes | yes |
| useSpecificHashesAndRefs | yes | yes | yes |
| combineEventsWithoutDataLoss | yes | yes | yes |
| combinePLABPromotionEvents | no | yes | yes |
| combineObjectAllocationSampleEvents | no | no | yes |
| sumObjectSizes | no | no | yes |
| ignoreZeroSizedTenuredAges | no | yes | yes |
| ignoreTooShortGCPauses | no | yes | yes |
| removeBCIAndLineNumberFromStackFrames | no | yes | yes |
| removeTypeInformationFromStackFrames | no | no | yes |
| removeUnnecessaryAddresses | no | yes | yes |
| combineExceptionEvents | no | no | yes |
| combineG1HeapRegionTypeChangeEvents | yes | yes | yes |
| combineBlockingEvents | no | no | yes |
| combineThreadParkLossless | yes | yes | yes |
| dropGCWorkerThreadFromGCPhaseParallel | no | no | yes |
<!-- END GENERATED FLAG TABLE -->

---

### Combined events

Several events are stored in a combined form: one record per GC (or per time
bucket) instead of one record per event. This is the biggest size lever after
timestamp precision. What survives inflation depends on the preset. "Enabled by
default" refers to `default.jfc` and `profile.jfc` of the JDK (`gc=normal`).

**Introduced in format version 3:** exact `jdk.TenuringDistribution` times in `lossless`.

| Event(s) | What is merged and how | `lossless` | `default` | `reduced` | Enabled by default |
|---|---|---|---|---|---|
| `jdk.TenuringDistribution` | A GC writes one event per object age, all within a fraction of a millisecond. They are stored as one record per `gcId` with a map age to size (plus, in `lossless`, each age's start-time delta to the first event as a varint). | Exact: every age keeps its own nanosecond start time and size | All ages get the first event's time (millisecond resolution anyway); zero-sized ages are dropped | same as `default` | yes (both) |
| `jdk.PromoteObjectInNewPLAB`, `jdk.PromoteObjectOutsidePLAB` | Per GC, grouped by object class, tenuring age, PLAB size and thread; object sizes are listed per group. | Not combined: every event is stored as is | Combined: per-event start times are replaced by the GC's time; sizes, class, age, thread and PLAB size stay | same as `default` | no (both; only matters if you enable them) |
| `jdk.GCHeapSummary`, `jdk.G1HeapSummary`, `jdk.MetaspaceSummary`, `jdk.PSHeapSummary` | The Before GC and After GC events of one GC are stored as one record keyed by `when`. | Exact, each keeps its own start time | Exact start times (rounded to ms), sizes as bfloat16 | same as `default` | yes (both) |
| `jdk.GCPhasePause*`, `jdk.GCPhaseConcurrent*`, `jdk.GCReferenceStatistics`, `jdk.ObjectCount*`, ... | Grouped per GC id and phase name, per-phase start time and thread are kept in the entries. | Exact | Exact up to ms resolution; too-short pauses dropped | same as `default` | yes (both) |
| `jdk.G1HeapRegionTypeChange`, `jdk.G1HeapRegionInformation` | Grouped per next GC id and region transition. | Regions and fields exact; per-event start time of type changes is not stored | same | same | no (both) |
| `jdk.ThreadPark` | Grouped per parked class; each occurrence keeps start time, duration, thread, stack trace and timeout. | Exact | Exact (ms resolution) | Combined: only durations per parked class | yes (both) |
| `jdk.ObjectAllocationSample` | `default`: grouped per (class, stack trace) with an array of weights. `reduced`: summed per class and next GC id. | Not combined | Per-event timestamps are lost, weights and stacks stay | Only the summed weight per class and GC remains | yes (both) |
| `jdk.JavaExceptionThrow`, `jdk.JavaErrorThrow` | `reduced`: counted per exception class. | Not combined | Not combined | Count per class; message, thread, stack and times are lost | no (both) |
| `jdk.JavaMonitorEnter/Wait`, `jdk.ThreadSleep` | `reduced`: grouped per monitor class (or sleep time) with the durations. | Not combined | Not combined | Durations per key; start times, threads and stacks are lost | yes (both) |
| Periodic time series (`jdk.NetworkUtilization`, `jdk.CompilerQueueUtilization`, `jdk.DirectBufferStatistics`, `jdk.GCHeapMemoryPoolUsage`, `jdk.GCHeapMemoryUsage`, `jdk.CPULoad`, ...) | Not combined, but repeated observations with an unchanged payload are dropped ("change-only"). | All observations kept | Change-only | Change-only | mostly yes |
| Static events (flags, JVM/OS/CPU information, system properties, modules, agents, `jdk.ActiveSetting`) | Repeats within one recording are written once. | Deduplicated | Deduplicated | Deduplicated | yes |

Notes:

- *Inflate restores the stored form, not the lost data.* A record that dropped a
  per-event time inflates to events that all carry the record's time.
- Files written by format versions 1 and 2 stay readable. In particular, a
  `lossless` file from before format version 3 inflates its tenuring events with
  the shared first start time, and its PLAB promotion events in combined form.
- `gc-log` is derived from `lossless` but uses microsecond timestamps; it
  combines PLAB promotion events like `default`.

---

## Compression Algorithms

The `--compression` flag selects the inner byte-stream compression. This is
independent of event reduction above.

```
cjfr condense --compression=<value> recording.jfr
```

Accepted values: `NONE`, `GZIP`, `LZ4FRAMED`.

!!! note
    The `.cjfr` format reserves space for additional algorithms, but only
    `NONE`, `GZIP`, and `LZ4FRAMED` are implemented. Passing any other value is
    rejected by the CLI.

| Value | Speed (write) | Speed (read) | Ratio | Use case |
|---|---|---|---|---|
| `LZ4FRAMED` (default) | Very fast | Very fast | Good | Agent recording, streaming, frequent reads |
| `GZIP` | Slow | Moderate | Good | Long-term archive; compatible with standard gzip tooling |
| `NONE` | Instant | Instant | None | Benchmarking the condenser itself; transport with built-in compression |

`LZ4FRAMED` uses block-independent framing: each block can be decompressed
independently. This makes recordings resilient to partial file corruption and
allows streaming reads without buffering the entire file.

### Compression level

`--compression-level` selects how hard the compressor works:
`FAST`, `MEDIUM`, `HIGH_COMPRESSION` (default), `MAX_COMPRESSION`. Higher levels
trade write CPU for a smaller file; they do not change the data or the read path.
The chosen level is recorded in the file's start header, so tools can report it.

### Archiving: `reduced` + `MAX_COMPRESSION`

For cold, long-term archives where write time is irrelevant and every byte counts,
combine the `reduced` config with `MAX_COMPRESSION`:

```
cjfr condense --condenser-config reduced --compression-level MAX_COMPRESSION recording.jfr archive.cjfr
```

### Combining config and compression

Compression and condenser config are independent knobs. The biggest size reduction
comes from choosing the condenser config; compression on top is incremental.

| Config + Algorithm | Approx. % of original JFR |
|---|---|
| `lossless` + `LZ4FRAMED` | 8–42% |
| `lossless` + `GZIP` | 7–35% |
| `default` + `LZ4FRAMED` | 4–17% |
| `default` + `GZIP` | 3–15% |
| `reduced` + `LZ4FRAMED` | 1–11% |
| `reduced` + `GZIP` | 1–10% |

*Lower bound = gc_details-heavy workloads (many events); upper bound = sparse gc-only profiles. Measured on renaissance benchmarks.*

For most production deployments: `default` + `LZ4FRAMED` (the agent
default) is the right choice; fast writes, fast reads, 4–17% of original size
depending on workload type.
