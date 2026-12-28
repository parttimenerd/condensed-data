package me.bechberger.condensed;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class FormatVersionsTest {

    @Test
    void theCurrentVersionHasAnAdapterAndTheOldestReadableIsTheMinimum() {
        assertThat(FormatVersions.adapterFor(Constants.VERSION).version())
                .isEqualTo(Constants.VERSION);
        assertThat(FormatVersions.oldestReadable()).isEqualTo(Constants.MIN_VERSION);
    }

    @Test
    void olderVersionsAreAClearErrorToReCondense() {
        for (int version = 0; version < Constants.MIN_VERSION; version++) {
            int v = version;
            assertThatThrownBy(() -> FormatVersions.adapterFor(v))
                    .isInstanceOf(RIOException.UnsupportedOldFormatVersionException.class)
                    .hasMessageContaining("old condensed-data format version " + v)
                    .hasMessageContaining("re-condense");
        }
    }

    @Test
    void newerVersionsAreAClearError() {
        assertThatThrownBy(() -> FormatVersions.adapterFor(Constants.VERSION + 1))
                .isInstanceOf(RIOException.UnsupportedFormatVersionException.class)
                .hasMessageContaining("written by a newer tool");
    }
}
