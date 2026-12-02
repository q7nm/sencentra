package io.github.q7nm.spark.network.transport;

import io.github.q7nm.spark.protocol.FrameCodec;
import io.github.q7nm.spark.protocol.Packet;

import java.io.IOException;
import java.io.InputStream;

/**
 * Blocking socket adapter. FrameCodec owns the wire format; this class owns
 * the absolute frame deadline and temporary socket read timeout.
 */
final class SocketFrameReader {
    private SocketFrameReader() {}

    static Packet read(FrameCodec codec, java.net.Socket socket,java.util.function.IntPredicate admitFrame,long timeoutMillis) throws IOException {
        if(timeoutMillis<=0 || timeoutMillis>60_000) throw new IllegalArgumentException("Invalid frame deadline");
        int idleTimeout=socket.getSoTimeout();
        InputStream input=socket.getInputStream();
        try {
            return codec.read(new InputStream() {
                private long deadline;
                private boolean started;

                private void beforeRead() throws IOException {
                    if(!started) return;
                    long remaining=deadline-System.nanoTime();
                    if(remaining<=0) throw new java.net.SocketTimeoutException("Frame deadline exceeded");
                    int millis=(int)Math.max(1,java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(remaining));
                    socket.setSoTimeout(idleTimeout==0?millis:Math.min(idleTimeout,millis));
                }

                private void afterRead(int count) throws IOException {
                    if(count<=0) return;
                    if(!started) {
                        started=true;
                        deadline=System.nanoTime()+java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
                    } else if(deadline-System.nanoTime()<=0) {
                        throw new java.net.SocketTimeoutException("Frame deadline exceeded");
                    }
                }

                @Override public int read() throws IOException {
                    beforeRead();
                    int value=input.read();
                    afterRead(value<0?0:1);
                    return value;
                }

                @Override public int read(byte[] bytes,int offset,int length) throws IOException {
                    beforeRead();
                    int count=input.read(bytes,offset,length);
                    afterRead(count);
                    return count;
                }
            },admitFrame);
        } finally {
            if(!socket.isClosed()) socket.setSoTimeout(idleTimeout);
        }
    }
}
