package io.github.q7nm.spark.network.transport;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.q7nm.spark.config.NetworkLimits;
import io.github.q7nm.spark.network.discovery.NetworkAddresses;
import io.github.q7nm.spark.network.metrics.NetworkStatistics;
import io.github.q7nm.spark.protocol.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class TransportHardeningCheck {
    private static void check(boolean value,String message) {
        if(!value) throw new AssertionError(message);
    }

    private static byte[] frame(byte[] body) throws IOException {
        var bytes=new ByteArrayOutputStream();
        try(var output=new DataOutputStream(bytes)) {
            output.writeInt(body.length);output.write(body);
        }
        return bytes.toByteArray();
    }

    private static void reject(FrameCodec codec,byte[] bytes) throws Exception {
        try {
            codec.read(new ByteArrayInputStream(bytes));
            throw new AssertionError("Invalid frame accepted");
        } catch(IOException expected) {}
    }

    public static void main(String[] args) throws Exception {
        var statistics=new NetworkStatistics();
        var codec=new FrameCodec(statistics);
        var mapper=new ObjectMapper();
        var packet=new Packet(PacketType.PING,"a".repeat(64),"b".repeat(64),"test",0,List.of(),0,mapper.createObjectNode());
        byte[] valid=mapper.writeValueAsBytes(packet);
        byte[] expectedFrame=frame(valid);
        var encoded=new ByteArrayOutputStream();
        check(codec.write(encoded,packet)==expectedFrame.length,"Wire byte count changed");
        check(java.util.Arrays.equals(encoded.toByteArray(),expectedFrame),"Wire bytes changed");
        check(codec.write(encoded,packet,size->false)==0,"Denied write returned bytes");
        check(java.util.Arrays.equals(encoded.toByteArray(),expectedFrame),"Denied write emitted bytes");
        check(statistics.snapshot().sentFrames()==1 && statistics.snapshot().sentBytes()==expectedFrame.length,
                "Sent frame accounting changed");
        var concatenated=new ByteArrayOutputStream();
        concatenated.write(expectedFrame);
        concatenated.write(expectedFrame);
        var input=new ByteArrayInputStream(concatenated.toByteArray()) {
            @Override public synchronized int read(byte[] b,int off,int len) {
                return super.read(b,off,Math.min(len,1));
            }
        };
        check(codec.read(input).equals(packet),"Fragmented frame changed");
        check(codec.read(input).equals(packet),"Adjacent frame changed");
        check(codec.read(input)==null,"Frame boundary changed");
        check(statistics.snapshot().receivedFrames()==2 && statistics.snapshot().receivedBytes()==2L*expectedFrame.length,
                "Received frame accounting changed");
        check(codec.read(new ByteArrayInputStream(new byte[0]))==null,"EOF changed");
        reject(codec,new byte[]{0,0,0,0});
        reject(codec,new byte[]{-1,-1,-1,-1});
        reject(codec,new byte[]{0,16,0,1});
        reject(codec,new byte[]{0,0});
        reject(codec,new byte[]{0,0,0,2,123});
        reject(codec,frame("null".getBytes(StandardCharsets.UTF_8)));
        reject(codec,frame((new String(valid,StandardCharsets.UTF_8)+" {}").getBytes(StandardCharsets.UTF_8)));
        String duplicate=new String(valid,StandardCharsets.UTF_8).replaceFirst("\\{","{\\\"type\\\":\\\"PING\\\",");
        reject(codec,frame(duplicate.getBytes(StandardCharsets.UTF_8)));
        var denied=new ByteArrayInputStream(frame(valid));
        try {
            codec.read(denied,bytes->false);
            throw new AssertionError("Denied frame accepted");
        } catch(IOException expected) {
            check(denied.available()==valid.length,"Body read before admission");
        }
        try(var listener=new ServerSocket(0,8,InetAddress.getLoopbackAddress());
            var client=new Socket(InetAddress.getLoopbackAddress(),listener.getLocalPort());
            var server=listener.accept()) {
            server.setSoTimeout(2000);
            var worker=Executors.newSingleThreadExecutor();
            try {
                var reading=worker.submit(()->SocketFrameReader.read(codec,server,n->true,350));
                var out=client.getOutputStream();
                out.write(new byte[]{0,0,1,0});out.flush();
                for(int i=0;i<8;i++) {
                    Thread.sleep(90);
                    if(reading.isDone()) break;
                    out.write(0);out.flush();
                }
                try {
                    reading.get(2,TimeUnit.SECONDS);
                    throw new AssertionError("Slow frame not rejected");
                } catch(ExecutionException expected) {
                    check(expected.getCause() instanceof SocketTimeoutException,"Wrong slow frame failure");
                }
                check(server.getSoTimeout()==2000,"Idle timeout not restored");
            } finally { worker.shutdownNow(); }
        }
        try(var listener=new ServerSocket(0,8,InetAddress.getLoopbackAddress());
            var client=new Socket(InetAddress.getLoopbackAddress(),listener.getLocalPort());
            var server=listener.accept()) {
            server.setSoTimeout(2000);
            var worker=Executors.newSingleThreadExecutor();
            try {
                var reading=worker.submit(()->SocketFrameReader.read(codec,server,n->true,200));
                Thread.sleep(350);
                client.getOutputStream().write(frame(valid));client.getOutputStream().flush();
                check(reading.get(2,TimeUnit.SECONDS).equals(packet),"Idle time counted against frame");
            } finally { worker.shutdownNow(); }
        }

        try (var connection = new SocketPeerConnection(new Socket(),codec,p->{},e->{})) {
            check(NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND > NetworkLimits.INPUT_BYTES_PER_SECOND
                    && NetworkLimits.DIRECT_FILE_BYTES_PER_SECOND < NetworkLimits.AUTH_INPUT_BYTES_PER_SECOND,
                    "authenticated/direct rate separation");
            for (int i=0;i<8;i++) check(connection.admitInboundFrame(1024*1024),"pre-auth byte burst");
            check(!connection.admitInboundFrame(1024*1024),"pre-auth limit removed");
            connection.markAuthenticated();
            for (int i=0;i<16;i++) check(connection.admitInboundFrame(1024*1024),"authenticated byte burst");
            connection.markAuthenticated();
            check(!connection.admitInboundFrame(1024*1024),"repeat authentication reset byte budget");
        }
        var loopback4 = InetAddress.getByName("127.0.0.1");
        var loopback6 = InetAddress.getByName("::1");
        check(NetworkAddresses.isLocalListener(loopback4,57725,null,57725),"IPv4 own listener");
        check(NetworkAddresses.isLocalListener(loopback6,57725,null,57725),"IPv6 own listener");
        check(!NetworkAddresses.isLocalListener(loopback4,57726,null,57725),"Another local profile");
        check(!NetworkAddresses.isLocalListener(loopback4,57725,loopback6,57725),"Different explicit bind");
        check(NetworkAddresses.isLocalListener(loopback6,57725,loopback6,57725),"Matching explicit bind");
        for (var iface : NetworkInterface.networkInterfaces().toList()) {
            for (var address : iface.inetAddresses().toList()) {
                check(NetworkAddresses.isLocalListener(address,57725,null,57725),"Local interface listener");
                check(!NetworkAddresses.isLocalListener(address,57726,null,57725),"Other local port");
            }
        }
        try (var own = new ServerSocket(0,8,loopback4);
                var other = new ServerSocket(0,8,loopback4)) {
            var tcp = new TcpClient(codec,p->{},e->{},c->{},1000,
                    ep -> !NetworkAddresses.isLocalListener(ep.getAddress(),ep.getPort(),null,own.getLocalPort()));
            try {
                tcp.connect("127.0.0.1",own.getLocalPort()).close();
                throw new AssertionError("Own listener was dialed");
            } catch (IOException expected) {
                check(expected.getMessage().startsWith("No permitted endpoint"),"Unexpected rejection");
            }
            other.setSoTimeout(2000);
            try (var connected = tcp.connect("127.0.0.1",other.getLocalPort());
                    var accepted = other.accept()) {
                check(connected.isOpen(),"Other profile connection was rejected");
            }
        }
        var settingsRoot = java.nio.file.Files.createTempDirectory("spark-network-settings-");
        try {
            var database = new io.github.q7nm.spark.storage.DatabaseManager(settingsRoot.resolve("spark.db"));
            database.initialize();
            var settings = new io.github.q7nm.spark.storage.SettingsStorage(database);
            var defaults = io.github.q7nm.spark.config.NetworkPreferences.defaults();
            check(io.github.q7nm.spark.config.NetworkPreferences.load(settings).equals(defaults),"network defaults");
            var saved = new io.github.q7nm.spark.config.NetworkPreferences(57726,"::1","localhost");
            saved.save(settings);
            var loaded = io.github.q7nm.spark.config.NetworkPreferences.load(
                    new io.github.q7nm.spark.storage.SettingsStorage(database));
            check(loaded.equals(saved),"network settings persisted");
            check(loaded.override(57727,null,null).port()==57727
                    && loaded.override(57727,null,null).bindHost().equals("::1"),"explicit port override");
            check(defaults.override(57728,"127.0.0.1",null).advertisedHost()==null,"default recovery override");
            try {
                new io.github.q7nm.spark.config.NetworkPreferences(0,null,null);
                throw new AssertionError("Invalid port accepted");
            } catch (IllegalArgumentException expected) {}
            try {
                new io.github.q7nm.spark.config.NetworkPreferences(57725,"bad host",null);
                throw new AssertionError("Invalid address accepted");
            } catch (IllegalArgumentException expected) {}
            settings.saveSetting("network_startup_v1","broken");
            try {
                io.github.q7nm.spark.config.NetworkPreferences.load(settings);
                throw new AssertionError("Malformed preferences accepted");
            } catch (java.sql.SQLException expected) {}
            defaults.save(settings);
            check(io.github.q7nm.spark.config.NetworkPreferences.load(settings).equals(defaults),"network defaults restored");
        } finally {
            try (var files = java.nio.file.Files.walk(settingsRoot)) {
                for (var file : files.sorted(java.util.Comparator.reverseOrder()).toList())
                    java.nio.file.Files.deleteIfExists(file);
            }
        }
        var stalled=new StalledSocket();
        var connection=new SocketPeerConnection(stalled,codec,p->{},e->{},false,1000,200);
        var worker=Executors.newSingleThreadExecutor();
        try {
            var sending=worker.submit(()->connection.send(packet));
            check(stalled.entered.await(2,TimeUnit.SECONDS),"Write never started");
            try {
                sending.get(3,TimeUnit.SECONDS);
                throw new AssertionError("Stalled write succeeded");
            } catch(ExecutionException expected) {
                check(expected.getCause() instanceof IOException && stalled.isClosed(),"Stalled write not interrupted");
            }
        } finally { connection.close();worker.shutdownNow(); }
        System.out.println("SPARK adversarial frame parsing, slow-reader and stalled-write deadline checks passed");
    }

    private static final class StalledSocket extends Socket {
        private final CountDownLatch entered=new CountDownLatch(1);
        private final CountDownLatch release=new CountDownLatch(1);
        private final AtomicBoolean closed=new AtomicBoolean();
        @Override public OutputStream getOutputStream() {
            return new OutputStream() {
                @Override public void write(int value) throws IOException {
                    entered.countDown();
                    try {
                        if(!release.await(5,TimeUnit.SECONDS)) throw new IOException("Fixture timeout");
                    } catch(InterruptedException e) {
                        Thread.currentThread().interrupt();throw new IOException(e);
                    }
                    throw new IOException("Socket closed");
                }
            };
        }
        @Override public boolean isClosed() { return closed.get(); }
        @Override public void close() { closed.set(true);release.countDown(); }
    }
}
