package me.bechberger.jfr.regression;

import me.bechberger.jfr.Configuration;

/** The three retention tiers the ported reproducers use (as in the companion's segment store) */
enum Tier {
    LOSSLESS(Configuration.LOSSLESS),
    DEFAULT(Configuration.DEFAULT),
    REDUCED(Configuration.REDUCED);

    private final Configuration configuration;

    Tier(Configuration configuration) {
        this.configuration = configuration;
    }

    Configuration configuration() {
        return configuration;
    }
}
