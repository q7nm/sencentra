package io.github.q7nm.sencentra.routing;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import io.github.q7nm.sencentra.identity.NodeIdentity;
import io.github.q7nm.sencentra.network.metrics.TokenBucket;
import io.github.q7nm.sencentra.protocol.PacketType;
import io.github.q7nm.sencentra.protocol.RouteRequirements;

public final class RelayPolicy {

    public static final long DEFAULT_FILE_BYTES = 100L * 1024 * 1024;

    public record TextPolicy(boolean enabled, boolean contactsOnly, long bytesPerSecond) {

        public TextPolicy {
            if (bytesPerSecond < 0 || bytesPerSecond > 64L * 1024 * 1024
                    || bytesPerSecond > 0 && bytesPerSecond < 128L * 1024)
                throw new IllegalArgumentException("Invalid relay rate");
        }

        public static TextPolicy defaults() {
            return new TextPolicy(true, false, 0);
        }
    }

    private volatile long maxFileBytes;
    private volatile TextPolicy text = TextPolicy.defaults();
    private volatile Set<String> avoided = Set.of();
    private volatile Predicate<String> contacts = id -> false;
    private TokenBucket budget;

    public RelayPolicy(long maxFileBytes) {
        setMaxFileBytes(maxFileBytes);
    }

    public long getMaxFileBytes() {
        return maxFileBytes;
    }

    public void setMaxFileBytes(long bytes) {
        if (bytes < 0 || bytes > RouteRequirements.MAX_FILE_BYTES)
            throw new IllegalArgumentException("Invalid relay file limit");
        maxFileBytes = bytes;
    }

    public TextPolicy textPolicy() {
        return text;
    }

    public void setContacts(Predicate<String> value) {
        contacts = Objects.requireNonNull(value);
    }

    public synchronized void setTextPolicy(TextPolicy value) {
        Objects.requireNonNull(value);
        if (!value.equals(text)) {
            budget = value.bytesPerSecond() == 0 ? null
                    : new TokenBucket(Math.max(2L * 1024 * 1024, value.bytesPerSecond()), value.bytesPerSecond());
            text = value;
        }
    }

    public Set<String> avoidedNodes() {
        return avoided;
    }

    public void setAvoidedNodes(Set<String> ids) {
        var next = Set.copyOf(ids);
        if (next.size() > 16 || next.stream().anyMatch(id -> !NodeIdentity.isCanonicalId(id)))
            throw new IllegalArgumentException("Invalid avoided nodes");
        avoided = next;
    }

    public boolean avoids(String id) {
        return avoided.contains(id);
    }

    public boolean permitsPath(List<String> path) {
        for (int i = 1; i < path.size() - 1; i++)
            if (avoids(path.get(i)))
                return false;
        return true;
    }

    public RouteRequirements withAvoided(RouteRequirements requirements, String origin, String destination) {
        var ids = new LinkedHashSet<>(requirements.excludedNodes());
        for (String id : avoided.stream().sorted().toList())
            if (!id.equals(origin) && !id.equals(destination))
                ids.add(id);
        return new RouteRequirements(requirements.fileBytes(), List.copyOf(ids));
    }

    public boolean allowsText(String origin) {
        var current = text;
        return current.enabled() && (!current.contactsOnly() || contacts.test(origin));
    }

    public boolean allows(String nodeId, RouteRequirements requirements) {
        return requirements.permitsRelay(nodeId, maxFileBytes) && (requirements.requiresFileRelay() || text.enabled());
    }

    public boolean allows(String nodeId, RouteRequirements requirements, String origin) {
        return requirements.permitsRelay(nodeId, maxFileBytes)
                && (requirements.requiresFileRelay() || allowsText(origin));
    }

    public synchronized boolean admitText(PacketType type, String source, String destination, int bytes) {
        if (!text.enabled())
            return false;
        if (text.contactsOnly() && !contacts.test(source) && (type == PacketType.DATA || !contacts.test(destination)))
            return false;
        return budget == null || budget.tryConsume(bytes);
    }
}
