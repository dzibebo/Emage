package net.ed1thy.emage.render;

import com.github.retrooper.packetevents.protocol.player.ClientVersion;
import com.github.retrooper.packetevents.protocol.player.User;
import com.github.retrooper.packetevents.wrapper.PacketWrapper;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerBundle;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPing;
import io.netty.channel.Channel;
import net.ed1thy.emage.model.DeltaFrame;
import org.jetbrains.annotations.NotNull;

final class NettyTransport implements Transport {

    private final User user;
    private final Channel channel;
    private final PacketSender sender;

    NettyTransport(@NotNull User user, @NotNull Channel channel, @NotNull PacketSender sender) {
        this.user = user;
        this.channel = channel;
        this.sender = sender;
    }

    @Override
    public boolean isWritable() {
        return channel.isWritable();
    }

    @Override
    public long pendingBytes() {
        long high = channel.config().getWriteBufferHighWaterMark();
        return Math.max(0L, high - channel.bytesBeforeUnwritable());
    }

    @Override
    public boolean write(@NotNull DeltaFrame source) {
        PacketWrapper<?> packet = sender.createMapPacket(source);
        if (packet == null) return false;
        try {
            user.writePacketSilently(packet);
            return true;
        } catch (Exception e) {
            if (packet instanceof ZeroCopyMapWrapper map) {
                map.getDelta().freeMemory();
            }
            return false;
        }
    }

    @Override
    public boolean writeBundle(@NotNull java.util.List<DeltaFrame> frames) {
        ClientVersion version = user.getClientVersion();
        if (version == ClientVersion.UNKNOWN || !version.isNewerThanOrEquals(ClientVersion.V_1_19_4)) return false;
        java.util.List<PacketWrapper<?>> packets = new java.util.ArrayList<>(frames.size());
        for (DeltaFrame frame : frames) {
            PacketWrapper<?> packet = sender.createMapPacket(frame);
            if (packet != null) packets.add(packet);
        }
        if (packets.isEmpty()) return true;
        Runnable task = () -> writeBundlePackets(packets);
        try {
            if (channel.eventLoop().inEventLoop()) {
                task.run();
            } else {
                channel.eventLoop().execute(task);
            }
        } catch (RuntimeException e) {
            freeAll(packets, 0);
        }
        return true;
    }

    /** One task on the connection's own thread, so no other packet can slip between the two delimiters. */
    private void writeBundlePackets(java.util.List<PacketWrapper<?>> packets) {
        int written = 0;
        boolean opened = false;
        try {
            user.writePacketSilently(new WrapperPlayServerBundle());
            opened = true;
            for (; written < packets.size(); written++) {
                user.writePacketSilently(packets.get(written));
            }
        } catch (Exception ignored) {
        } finally {
            if (opened) {
                try {
                    user.writePacketSilently(new WrapperPlayServerBundle());
                } catch (Exception ignored) {
                }
            }
            freeAll(packets, written);
        }
    }

    private static void freeAll(java.util.List<PacketWrapper<?>> packets, int from) {
        for (int i = from; i < packets.size(); i++) {
            if (packets.get(i) instanceof ZeroCopyMapWrapper map) {
                map.getDelta().freeMemory();
            }
        }
    }

    @Override
    public void flush() {
        user.flushPackets();
    }

    @Override
    public boolean supportsProbe() {
        ClientVersion version = user.getClientVersion();
        return version == ClientVersion.UNKNOWN || version.isNewerThanOrEquals(ClientVersion.V_1_17);
    }

    @Override
    public boolean sendProbe(int id) {
        try {
            user.sendPacketSilently(new WrapperPlayServerPing(id));
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
