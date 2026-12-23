package me.bechberger.jfr.cli;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import me.bechberger.femtocli.annotations.Option;
import me.bechberger.jfr.CombiningJFRReader;
import me.bechberger.jfr.CombiningJFRReader.TruncatedInput;

/**
 * The {@code --strict} option of all commands that read .cjfr files, and the handling of truncated
 * or corrupt inputs: by default each such file is reported on stderr (file name, events read,
 * truncated or corrupt) and the command goes on with the events that could be read; with {@code
 * --strict} the command additionally exits with {@link #EXIT_CODE}.
 */
public class StrictMixin {

    /** Exit status of a command run with {@code --strict} that read a truncated or corrupt file */
    public static final int EXIT_CODE = 3;

    @Option(
            names = {"--strict"},
            description =
                    "Exit with status 3 if an input file is truncated or corrupt. Without it such a"
                            + " file only causes a warning on stderr and the events read before"
                            + " the damage are used")
    boolean strict = false;

    /** Runs the command, warns about damaged inputs and applies {@code --strict} */
    public static int run(StrictMixin mixin, IntSupplier command) {
        boolean strict = mixin != null && mixin.strict;
        List<TruncatedInput> found = new ArrayList<>();
        var previous =
                CombiningJFRReader.setThreadDefaultTruncationListener(
                        t -> {
                            found.add(t);
                            System.err.println("Warning: " + t.describe());
                        });
        int result;
        try {
            result = command.getAsInt();
        } finally {
            CombiningJFRReader.setThreadDefaultTruncationListener(previous);
        }
        if (strict && result == 0 && !found.isEmpty()) {
            System.err.println(
                    "Error: "
                            + found.size()
                            + " input file(s) truncated or corrupt, failing because of --strict");
            return EXIT_CODE;
        }
        return result;
    }
}
