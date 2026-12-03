package net.sculknet.sculklink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SculkLink {
    public static final String MOD_ID = "sculklink";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private SculkLink() {
    }

    public static void initialize() {
        LOGGER.info("Initializing SculkLink");
    }
}
