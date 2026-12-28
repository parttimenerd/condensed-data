package me.bechberger.jfr.cli.agent;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Communicating between the agent and the CLI
 *
 * <p>Problem when the agent is attached, it prints to the same output stream as the Java
 * application it's attached to, not the CLI
 *
 * <p>Idea: Create an output file that the agent writes to and the CLI reads from and a file that
 * contains the number of bytes already read.
 */
public class AgentIO {

    static class SingleLineFormatter extends Formatter {
        @Override
        public String format(LogRecord record) {
            var classParts = record.getSourceClassName().split("[$.]");
            return String.format(
                    "%1$tF %1$tT %2$s %3$s: %4$s%n",
                    record.getMillis(), // Timestamp
                    record.getLevel(), // Log level
                    classParts[classParts.length - 1], // Class name
                    formatMessage(record)); // Log message
        }
    }

    private static final String AGENT_IDENTIFIER = "jfr-condenser-agent";
    private static final Logger LOGGER = Logger.getLogger(AgentIO.class.getName());
    private final String agentIdentifier;
    private final long pid;
    private volatile boolean logToFile;
    private volatile LogLevel logLevel;
    private final Object outputLock = new Object();

    AgentIO(String agentIdentifier, long pid, boolean logToFile, LogLevel logLevel) {
        this.agentIdentifier = agentIdentifier;
        this.pid = pid;
        this.logToFile = logToFile;
        this.logLevel = logLevel;
    }

    AgentIO(long pid, boolean logToFile, LogLevel logLevel) {
        this(AGENT_IDENTIFIER, pid, logToFile, logLevel);
    }

    public enum LogLevel {
        SEVERE,
        WARNING,
        ALL
    }

    private static volatile boolean defaultLogToFile = false;
    private static volatile LogLevel defaultLogLevel = LogLevel.WARNING;
    private static volatile AgentIO instance = null;

    private static void setLogToFile(boolean logToFile) {
        defaultLogToFile = logToFile;
        if (instance != null) {
            instance.logToFile = logToFile;
        }
    }

    public static void withLogToFile(boolean logToFile, Runnable r) {
        boolean oldDefaultLogToFile = defaultLogToFile;
        boolean oldInstanceLogToFile = instance != null && instance.logToFile;
        setLogToFile(logToFile);
        try {
            r.run();
        } finally {
            setLogToFile(oldDefaultLogToFile);
            if (instance != null) {
                instance.logToFile = oldInstanceLogToFile;
            }
        }
    }

    public static void setLogLevel(LogLevel level) {
        defaultLogLevel = level;
        if (instance != null) {
            instance.logLevel = level;
        }
    }

    /** Get instance, assuming that this is called in the agent */
    public static AgentIO getAgentInstance() {
        if (instance == null) {
            synchronized (AgentIO.class) {
                if (instance == null) {
                    instance =
                            new AgentIO(
                                    AGENT_IDENTIFIER,
                                    ProcessHandle.current().pid(),
                                    defaultLogToFile,
                                    defaultLogLevel);
                }
            }
        }
        return instance;
    }

    /** Create an instance of the agent IO for an agent attached to a JVM with the given pid */
    public static AgentIO getAgentInstance(long pid) {
        return new AgentIO(AGENT_IDENTIFIER, pid, defaultLogToFile, defaultLogLevel);
    }

    private Path getTmpFileName(String name) {
        return Path.of(
                System.getProperty("java.io.tmpdir"), agentIdentifier + "-" + pid + "-" + name);
    }

    public Path getOutputFile() {
        return getTmpFileName("out.log");
    }

    public Path getReadBytesFile() {
        return getTmpFileName("read.bytes");
    }

    public Path getIsClosedFile() {
        return getTmpFileName("is.closed");
    }

    public Path getExitCodeFile() {
        return getTmpFileName("exit.code");
    }

    /** Write the exit code of the agent command */
    public void writeExitCode(int exitCode) {
        try {
            Files.writeString(
                    getExitCodeFile(), String.valueOf(exitCode), CREATE, TRUNCATE_EXISTING);
        } catch (IOException e) {
            // best effort
        }
    }

    /** Read and delete the exit code file. Returns -1 if the file has not been written yet. */
    public int readExitCode() {
        try {
            if (Files.exists(getExitCodeFile())) {
                int code = Integer.parseInt(Files.readString(getExitCodeFile()).trim());
                Files.deleteIfExists(getExitCodeFile());
                return code;
            }
        } catch (IOException | NumberFormatException e) {
            // best effort
        }
        return -1;
    }

    public void writeSevereError(String message) {
        println("Severe Error: " + message);
    }

    public void writeInfo(String message) {
        if (logLevel == LogLevel.ALL) {
            println("Info: " + message);
        }
    }

    /** Write the output of the agent */
    public void writeOutput(String output) {
        if (!logToFile) {
            synchronized (outputLock) {
                System.err.print(output);
            }
            return;
        }
        synchronized (outputLock) {
            try {
                Files.writeString(getOutputFile(), output, StandardCharsets.UTF_8, APPEND, CREATE);
                Files.deleteIfExists(getIsClosedFile());
            } catch (IOException e) {
                // Fall back to stderr so the message is not silently lost (e.g. /tmp is read-only)
                System.err.print(output);
            }
        }
    }

    public void println(String output) {
        writeOutput(output + System.lineSeparator());
    }

    public void printf(String format, Object... args) {
        writeOutput(String.format(format, args));
    }

    public PrintStream createPrintStream() {
        return new PrintStream(
                new OutputStream() {
                    @Override
                    public void write(int b) {
                        writeOutput(String.valueOf((char) b));
                    }

                    @Override
                    public void write(byte @NotNull [] b, int off, int len) {
                        writeOutput(new String(b, off, len, StandardCharsets.UTF_8));
                    }
                },
                false,
                StandardCharsets.UTF_8);
    }

    /** Read the available output from the agent and advance the byte counter in the file */
    public @Nullable String readOutput() {
        try {
            // get bytes read
            long bytesRead =
                    Files.exists(getReadBytesFile())
                            ? Long.parseLong(Files.readString(getReadBytesFile()))
                            : 0;
            if (Files.exists(getOutputFile())) {
                byte[] raw;
                try (var input = Files.newInputStream(getOutputFile())) {
                    long skipped = input.skip(bytesRead);
                    if (skipped != bytesRead) {
                        LOGGER.warning(
                                "Could not skip "
                                        + bytesRead
                                        + " bytes, only "
                                        + skipped
                                        + " bytes skipped");
                    }
                    raw = input.available() != 0 ? input.readAllBytes() : null;
                }
                String output = raw != null ? new String(raw, StandardCharsets.UTF_8) : null;
                // write bytes read using raw byte length to stay consistent with file offsets
                if (raw != null) {
                    Files.writeString(
                            getReadBytesFile(),
                            String.valueOf(raw.length + bytesRead),
                            CREATE,
                            TRUNCATE_EXISTING);
                }
                if (Files.exists(getIsClosedFile())) {
                    Files.deleteIfExists(getIsClosedFile());
                    Files.deleteIfExists(getOutputFile());
                    Files.deleteIfExists(getReadBytesFile());
                }
                return output;
            } else {
                return null;
            }
        } catch (IOException e) {
            LOGGER.severe("Could not read output file " + getOutputFile());
            return null;
        }
    }

    /** Close the output file */
    public void close() {
        synchronized (outputLock) {
            try {
                Files.writeString(getIsClosedFile(), "", CREATE);
            } catch (IOException e) {
                // best effort — fall back to stderr
                System.err.println("Could not write is.closed file: " + e.getMessage());
            }
        }
    }
}
