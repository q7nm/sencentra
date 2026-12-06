package io.github.q7nm.sencentra.network.transport;

import io.github.q7nm.sencentra.config.NetworkLimits;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.protocol.Packet;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.IntPredicate;

public final class ConnectionAdmissionCheck {

    private static void check(boolean value, String message) {
        if (!value)
            throw new AssertionError(message);
    }

    private static void reject(ConnectionManager manager, PeerConnection connection, String reason) {
        try {
            manager.addConnection(connection);
            throw new AssertionError("Unexpected admission");
        } catch (IllegalStateException expected) {
            check(reason.equals(expected.getMessage()), "Unexpected rejection reason: " + expected.getMessage());
        }
    }

    private static int admissionCount(ConnectionManager manager) throws ReflectiveOperationException {
        var field = ConnectionManager.class.getDeclaredField("admissions");
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(manager)).size();
    }

    private static InetAddress address(int index) throws Exception {
        return InetAddress.getByAddress(new byte[] { (byte) 192, 0, 2, (byte) index });
    }

    private static void checkGlobalAdmission() throws Exception {
        try (var manager = new ConnectionManager(new TokenBucket(2, 0.000001))) {
            var first = new FakeConnection(address(1), false);
            manager.addConnection(first);
            manager.addConnection(first);
            var second = new FakeConnection(address(2), false);
            manager.addConnection(second);
            manager.removeConnection(first);
            manager.removeConnection(second);
            for (int i = 3; i <= 16; i++) {
                reject(manager, new FakeConnection(address(i), false), "Incoming connection rate limit exceeded");
            }
            reject(manager, new FakeConnection(address(1), false), "Incoming connection rate limit exceeded");
            check(admissionCount(manager) == 2, "Globally rejected addresses retained admission state");
            check(manager.getConnectionCount() == 0, "Rejected connection registered");
            manager.addConnection(new FakeConnection(address(3), true));
            check(manager.getConnectionCount() == 1 && admissionCount(manager) == 2,
                    "Outbound connection consumed inbound admission");
        }
    }

    private static void checkConnectionLimits() throws Exception {
        try (var manager = new ConnectionManager()) {
            for (int i = 0; i < NetworkLimits.MAX_CONNECTIONS_PER_IP; i++)
                manager.addConnection(new FakeConnection(address(1), true));
            reject(manager, new FakeConnection(address(1), true), "Connection limit for remote IP reached");
            for (int i = NetworkLimits.MAX_CONNECTIONS_PER_IP; i < NetworkLimits.MAX_CONNECTIONS; i++)
                manager.addConnection(new FakeConnection(address(i + 2), true));
            reject(manager, new FakeConnection(address(100), true), "Connection limit reached");
            check(manager.getConnectionCount() == NetworkLimits.MAX_CONNECTIONS, "Connection count changed");
            manager.removeConnection(manager.getConnections().getFirst());
            manager.addConnection(new FakeConnection(address(100), true));
            check(manager.getConnectionCount() == NetworkLimits.MAX_CONNECTIONS, "Released slot not reusable");
        }
    }

    private static final class FakeConnection implements PeerConnection {

        private final InetAddress address;
        private final boolean outbound;
        private boolean open = true;

        FakeConnection(InetAddress address, boolean outbound) {
            this.address = address;
            this.outbound = outbound;
        }

        @Override
        public boolean isOutbound() {
            return outbound;
        }

        @Override
        public InetAddress remoteIpAddress() {
            return address;
        }

        @Override
        public InetSocketAddress remoteAddress() {
            return new InetSocketAddress(address, 57725);
        }

        @Override
        public void enableKeepAlive() {
        }

        @Override
        public void setReadTimeoutMillis(int timeoutMillis) {
        }

        @Override
        public void setPacketHandler(Consumer<Packet> packetHandler) {
        }

        @Override
        public void setCloseHandler(Consumer<PeerConnection> closeHandler) {
        }

        @Override
        public void markAuthenticated() {
        }

        @Override
        public void start() {
        }

        @Override
        public int send(Packet packet) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int send(Packet packet, IntPredicate admitFrame) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public boolean isClosed() {
            return !open;
        }

        @Override
        public void close() {
            open = false;
        }
    }

    public static void main(String[] args) throws Exception {
        checkGlobalAdmission();
        checkConnectionLimits();
        System.out.println("Sencentra connection admission accounting and limits passed");
    }
}
