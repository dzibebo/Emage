package net.ed1thy.emage.render;

import net.ed1thy.emage.model.DeltaFrame;
import org.jetbrains.annotations.NotNull;

interface Transport {

    boolean isWritable();

    long pendingBytes();

    boolean write(@NotNull DeltaFrame source);

    /**
     * Writes the packets so that the client applies all of them in the same game tick (a protocol bundle), which is how a whole
     * GIF frame can appear at once instead of map by map. Returns false when this connection cannot do that, nothing is written then.
     */
    default boolean writeBundle(@NotNull java.util.List<DeltaFrame> frames) {
        return false;
    }

    void flush();

    boolean supportsProbe();

    boolean sendProbe(int id);
}
