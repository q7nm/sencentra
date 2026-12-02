package io.github.q7nm.spark.network.transport;

import io.github.q7nm.spark.network.metrics.TokenBucket;

import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.protocol.Packet;

import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class PeerConnection implements AutoCloseable {

    private static final java.util.concurrent.ScheduledThreadPoolExecutor WRITE_DEADLINES=
            new java.util.concurrent.ScheduledThreadPoolExecutor(1,task->{
                Thread thread=new Thread(task,"spark-write-deadlines");
                thread.setDaemon(true);
                return thread;
            });
    static { WRITE_DEADLINES.setRemoveOnCancelPolicy(true); }

    private final Socket socket;
    private final boolean outbound;
    private final long frameDeadlineMillis,writeDeadlineMillis;
    private final FrameCodec codec;
    private final Consumer<Throwable> errorHandler;
    private final TokenBucket inboundFrames = new TokenBucket(
            NetworkLimits.FRAME_BURST, NetworkLimits.FRAMES_PER_SECOND);
    private final TokenBucket inboundBytes = new TokenBucket(
            NetworkLimits.INPUT_BYTE_BURST, NetworkLimits.INPUT_BYTES_PER_SECOND);

    private final TokenBucket authenticatedInboundBytes = new TokenBucket(
            NetworkLimits.AUTH_INPUT_BYTE_BURST, NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND);
    private volatile boolean authenticated;

    public void markAuthenticated() {
        authenticated = true;
    }

    boolean admitInboundFrame(int length) {
        return inboundFrames.tryConsume(1)
                && (authenticated ? authenticatedInboundBytes : inboundBytes).tryConsume(length);
    }

    private volatile Consumer<Packet> packetHandler;

    private boolean started;
    private Thread readerThread;

    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile Consumer<PeerConnection> closeHandler = connection -> {
    };

    public PeerConnection(
            Socket socket,
            FrameCodec codec,
            Consumer<Packet> packetHandler,
            Consumer<Throwable> errorHandler) {
        this(socket, codec, packetHandler, errorHandler, false);
    }

    public PeerConnection(
            Socket socket,
            FrameCodec codec,
            Consumer<Packet> packetHandler,
            Consumer<Throwable> errorHandler,
            boolean outbound) {
        this(socket,codec,packetHandler,errorHandler,outbound,NetworkLimits.FRAME_DEADLINE_MILLIS,NetworkLimits.WRITE_DEADLINE_MILLIS);
    }

    PeerConnection(Socket socket,FrameCodec codec,Consumer<Packet> packetHandler,Consumer<Throwable> errorHandler,
                   boolean outbound,long frameDeadlineMillis,long writeDeadlineMillis) {
        if(frameDeadlineMillis<=0 || frameDeadlineMillis>60_000 || writeDeadlineMillis<=0 || writeDeadlineMillis>60_000)
            throw new IllegalArgumentException("Invalid connection deadline");
        this.frameDeadlineMillis=frameDeadlineMillis;
        this.writeDeadlineMillis=writeDeadlineMillis;
        if (socket == null || codec == null
                || packetHandler == null || errorHandler == null) {
            throw new IllegalArgumentException("Arguments must not be null");
        }

        this.socket = socket;
        this.outbound = outbound;
        this.codec = codec;
        this.packetHandler = packetHandler;
        this.errorHandler = errorHandler;
    }

    public boolean isOutbound() {
        return outbound;
    }

    /**
     * Transport-neutral endpoint and connection options. Keep the underlying
     * socket private to transport code when migrating callers.
     */
    public java.net.InetAddress remoteIpAddress() {
        return socket.getInetAddress();
    }

    public java.net.SocketAddress remoteAddress() {
        return socket.getRemoteSocketAddress();
    }

    public void enableKeepAlive() throws java.net.SocketException {
        socket.setKeepAlive(true);
    }

    public void setReadTimeoutMillis(int timeoutMillis) throws java.net.SocketException {
        socket.setSoTimeout(timeoutMillis);
    }

    // Temporary bridge until all callers have been checked.
    public Socket getSocket() {
        return socket;
    }

    public void setPacketHandler(Consumer<Packet> packetHandler) {
        if (packetHandler == null) {
            throw new IllegalArgumentException("Packet handler must not be null");
        }

        this.packetHandler = packetHandler;
    }

    public synchronized void start() {
        if (this.isClosed()) {
            throw new IllegalStateException("Connection is closed");
        }

        if (started) {
            throw new IllegalStateException("Connection already started");
        }

        started = true;

        readerThread = new Thread(this::readLoop);
        readerThread.setName("spark-peer-reader");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    public synchronized int send(Packet packet) throws IOException {
        return send(packet, size -> true);
    }

    public synchronized int send(Packet packet, java.util.function.IntPredicate admitFrame) throws IOException {
        if (this.isClosed()) {
            throw new IOException("Connection is closed");
        }

        var finished=new AtomicBoolean();
        var timer=WRITE_DEADLINES.schedule(()->{
            if(finished.compareAndSet(false,true)) {
                try { socket.close(); }
                catch(IOException ignored) {}
            }
        },writeDeadlineMillis,java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            int written=codec.write(socket.getOutputStream(),packet,admitFrame);
            if(!finished.compareAndSet(false,true)) throw new java.net.SocketTimeoutException("Frame write deadline exceeded");
            return written;
        } finally {
            finished.set(true);
            timer.cancel(false);
        }
    }

    private void readLoop() {
        try {
            while (!this.isClosed()) {
                Packet packet = codec.read(socket,
                        this::admitInboundFrame,frameDeadlineMillis);

                if (packet == null) {
                    break;
                }

                packetHandler.accept(packet);
            }
        } catch (IOException | RuntimeException e) {
            if (!this.isClosed()) {
                errorHandler.accept(e);
            }
        } finally {
            close();
        }
    }

    public boolean isOpen() {
        return !this.isClosed() && socket.isConnected() && !socket.isClosed();
    }

    public void setCloseHandler(Consumer<PeerConnection> closeHandler) {
        this.closeHandler = closeHandler == null
                ? connection -> {
                }
                : closeHandler;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }

        try {
            socket.close();
        } catch (IOException exception) {
            errorHandler.accept(exception);
        } finally {
            closeHandler.accept(this);
        }
    }

    public boolean isClosed() {
        return closed.get() || socket.isClosed();
    }
}
