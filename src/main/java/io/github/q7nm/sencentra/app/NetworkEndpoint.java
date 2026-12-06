package io.github.q7nm.sencentra.app;

public record NetworkEndpoint(String host, int port) {

    public NetworkEndpoint {
        if (host == null || host.isBlank() || port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid network endpoint");
    }

    public String display() {
        return (host.indexOf(':') >= 0 && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + port;
    }
}
