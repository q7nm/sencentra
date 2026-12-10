package io.github.q7nm.sencentra;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import io.github.q7nm.sencentra.app.ContactService;
import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.ContactStorage;
import io.github.q7nm.sencentra.storage.directory.PeerStorage;

@Tag("component")
@Tag("directory")
@Timeout(180)
final class DirectoryTest {

    private static String id(int n) {
        return String.format(Locale.ROOT, "%064x", n);
    }

    @Test
    void paginatesAndUpdatesDirectory(@TempDir Path root) throws Exception {
        try {
            var database = new DatabaseManager(root.resolve("sencentra.db"));
            database.initialize();
            var peers = new PeerStorage(database);
            var contacts = new ContactStorage(database);
            for (int i = 1; i <= 240; i++)
                peers.savePeer(new PeerInfo(id(i), new byte[] { 1 },
                        "Участник " + String.format(Locale.ROOT, "%03d", i), 1, 1));
            peers.savePeer(new PeerInfo(id(241), new byte[] { 1 }, "100%_literal", 1, 1));
            contacts.add(id(2), "Alias", null, null);
            contacts.add(id(500), "Offline", null, null);
            contacts.setAddress(id(500), "::1", 5000);
            var directlyConnected = new AtomicBoolean(true);
            var service = new ContactService(id(1), contacts, peers, p -> p.equals(id(3)) && directlyConnected.get(),
                    null);
            var found = service.searchDiscovered("УЧАСТНИК", 100, 0);
            assertTrue(found.size() == 100 && found.getFirst().nodeId().equals(id(3))
                    && found.getFirst().directlyConnected(), "Page and Unicode search");
            directlyConnected.set(false);
            var disconnected = service.discoveredPrefix("участник 003", 31);
            assertTrue(
                    disconnected.size() == 1 && !disconnected.getFirst().directlyConnected()
                            && disconnected.getFirst().discovered(),
                    "Disconnected node remains known but not directly connected");
            directlyConnected.set(true);
            assertTrue(service.discoveredPrefix("участник 003", 31).getFirst().directlyConnected(),
                    "Reconnected node state refreshed");
            var second = service.searchDiscovered("участник", 100, 100);
            var third = service.searchDiscovered("участник", 100, 200);
            var ids = new HashSet<String>();
            for (var page : List.of(found, second, third))
                for (var entry : page)
                    assertTrue(ids.add(entry.nodeId()) && !entry.contact(), "Duplicate or saved peer");
            assertTrue(ids.size() == 238 && !ids.contains(id(1)) && !ids.contains(id(2)), "Exclusions");
            assertTrue(service.searchDiscovered("%_", 10, 0).getFirst().nodeId().equals(id(241)), "Literal search");
            assertTrue(service.getContacts("alias", 10, 0).getFirst().nodeId().equals(id(2)), "Nickname search");
            var offline = service.getContacts("offline", 10, 0).getFirst();
            assertTrue(!offline.discovered() && offline.manualHost().equals("::1") && offline.manualPort() == 5000,
                    "Manual unresolved contact");
            assertTrue(service.getContacts("УЧАСТНИК 002", 10, 0).size() == 1, "Contact public name search");
            service.addContact(id(3), null);
            assertTrue(service.searchDiscovered("участник 003", 10, 0).isEmpty(), "Selected contact still visible");
            service.addContact(id(501), "New contact", "2001:db8::1", 57725);
            var added = service.getEntry(id(501));
            assertTrue(added.contact() && "New contact".equals(added.nickname())
                    && "2001:db8::1".equals(added.manualHost()) && Integer.valueOf(57725).equals(added.manualPort()),
                    "Atomic contact address");
            service.addContact(id(501), "Replacement", "example.org", 1234);
            var retained = service.getEntry(id(501));
            assertTrue(added.equals(retained), "Duplicate add changed contact");
            try {
                service.addContact(id(502), "Invalid", "::1", 65536);
                throw new AssertionError("Invalid address accepted");
            } catch (IllegalArgumentException expected) {
            }
            assertTrue(!service.getEntry(id(502)).contact(), "Invalid add left a contact");
            try {
                service.addContact(id(503), "Invalid", null, 57725);
                throw new AssertionError("Port without host accepted");
            } catch (IllegalArgumentException expected) {
            }
            assertTrue(!service.getEntry(id(503)).contact(), "Port-only add left a contact");

            try {
                service.searchDiscovered("", 501, 0);
                throw new AssertionError("Invalid page accepted");
            } catch (IllegalArgumentException expected) {
            }
            for (int i = 600; i < 1150; i++)
                peers.savePeer(
                        new PeerInfo(id(i), new byte[] { 1 }, "Scroll " + String.format(Locale.ROOT, "%04d", i), 1, 1));
            var prefix = service.discoveredPrefix("scroll", 31);
            assertTrue(prefix.size() == 31, "Initial scroll prefix");
            var extended = service.discoveredPrefix("scroll", 61);
            assertTrue(extended.size() == 61 && extended.subList(0, 31).equals(prefix), "Growing scroll prefix");
            var complete = service.discoveredPrefix("scroll", 601);
            assertTrue(complete.size() == 550 && complete.stream().map(e -> e.nodeId()).distinct().count() == 550,
                    "Scroll prefix truncated at legacy page limit or duplicated");
            service.addContact(id(600), null);
            var refreshed = service.discoveredPrefix("scroll", 61);
            assertTrue(refreshed.size() == 61 && refreshed.getFirst().nodeId().equals(id(601))
                    && refreshed.getLast().nodeId().equals(id(661)), "Scroll prefix refresh after removal");
            assertTrue(service.discoveredPrefix(id(900), 31).size() == 1, "Scroll prefix search by Node ID");
            for (int i = 601; i < 1150; i++)
                contacts.add(id(i), null, null, null);
            var savedPrefix = service.contactsPrefix("SCROLL", 51);
            var savedAll = service.contactsPrefix("scroll", 601);
            assertTrue(savedAll.size() == 550 && savedAll.stream().map(e -> e.nodeId()).distinct().count() == 550,
                    "Saved contacts prefix truncated or duplicated");
            assertTrue(savedAll.subList(0, 51).equals(savedPrefix), "Saved prefix ordering");
            try {
                service.getContacts("", 501, 0);
                throw new AssertionError("Paged contacts lost limit");
            } catch (IllegalArgumentException expected) {
            }
            service.addContact(id(1200), "Awaiting discovery");
            assertTrue(service.getEntry(id(1200)).contact() && !service.getEntry(id(1200)).discovered(),
                    "Unknown saved node should remain distinguishable");
            peers.savePeer(new PeerInfo(id(1200), new byte[] { 1 }, "Newly discovered", 1, 1));
            var discovered = service.getEntry(id(1200));
            assertTrue(discovered.discovered() && "Awaiting discovery".equals(discovered.nickname()),
                    "Discovery must clear unknown state and preserve nickname");
            long now = System.currentTimeMillis();
            peers.updateLastSeen(id(4), now);
            peers.updateLastSeen(id(5), now - 1);
            peers.saveAddress(new PeerAddress(id(4), "2001:db8::4", 1001, null, now - 1000, new byte[] { 1 }));
            peers.saveAddress(new PeerAddress(id(4), "2001:db8::4", 1002, now, now - 1000, new byte[] { 2 }));
            peers.saveAddress(new PeerAddress(id(4), "2001:db8::4", 1003, null, now, new byte[] { 3 }));
            peers.saveAddress(new PeerAddress(id(5), "2001:db8::5", 1001, null, now, new byte[] { 4 }));
            peers.saveAddress(new PeerAddress(id(6), "2001:db8::6", 1001, null,
                    now - PeerAddress.ADDRESS_TTL_MILLIS - 1000, new byte[] { 5 }));
            peers.saveAddress(new PeerAddress(id(7), "2001:db8::7", 1001, null, now, null));
            peers.saveAddress(new PeerAddress(id(1), "2001:db8::1", 1001, null, now, new byte[] { 6 }));
            var announced = peers.findAnnouncedAddresses(id(1));
            assertTrue(announced.size() == 4,
                    "Joined announcements exclude local, expired, unsigned and addressless peers");
            assertTrue(announced.stream().map(row -> row.address().port()).toList()
                    .equals(List.of(1003, 1002, 1001, 1001)), "Joined announcement ordering");
            assertTrue(announced.stream().map(row -> row.peer().nodeId()).toList()
                    .equals(List.of(id(4), id(4), id(4), id(5))), "Joined address ownership");
            var separate = peers.findAddresses(id(4));
            for (int i = 0; i < separate.size(); i++) {
                var joined = announced.get(i).address();
                var address = separate.get(i);
                assertTrue(joined.port() == address.port()
                        && Objects.equals(joined.lastSuccessful(), address.lastSuccessful())
                        && Arrays.equals(joined.signature(), address.signature()), "Joined address fields");
            }
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(p);
            }
        }
    }
}
