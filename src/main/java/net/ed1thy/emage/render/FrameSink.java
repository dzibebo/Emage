package net.ed1thy.emage.render;

import net.ed1thy.emage.model.MapFrameUpdate;
import org.jetbrains.annotations.NotNull;

import java.util.UUID;

public interface FrameSink {

    boolean enqueueUpdate(@NotNull UUID uuid, @NotNull MapFrameUpdate update, int tier);

    /**
     * Queues the packets of one GIF frame so that they reach the client together. The sink takes its own reference of every
     * buffer, the caller still frees its own.
     */
    default boolean enqueueBundle(@NotNull UUID uuid, @NotNull java.util.List<net.ed1thy.emage.model.DeltaFrame> parts, int tier) {
        boolean all = true;
        for (net.ed1thy.emage.model.DeltaFrame part : parts) {
            if (!enqueueUpdate(uuid, new MapFrameUpdate(new net.ed1thy.emage.model.DeltaFrame[]{part}), tier)) all = false;
        }
        return all;
    }

    /** The most bytes of one GIF frame that are written to this player's connection at once as a bundle, 0 when bundling is off for it. */
    default long bundleLimitBytes(@NotNull UUID uuid) {
        return 0;
    }

    double animationDrainSeconds(@NotNull UUID uuid, long extraBytes);

    long stillBudget(@NotNull UUID uuid, int tier);

    long animationBudget(@NotNull UUID uuid);

    long animationFullBudget(@NotNull UUID uuid, boolean lowPriority);

    void spendAnimationBudget(@NotNull UUID uuid, long bytes);
}
