package me.bechberger.jfr.regression;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import me.bechberger.condensed.Compression;
import me.bechberger.condensed.CondensedInputStream;
import me.bechberger.condensed.CondensedOutputStream;
import me.bechberger.condensed.Message.StartMessage;
import me.bechberger.femtocli.RunResult;
import me.bechberger.jfr.BasicJFRReader;
import me.bechberger.jfr.BasicJFRWriter;
import me.bechberger.jfr.Configuration;
import me.bechberger.jfr.WritingJFRReader;
import me.bechberger.jfr.cli.Constants;
import me.bechberger.jfr.cli.JFRCLI;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Public CLI and in-memory/streaming API contracts. Fixtures are intentionally tiny. */
class CliAndStreamContractsTest {
    @Name("r20.Marker")
    public static class Marker extends Event {
        public int id;
        public String text;
        public double number;
        public float ratio;
    }

    static Path root;
    static Path source;
    static final AtomicInteger IDS = new AtomicInteger();

    @BeforeAll
    static void fixture(@TempDir Path tmp) throws Exception {
        root = tmp;
        source = tmp.resolve("source with space-ü.jfr");
        try (Recording r = new Recording()) {
            r.enable("r20.Marker").withoutStackTrace();
            r.start();
            for (int i = 0; i < 3; i++) {
                var e = new Marker();
                e.id = i;
                e.text = i == 0 ? "controls\u0000\b\f\u0001-end-雪" : "snowman-☃-value-" + i;
                e.number = i == 0 ? Double.NaN : i + 0.25;
                e.ratio = i == 0 ? Float.POSITIVE_INFINITY : i + 0.5f;
                e.commit();
            }
            r.stop();
            r.dump(source);
        }
        assertThat(markers(source)).isEqualTo(3);
        try (var rf = new RecordingFile(source)) {
            boolean checked = false;
            while (rf.hasMoreEvents() && !checked) {
                var e = rf.readEvent();
                if (e.getEventType().getName().equals("r20.Marker") && e.getInt("id") == 0) {
                    assertThat(e.getString("text")).isEqualTo("controls\u0000\b\f\u0001-end-雪");
                    assertThat(e.getDouble("number")).isNaN();
                    assertThat(e.getFloat("ratio")).isEqualTo(Float.POSITIVE_INFINITY);
                    checked = true;
                }
            }
            assertThat(checked).isTrue();
        }
    }

    static Path dir() throws IOException {
        return Files.createDirectory(root.resolve("case-" + IDS.incrementAndGet()));
    }

    static RunResult cli(String... args) {
        return JFRCLI.runCapturedWithDispatch(args);
    }

    static String shortError(RunResult result) {
        String s = result.out() + "\n" + result.err();
        return s.length() <= 1600 ? s : s.substring(0, 1600);
    }

    static void noStackTrace(RunResult result) {
        assertThat(result.err())
                .as(shortError(result))
                .doesNotContain("\tat me.bechberger", "\tat java.", "Exception in thread");
    }

    static long markers(Path jfr) throws IOException {
        long n = 0;
        try (var rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                if (rf.readEvent().getEventType().getName().equals("r20.Marker")) n++;
            }
        }
        return n;
    }

    static List<Path> files(Path directory) throws IOException {
        try (Stream<Path> s = Files.walk(directory)) {
            return s.filter(Files::isRegularFile).sorted().toList();
        }
    }

    static Path condense(Path input, Path output, Compression compression) {
        RunResult r =
                cli(
                        "condense",
                        "--force",
                        "--compression",
                        compression.name(),
                        "--condenser-config",
                        "lossless",
                        input.toString(),
                        output.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        noStackTrace(r);
        return output;
    }

    static Path inflate(Path input, Path output) {
        RunResult r = cli("inflate", "--force", input.toString(), output.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        noStackTrace(r);
        return output;
    }

    @Test
    void helpAndUnknownFlagsForEveryCommand() {
        for (String command : JFRCLI.subCommandNames()) {
            RunResult help = cli(command, "--help");
            assertThat(help.exitCode()).as(command + ": " + shortError(help)).isZero();
            noStackTrace(help);
            if (!command.equals("agent")) {
                RunResult unknown = cli(command, "--definitely-not-an-option");
                assertThat(unknown.exitCode())
                        .as(command + ": " + shortError(unknown))
                        .isEqualTo(2);
                noStackTrace(unknown);
            }
        }
        assertThat(cli("--help").exitCode()).isZero();
        assertThat(cli("--definitely-not-an-option").exitCode()).isEqualTo(2);
    }

    @Test
    void agentUnknownFlagIsArgumentErrorNotTargetDiscovery() {
        RunResult r = cli("agent", "--definitely-not-an-option");
        assertThat(r.exitCode()).as(shortError(r)).isEqualTo(2);
        assertThat(r.err()).contains("Unknown option");
        assertThat(r.out() + r.err()).doesNotContain("Currently running JVMs");
    }

    @Test
    void everyCompressionInflatesToJfrAcceptedByJdkSummary() throws Exception {
        Path d = dir();
        for (Compression c : Compression.values()) {
            Path cjfr = condense(source, d.resolve(c + ".cjfr"), c);
            Path jfr = inflate(cjfr, d.resolve(c + ".jfr"));
            assertThat(markers(jfr)).as(c.name()).isEqualTo(3);
            Process p =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "jfr")
                                            .toString(),
                                    "summary",
                                    jfr.toString())
                            .redirectErrorStream(true)
                            .start();
            String log = new String(p.getInputStream().readNBytes(4096));
            p.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            assertThat(p.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(c + ": " + log).isZero();
        }
    }

    @Test
    void namesWithSpacesUnicodeAndNestedOutputDirectories() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("new parent/child/a b-雪.cjfr"), Compression.DEFAULT);
        Path jfr = inflate(cjfr, d.resolve("other parent/child/back b-雪.jfr"));
        assertThat(markers(jfr)).isEqualTo(3);
    }

    @Test
    void missingEmptyAndDirectoryInputsFailCleanlyWithoutArtifacts() throws Exception {
        Path d = dir();
        Path emptyJfr = Files.write(d.resolve("empty.jfr"), new byte[0]);
        Path emptyCjfr = Files.write(d.resolve("empty.cjfr"), new byte[0]);
        Path folder = Files.createDirectory(d.resolve("folder"));
        List<String[]> calls =
                List.of(
                        new String[] {
                            "condense",
                            d.resolve("missing.jfr").toString(),
                            d.resolve("a.cjfr").toString()
                        },
                        new String[] {
                            "condense", emptyJfr.toString(), d.resolve("b.cjfr").toString()
                        },
                        new String[] {
                            "inflate",
                            d.resolve("missing.cjfr").toString(),
                            d.resolve("a.jfr").toString()
                        },
                        new String[] {
                            "inflate", emptyCjfr.toString(), d.resolve("b.jfr").toString()
                        },
                        new String[] {"summary", emptyCjfr.toString()},
                        new String[] {"print", emptyCjfr.toString()},
                        new String[] {"metadata", emptyCjfr.toString()},
                        new String[] {"view", "r20.Marker", emptyCjfr.toString()},
                        new String[] {"summary", folder.toString()},
                        new String[] {"metadata", folder.toString()});
        for (String[] args : calls) {
            RunResult r = cli(args);
            assertThat(r.exitCode()).as(Arrays.toString(args) + ": " + shortError(r)).isNotZero();
            assertThat(r.err()).as(Arrays.toString(args)).isNotBlank();
            noStackTrace(r);
        }
        assertThat(files(d)).containsOnly(emptyJfr, emptyCjfr);
    }

    @Test
    void failedForcedConversionsPreserveOldOutputAndDeleteTemporaryFiles() throws Exception {
        Path d = dir();
        Path bad = Files.write(d.resolve("bad.jfr"), new byte[] {1, 2, 3, 4});
        Path oldCjfr =
                Files.writeString(d.resolve("old.cjfr"), "old-cjfr", StandardOpenOption.CREATE_NEW);
        RunResult c =
                cli("condense", "--force", source.toString(), bad.toString(), oldCjfr.toString());
        assertThat(c.exitCode()).as(shortError(c)).isNotZero();
        noStackTrace(c);
        assertThat(Files.readString(oldCjfr)).isEqualTo("old-cjfr");

        Path good = condense(source, d.resolve("good.cjfr"), Compression.NONE);
        Path badCjfr = Files.write(d.resolve("bad.cjfr"), Files.readAllBytes(good));
        byte[] bytes = Files.readAllBytes(badCjfr);
        bytes[bytes.length / 2] ^= 0x40;
        Files.write(badCjfr, bytes);
        Path oldJfr =
                Files.writeString(d.resolve("old.jfr"), "old-jfr", StandardOpenOption.CREATE_NEW);
        RunResult i =
                cli("inflate", "--force", good.toString(), badCjfr.toString(), oldJfr.toString());
        assertThat(i.exitCode()).as(shortError(i)).isNotZero();
        noStackTrace(i);
        assertThat(Files.readString(oldJfr)).isEqualTo("old-jfr");
        assertThat(files(d)).containsExactlyInAnyOrder(bad, oldCjfr, good, badCjfr, oldJfr);
    }

    @Test
    void condenseIsRepeatableWithoutAndWithForce() throws Exception {
        Path d = dir();
        Path out = d.resolve("out.cjfr");
        condense(source, out, Compression.DEFAULT);
        byte[] first = Files.readAllBytes(out);
        RunResult second = cli("condense", source.toString(), out.toString());
        assertThat(second.exitCode()).isNotZero();
        assertThat(second.err()).contains("--force");
        assertThat(out).hasBinaryContent(first);
        condense(source, out, Compression.DEFAULT);
        assertThat(out).hasBinaryContent(first);
        RunResult sum = cli("summary", "--json", out.toString());
        assertThat(sum.exitCode()).as(shortError(sum)).isZero();
        assertThat(sum.out()).contains("\"count\"");
    }

    @Test
    void symlinkInputsAndAliasedSymlinkOutputDoNotDestroyInput() throws Exception {
        Path d = dir();
        Path inputLink = Files.createSymbolicLink(d.resolve("input link.jfr"), source);
        Path outputLink = Files.createSymbolicLink(d.resolve("output link.cjfr"), source);
        RunResult r = cli("condense", "--force", inputLink.toString(), outputLink.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        assertThat(markers(source)).isEqualTo(3);
        assertThat(outputLink).isRegularFile();
        assertThat(Files.isSymbolicLink(outputLink)).isFalse();
        Path back = inflate(outputLink, d.resolve("back.jfr"));
        assertThat(markers(back)).isEqualTo(3);
    }

    @Test
    void readOnlyAndDirectoryOutputsFailWithoutChangingThem() throws Exception {
        if (!Files.getFileStore(dir()).supportsFileAttributeView("posix")) return;
        Path d = dir();
        Path ro = Files.writeString(d.resolve("readonly.cjfr"), "sentinel");
        Files.setPosixFilePermissions(
                ro, Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ));
        RunResult r = cli("condense", "--force", source.toString(), ro.toString());
        assertThat(r.exitCode()).as(shortError(r)).isNotZero();
        noStackTrace(r);
        assertThat(Files.readString(ro)).isEqualTo("sentinel");
        Path nonempty = Files.createDirectory(d.resolve("nonempty.cjfr"));
        Files.writeString(nonempty.resolve("keep"), "keep");
        RunResult rd = cli("condense", "--force", source.toString(), nonempty.toString());
        assertThat(rd.exitCode()).as(shortError(rd)).isNotZero();
        noStackTrace(rd);
        assertThat(nonempty.resolve("keep")).hasContent("keep");
        assertThat(files(d))
                .allSatisfy(p -> assertThat(p.getFileName().toString()).doesNotEndWith(".tmp"));
    }

    @Test
    void contradictoryPrintFormatsAreRejectedInsteadOfSilentlyChoosingOne() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("in.cjfr"), Compression.DEFAULT);
        RunResult r = cli("print", "--json", "--xml", cjfr.toString());
        assertThat(r.exitCode()).as(shortError(r)).isEqualTo(2);
    }

    @Test
    void printJsonEscapesEveryJsonControlCharacterWithoutChangingText() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("in.cjfr"), Compression.NONE);
        RunResult r = cli("print", "--json", "--events", "r20.Marker", cjfr.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        var parsed = (java.util.Map<?, ?>) me.bechberger.util.json.JSONParser.parse(r.out());
        var recording = (java.util.Map<?, ?>) parsed.get("recording");
        var event = (java.util.Map<?, ?>) ((java.util.List<?>) recording.get("events")).get(0);
        String text = (String) ((java.util.Map<?, ?>) event.get("values")).get("text");
        assertThat(text).isEqualTo("controls\u0000\b\f\u0001-end-雪");
    }

    @Test
    void printXmlDoesNotEmitForbiddenXml10Characters() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("in.cjfr"), Compression.NONE);
        RunResult r = cli("print", "--xml", "--events", "r20.Marker", cjfr.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        var factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        var document =
                factory.newDocumentBuilder()
                        .parse(new org.xml.sax.InputSource(new java.io.StringReader(r.out())));
        assertThat(document.getDocumentElement().getTagName()).isEqualTo("recording");
    }

    @Test
    void viewJsonEscapesControlsAndRepresentsNonFiniteNumbersAsValidJson() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("in.cjfr"), Compression.NONE);
        RunResult r = cli("view", "r20.Marker", "--json", cjfr.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        var parsed = (java.util.List<?>) me.bechberger.util.json.JSONParser.parse(r.out());
        var row = (java.util.Map<?, ?>) parsed.get(0);
        assertThat((String) row.get("text")).isEqualTo("controls\u0000\b\f\u0001-end-雪");
        assertThat(row.get("number")).isNull();
        assertThat(row.get("ratio")).isNull();
    }

    @Test
    void normalPrintSummaryViewMetadataAndSliceWork() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("in.cjfr"), Compression.DEFAULT);
        for (String[] args :
                List.of(
                        new String[] {"print", "--json", "--events", "r20.Marker", cjfr.toString()},
                        new String[] {"print", "--xml", "--events", "r20.Marker", cjfr.toString()},
                        new String[] {"summary", "--json", cjfr.toString()},
                        new String[] {"view", "r20.Marker", "--json", cjfr.toString()},
                        new String[] {"metadata", "--events", "r20.Marker", cjfr.toString()})) {
            RunResult r = cli(args);
            assertThat(r.exitCode()).as(Arrays.toString(args) + ": " + shortError(r)).isZero();
            noStackTrace(r);
        }
        String start = java.time.Instant.now().minusSeconds(3600).toString();
        String end = java.time.Instant.now().plusSeconds(3600).toString();
        Path sliced = d.resolve("slice.jfr");
        RunResult r =
                cli(
                        "inflate",
                        "--slice",
                        "--start",
                        start,
                        "--end",
                        end,
                        cjfr.toString(),
                        sliced.toString());
        assertThat(r.exitCode()).as(shortError(r)).isZero();
        assertThat(markers(sliced)).isEqualTo(3);
    }

    @Test
    void benchmarkDoesNotLeaveFailedCondensedOutputAndCleansSuccessfulOutput() throws Exception {
        Path benchmark = Path.of("benchmark").toAbsolutePath();
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.notExists(benchmark),
                "do not replace an existing developer benchmark folder");
        Files.createDirectory(benchmark);
        try {
            Files.copy(source, benchmark.resolve("good.jfr"));
            Files.writeString(
                    benchmark.resolve("benchmark_times.txt"), "good.jfr,test,default,1,0\n");
            RunResult good =
                    cli("benchmark", "--csv", "--configuration", "lossless", "--regexp", "good");
            assertThat(good.exitCode()).as(shortError(good)).isZero();
            assertThat(benchmark.resolve("good.jfr_lossless.cjfr")).doesNotExist();

            Files.write(benchmark.resolve("bad.jfr"), new byte[] {7, 6, 5, 4});
            Files.writeString(
                    benchmark.resolve("benchmark_times.txt"),
                    "good.jfr,test,default,1,0\nbad.jfr,test,default,1,0\n");
            RunResult bad =
                    cli("benchmark", "--csv", "--configuration", "lossless", "--regexp", "bad");
            assertThat(bad.exitCode()).as(shortError(bad)).isNotZero();
            noStackTrace(bad);
            assertThat(benchmark.resolve("bad.jfr_lossless.cjfr"))
                    .as("a failed benchmark must delete its partial output")
                    .doesNotExist();
        } finally {
            try (Stream<Path> paths = Files.walk(benchmark)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(p);
                }
            }
        }
    }

    @Test
    void inMemoryBasicWriterSupportsAllCompressionsAndLevels() throws Exception {
        for (Compression c : Compression.values()) {
            for (Compression.CompressionLevel level : Compression.CompressionLevel.values()) {
                var sink = new ByteArrayOutputStream();
                var out =
                        new CondensedOutputStream(
                                sink,
                                new StartMessage(
                                        Constants.FORMAT_VERSION,
                                        "round20",
                                        "1",
                                        Configuration.LOSSLESS.name(),
                                        c,
                                        level));
                try (out) {
                    var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
                    writer.processJFRFile(source);
                    writer.close();
                }
                assertThat(sink.size()).as(c + "/" + level).isPositive();
                try (var in =
                        new CondensedInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
                    var reader = new BasicJFRReader(in);
                    int n = 0;
                    me.bechberger.condensed.ReadStruct e;
                    while ((e = reader.readNextEvent()) != null) {
                        if (e.getType().getName().equals("r20.Marker")) n++;
                    }
                    assertThat(n).as(c + "/" + level).isEqualTo(3);
                }
            }
        }
    }

    @Test
    void standaloneStartHeadersAndCloseRoundTripForEveryCompression() {
        for (Compression c : Compression.values()) {
            var sink = new ByteArrayOutputStream();
            try (var out =
                    new CondensedOutputStream(
                            sink,
                            new StartMessage(
                                    Constants.FORMAT_VERSION, "round20", "1", "standalone", c))) {
                out.flush();
            }
            try (var in = new CondensedInputStream(new ByteArrayInputStream(sink.toByteArray()))) {
                assertThat(in.readNextMessageAndProcess()).isNull();
                var start = in.getUniverse().getStartMessage();
                assertThat(start.generatorName()).isEqualTo("round20");
                assertThat(start.generatorVersion()).isEqualTo("1");
                assertThat(start.generatorConfiguration()).isEqualTo("standalone");
                assertThat(start.compression()).isEqualTo(c);
            }
        }
    }

    @Test
    void flushedFileBeingWrittenYieldsPrefixOrExplicitTruncationThenFinalFileIsValid()
            throws Exception {
        Path d = dir();
        for (Compression c : Compression.values()) {
            Path file = d.resolve(c + "-live.cjfr");
            var out =
                    new CondensedOutputStream(
                            Files.newOutputStream(file),
                            new StartMessage(
                                    Constants.FORMAT_VERSION,
                                    "round20",
                                    "1",
                                    Configuration.LOSSLESS.name(),
                                    c));
            var writer = new BasicJFRWriter(out, Configuration.LOSSLESS);
            try (out;
                    var rf = new RecordingFile(source)) {
                writer.writeConfigurationAndUniverseIfNeeded(
                        BasicJFRWriter.readChunkStartTimeNanos(source));
                writer.registerEventTypes(rf.readEventTypes());
                while (rf.hasMoreEvents()) writer.processEvent(rf.readEvent());
                writer.flush();
                assertThat(Files.size(file)).isPositive();
                boolean cleanEof = false;
                boolean explicitTruncation = false;
                try (var in = new CondensedInputStream(Files.newInputStream(file))) {
                    var reader = new BasicJFRReader(in);
                    while (reader.readNextEvent() != null) {}
                    cleanEof = !reader.isTruncated();
                    explicitTruncation = reader.isTruncated();
                } catch (RuntimeException truncated) {
                    explicitTruncation = true;
                }
                assertThat(cleanEof || explicitTruncation).as(c.name()).isTrue();
                writer.close();
            }
            assertThat(inflate(file, d.resolve(c + "-done.jfr"))).exists();
        }
    }

    @Test
    void inMemoryInflationEqualsTemporaryFileInflation() throws Exception {
        Path d = dir();
        Path cjfr = condense(source, d.resolve("in.cjfr"), Compression.DEFAULT);
        byte[] memory;
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            var sink = new ByteArrayOutputStream();
            WritingJFRReader.toJFRStream(new BasicJFRReader(in), sink);
            memory = sink.toByteArray();
        }
        Path jfr = d.resolve("file.jfr");
        try (var in = new CondensedInputStream(Files.newInputStream(cjfr))) {
            WritingJFRReader.toJFRFile(new BasicJFRReader(in), jfr);
        }
        assertThat(memory).isEqualTo(Files.readAllBytes(jfr));
        Path memoryJfr = Files.write(d.resolve("memory.jfr"), memory);
        assertThat(markers(memoryJfr)).isEqualTo(3);
    }
}
