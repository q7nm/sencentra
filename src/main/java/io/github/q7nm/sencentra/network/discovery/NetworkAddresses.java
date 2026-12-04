package io.github.q7nm.sencentra.network.discovery;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.*;

public final class NetworkAddresses {

    private NetworkAddresses() {
    }

    public static String normalizeHost(String host) {
        if (host != null && host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    public static InetAddress resolveBind(String host) throws UnknownHostException {
        if (host == null || "*".equals(host))
            return null;
        InetAddress address = InetAddress.getByName(normalizeHost(host));
        if (address.isMulticastAddress())
            throw new IllegalArgumentException("Invalid bind address");
        return address.isAnyLocalAddress() ? null : address;
    }

    public static List<InetAddress> resolve(String host) throws UnknownHostException {
        return Arrays.stream(InetAddress.getAllByName(normalizeHost(host)))
                .sorted(Comparator.comparingInt(address -> address instanceof Inet6Address ? 0 : 1))
                .toList();
    }

    /**
     * A local address is only our own listener when its port and bind also match.
     * Other Sencentra profiles on the same host may use different ports or binds.
     */
    public static boolean isLocalListener(InetAddress address, int port,
            InetAddress bind, int listenerPort) {
        if (port != listenerPort)
            return false;
        if (bind != null && !bind.isAnyLocalAddress())
            return bind.equals(address);
        if (address.isAnyLocalAddress() || address.isLoopbackAddress())
            return true;
        try {
            return NetworkInterface.getByInetAddress(address) != null;
        } catch (SocketException ignored) {
            // The authenticated HELLO checks remain the fallback.
            return false;
        }
    }

    public static List<String> advertised(InetAddress bind, String override) {
        if (override != null)
            return List.of(normalizeHost(override));
        if (bind != null)
            return bind.isLinkLocalAddress() ? List.of() : List.of(unscoped(bind));
        List<InetAddress> addresses = new ArrayList<>();
        try {
            for (NetworkInterface iface : NetworkInterface.networkInterfaces().toList()) {
                if (!iface.isUp() || iface.isLoopback())
                    continue;
                iface.inetAddresses().filter(address -> !address.isAnyLocalAddress()
                        && !address.isLoopbackAddress() && !address.isMulticastAddress()
                        && !address.isLinkLocalAddress()).forEach(addresses::add);
            }
        } catch (SocketException ignored) {
        }
        List<String> ipv6 = addresses.stream().filter(Inet6Address.class::isInstance)
                .map(NetworkAddresses::unscoped).distinct().sorted().toList();
        List<String> ipv4 = addresses.stream().filter(address -> !(address instanceof Inet6Address))
                .map(nonnullValue -> Objects.requireNonNull(nonnullValue).getHostAddress()).distinct().sorted()
                .toList();
        List<String> selected = new ArrayList<>();
        for (int i = 0; i < Math.max(ipv6.size(), ipv4.size()) && selected.size() < 8; i++) {
            if (i < ipv6.size())
                selected.add(ipv6.get(i));
            if (i < ipv4.size() && selected.size() < 8)
                selected.add(ipv4.get(i));
        }
        return List.copyOf(selected);
    }

    private static String unscoped(InetAddress address) {
        String host = address.getHostAddress();
        int zone = host.indexOf('%');
        return zone < 0 ? host : host.substring(0, zone);
    }

    public static String endpoint(String host, int port) {
        return (host.contains(":") ? "[" + host + "]" : host) + ":" + port;
    }

    public static int familyPriority(String host) {
        return host.contains(":") ? 0 : 1;
    }
}
