package net.ed1thy.emage.render;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.ed1thy.emage.model.DeltaFrame;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerSendQueueTest {

    private static PlayerSendQueue newQueue() {
        return new PlayerSendQueue(new PlayerSendQueue.Tuning(16_384, 16_777_216, 98_304, 80, false));
    }

    private static DeltaFrame part(int mapId, int bytes) {
        ByteBuf buf = Unpooled.directBuffer(bytes);
        buf.writeZero(bytes);
        return new DeltaFrame(0, mapId, buf);
    }

    @Test
    void queueKeepsExactlyOneReferencePerQueuedPart() {
        PlayerSendQueue queue = newQueue();
        DeltaFrame a = part(1, 100);
        DeltaFrame b = part(2, 100);

        assertTrue(queue.add(a, PlayerSendQueue.TIER_ANIMATION));
        assertTrue(queue.add(b, 3));
        assertEquals(2, a.packetBuf().refCnt());
        assertEquals(2, b.packetBuf().refCnt());
        assertEquals(2, queue.size());

        queue.drain();

        assertEquals(1, a.packetBuf().refCnt(), "draining must give back every reference the queue took");
        assertEquals(1, b.packetBuf().refCnt());
        assertTrue(queue.isEmpty());
    }

    @Test
    void purgeDropsOnlyRequestedMapsInEveryTier() {
        PlayerSendQueue queue = newQueue();
        DeltaFrame a = part(1, 100);
        DeltaFrame b = part(2, 100);
        DeltaFrame c = part(1, 100);

        queue.add(a, 0);
        queue.add(b, 2);
        queue.add(c, 3);

        Set<Integer> dropped = queue.purge(Set.of(1));

        assertEquals(Set.of(1), dropped);
        assertEquals(1, queue.size());
        assertEquals(1, a.packetBuf().refCnt());
        assertEquals(1, c.packetBuf().refCnt());
        assertEquals(2, b.packetBuf().refCnt());

        queue.drain();
        assertEquals(1, b.packetBuf().refCnt());
    }

    @Test
    void closedQueueRefusesNewDataAndFreedBuffersAreRejected() {
        PlayerSendQueue queue = newQueue();
        DeltaFrame freed = part(5, 100);
        freed.packetBuf().release();
        assertFalse(queue.add(freed, 1), "a buffer that was already freed must not be queued");

        DeltaFrame live = part(6, 100);
        queue.close();
        assertFalse(queue.add(live, 1));
        assertEquals(1, live.packetBuf().refCnt(), "nothing may be retained by a closed queue");
    }

    @Test
    void animationDrainEstimateFollowsQueuedAnimationBytesOnly() {
        PlayerSendQueue queue = newQueue();
        double empty = queue.urgentDrainSeconds(0);
        assertEquals(0.0, empty, 1e-9);

        DeltaFrame animation = part(1, 65_536);
        DeltaFrame still = part(2, 65_536);
        queue.add(animation, PlayerSendQueue.TIER_ANIMATION);
        queue.add(still, 2);

        double withAnimation = queue.urgentDrainSeconds(0);
        assertEquals(65_536 / PlayerSendQueue.optimisticCapacity(16_777_216), withAnimation, 1e-6,
                "before the connection speed is known the estimate must be optimistic, otherwise animations never start");

        queue.purge(Set.of(1));
        assertEquals(0.0, queue.urgentDrainSeconds(0), 1e-9, "still pictures must not count as animation backlog");
        queue.drain();
    }

    @Test
    void probeIdsAreRecognisedOnlyInTheirOwnRange() {
        assertTrue(PlayerSendQueue.isProbeId(0x4D450000));
        assertTrue(PlayerSendQueue.isProbeId(0x4D45FFFF));
        assertFalse(PlayerSendQueue.isProbeId(0));
        assertFalse(PlayerSendQueue.isProbeId(-1));
        assertFalse(PlayerSendQueue.isProbeId(0x4D460000));
    }

    private static final class CountingTransport implements Transport {
        int written;

        @Override
        public boolean isWritable() {
            return true;
        }

        @Override
        public long pendingBytes() {
            return 0;
        }

        @Override
        public boolean write(DeltaFrame source) {
            written++;
            return true;
        }

        @Override
        public void flush() {
        }

        @Override
        public boolean supportsProbe() {
            return false;
        }

        @Override
        public boolean sendProbe(int id) {
            return false;
        }
    }

    @Test
    void everyReferenceTheQueueTookIsGivenBackWhetherSentPurgedOrDrained() {
        PlayerSendQueue queue = newQueue();
        List<DeltaFrame> parts = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            DeltaFrame part = part(i, 16_500);
            parts.add(part);
            assertTrue(queue.add(part, i % 4));
        }
        queue.purge(Set.of(3, 4, 5));

        CountingTransport transport = new CountingTransport();
        SendBudget budget = new SendBudget(100_000_000);
        long now = 10_000_000_000L;
        for (int i = 0; i < 20 && !queue.isEmpty(); i++) {
            now += 20_000_000L;
            budget.refill(now);
            queue.flush(transport, budget, now);
        }
        assertTrue(transport.written > 0, "something must have been sent");
        queue.drain();

        for (DeltaFrame part : parts) {
            assertEquals(1, part.packetBuf().refCnt(), "map " + part.mapId() + " kept a reference");
        }
        assertEquals(0, queue.size());
    }

    private static PlayerSendQueue newFastQueue() {
        return new PlayerSendQueue(new PlayerSendQueue.Tuning(8_000_000, 16_777_216, 98_304, 20, false));
    }

    private static final class BundlingTransport implements Transport {
        final List<List<Integer>> bundles = new ArrayList<>();
        final List<Integer> plain = new ArrayList<>();
        boolean acceptBundles = true;

        @Override
        public boolean isWritable() {
            return true;
        }

        @Override
        public long pendingBytes() {
            return 0;
        }

        @Override
        public boolean write(DeltaFrame source) {
            plain.add(source.mapId());
            return true;
        }

        @Override
        public boolean writeBundle(List<DeltaFrame> frames) {
            if (!acceptBundles) return false;
            List<Integer> maps = new ArrayList<>();
            for (DeltaFrame frame : frames) maps.add(frame.mapId());
            bundles.add(maps);
            return true;
        }

        @Override
        public void flush() {
        }

        @Override
        public boolean supportsProbe() {
            return false;
        }

        @Override
        public boolean sendProbe(int id) {
            return false;
        }
    }

    private static void drain(PlayerSendQueue queue, Transport transport) {
        SendBudget budget = new SendBudget(200_000_000);
        long now = 10_000_000_000L;
        for (int i = 0; i < 400 && !queue.isEmpty(); i++) {
            now += 20_000_000L;
            budget.refill(now);
            queue.flush(transport, budget, now);
        }
    }

    @Test
    void theMapsOfOneFrameAreWrittenTogetherInOrderAndEveryReferenceComesBack() {
        PlayerSendQueue queue = newFastQueue();
        List<DeltaFrame> parts = new ArrayList<>();
        for (int i = 1; i <= 6; i++) parts.add(part(i, 4_000));
        assertTrue(queue.addBundle(parts, PlayerSendQueue.TIER_ANIMATION));
        assertEquals(6, queue.size());

        BundlingTransport transport = new BundlingTransport();
        drain(queue, transport);

        assertEquals(List.of(List.of(1, 2, 3, 4, 5, 6)), transport.bundles, "one bundle with every map of the frame, in order");
        assertTrue(transport.plain.isEmpty());
        for (DeltaFrame part : parts) assertEquals(1, part.packetBuf().refCnt(), "map " + part.mapId() + " kept a reference");
    }

    @Test
    void aFrameBiggerThanWhatTheConnectionTakesAtOnceBecomesSeveralBundlesInOrder() {
        PlayerSendQueue queue = newFastQueue();
        int limit = queue.bundleLimitBytes();
        assertTrue(limit >= 49_152, "a fast connection must be allowed to bundle: " + limit);
        List<DeltaFrame> parts = new ArrayList<>();
        for (int i = 1; i <= 40; i++) parts.add(part(i, 16_000));
        assertTrue(queue.addBundle(parts, PlayerSendQueue.TIER_ANIMATION));

        BundlingTransport transport = new BundlingTransport();
        drain(queue, transport);

        assertTrue(transport.bundles.size() >= 2, "a 640 KB frame must be cut into several bundles for a limit of " + limit + " bytes");
        List<Integer> all = new ArrayList<>();
        for (List<Integer> bundle : transport.bundles) {
            assertTrue(bundle.size() * 16_000L <= limit + 16_000L, "a bundle is bigger than the limit");
            all.addAll(bundle);
        }
        List<Integer> expected = new ArrayList<>();
        for (int i = 1; i <= 40; i++) expected.add(i);
        assertEquals(expected, all, "the maps must keep their order across the bundles");
        for (DeltaFrame part : parts) assertEquals(1, part.packetBuf().refCnt());
    }

    @Test
    void aClientThatCannotTakeBundlesGetsTheSamePacketsOneByOne() {
        PlayerSendQueue queue = newFastQueue();
        List<DeltaFrame> parts = new ArrayList<>();
        for (int i = 1; i <= 5; i++) parts.add(part(i, 4_000));
        assertTrue(queue.addBundle(parts, PlayerSendQueue.TIER_ANIMATION));

        BundlingTransport transport = new BundlingTransport();
        transport.acceptBundles = false;
        drain(queue, transport);

        assertEquals(List.of(1, 2, 3, 4, 5), transport.plain);
        assertTrue(transport.bundles.isEmpty());
        for (DeltaFrame part : parts) assertEquals(1, part.packetBuf().refCnt());
    }

    @Test
    void purgingOneMapOfAQueuedBundleKeepsTheRestTogether() {
        PlayerSendQueue queue = newFastQueue();
        List<DeltaFrame> parts = new ArrayList<>();
        for (int i = 1; i <= 5; i++) parts.add(part(i, 4_000));
        assertTrue(queue.addBundle(parts, PlayerSendQueue.TIER_ANIMATION));

        queue.purge(Set.of(3));
        BundlingTransport transport = new BundlingTransport();
        drain(queue, transport);

        assertEquals(List.of(List.of(1, 2, 4, 5)), transport.bundles);
        for (DeltaFrame part : parts) assertEquals(1, part.packetBuf().refCnt());
    }

    @Test
    void aSingleMapOrSwitchedOffBundlingIsSentPlainly() {
        PlayerSendQueue queue = newFastQueue();
        DeltaFrame alone = part(9, 4_000);
        assertTrue(queue.addBundle(List.of(alone), PlayerSendQueue.TIER_ANIMATION));
        BundlingTransport transport = new BundlingTransport();
        drain(queue, transport);
        assertEquals(List.of(9), transport.plain);
        assertTrue(transport.bundles.isEmpty());

        List<DeltaFrame> parts = List.of(part(1, 4_000), part(2, 4_000), part(3, 4_000));
        assertTrue(queue.addBundle(parts, PlayerSendQueue.TIER_ANIMATION));
        PlayerSendQueue.bundlesEnabled = false;
        try {
            BundlingTransport plain = new BundlingTransport();
            drain(queue, plain);
            assertEquals(List.of(1, 2, 3), plain.plain);
            assertTrue(plain.bundles.isEmpty(), "switching off also affects packets already waiting in the queue");
        } finally {
            PlayerSendQueue.bundlesEnabled = true;
        }
    }
}
