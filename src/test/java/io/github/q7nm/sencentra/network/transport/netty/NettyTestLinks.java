package io.github.q7nm.sencentra.network.transport.netty;

import io.github.q7nm.sencentra.network.transport.PeerConnection;
import io.github.q7nm.sencentra.protocol.FrameCodec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class NettyTestLinks implements AutoCloseable {

    private final NettyTransport transport;
    private final LinkedBlockingQueue<PeerConnection> incoming = new LinkedBlockingQueue<>();

    public NettyTestLinks(FrameCodec codec, Consumer<Throwable> errors) throws IOException {
        transport = new NettyTransport(0, InetAddress.getLoopbackAddress(), codec, p -> {
        },
                errors, peer -> {
                    try {
                        peer.setReadTimeoutMillis(0);
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                    if (!peer.isOutbound())
                        incoming.add(peer);
                }, 2000, endpoint -> true);
        try {
            transport.start();
        } catch (IOException | RuntimeException failure) {
            transport.close();
            throw failure;
        }
    }

    public Link connect() throws Exception {
        PeerConnection client = transport.connect(InetAddress.getLoopbackAddress().getHostAddress(),
                transport.getPort());
        PeerConnection server = incoming.poll(5, TimeUnit.SECONDS);
        if (server == null) {
            client.close();
            throw new AssertionError("Netty test connection not accepted");
        }
        return new Link(client, server);
    }

    @Override
    public void close() {
        transport.close();
    }

    public record Link(PeerConnection client, PeerConnection server) {
    }
}
