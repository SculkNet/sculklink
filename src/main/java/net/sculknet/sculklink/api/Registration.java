package net.sculknet.sculklink.api;

/** A listener registration. */
public interface Registration extends AutoCloseable {
    /** Removes the listener. */
    @Override
    void close();
}
