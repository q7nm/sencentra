package io.github.q7nm.sencentra;

import io.github.q7nm.sencentra.app.ContactService;
import io.github.q7nm.sencentra.peer.PeerInfo;
import io.github.q7nm.sencentra.peer.PeerAddress;
import io.github.q7nm.sencentra.storage.DatabaseManager;
import io.github.q7nm.sencentra.storage.directory.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

public final class DirectoryCheck {

        private static String id(int n) {
                return String.format(Locale.ROOT, "%064x", n);
        }

        private static void check(boolean value, String message) {
                if (!value)
                        throw new AssertionError(message);
        }

        public static void main(String[] args) throws Exception {
                Path root = Files.createTempDirectory("sencentra-directory-check-");
                try {
                        var database = new DatabaseManager(root.resolve("sencentra.db"));
                        database.initialize();
                        var peers = new PeerStorage(database);
                        var contacts = new ContactStorage(database);
                        for (int i = 1; i <= 240; i++)
                                peers.savePeer(new PeerInfo(id(i), new byte[] { 1 },
                                                "Участник " + String.format(Locale.ROOT, "%03d", i), 1, 1));
                        peers.savePeer(new PeerInfo(id(241), new byte[] { 1 }, "100%_literal", 1, 1));
                        contacts.add(id(2), "Alias");
                        contacts.add(id(500), "Offline");
                        contacts.setAddress(id(500), "::1", 5000);
                        var directlyConnected = new AtomicBoolean(true);
                        var service = new ContactService(id(1), contacts, peers,
                                        p -> p.equals(id(3)) && directlyConnected.get(),
                                        null);
                        var found = service.searchDiscovered("УЧАСТНИК", 100, 0);
                        check(found.size() == 100 && found.getFirst().nodeId().equals(id(3))
                                        && found.getFirst().directlyConnected(), "Page and Unicode search");
                        directlyConnected.set(false);
                        var disconnected = service.discoveredPrefix("участник 003", 31);
                        check(disconnected.size() == 1 && !disconnected.getFirst().directlyConnected()
                                        && disconnected.getFirst().discovered(),
                                        "Disconnected node remains known but not directly connected");
                        directlyConnected.set(true);
                        check(service.discoveredPrefix("участник 003", 31).getFirst().directlyConnected(),
                                        "Reconnected node state refreshed");
                        var second = service.searchDiscovered("участник", 100, 100);
                        var third = service.searchDiscovered("участник", 100, 200);
                        var ids = new HashSet<String>();
                        for (var page : List.of(found, second, third))
                                for (var entry : page)
                                        check(ids.add(entry.nodeId()) && !entry.contact(), "Duplicate or saved peer");
                        check(ids.size() == 238 && !ids.contains(id(1)) && !ids.contains(id(2)), "Exclusions");
                        check(service.searchDiscovered("%_", 10, 0).getFirst().nodeId().equals(id(241)),
                                        "Literal search");
                        check(service.getContacts("alias", 10, 0).getFirst().nodeId().equals(id(2)), "Nickname search");
                        var offline = service.getContacts("offline", 10, 0).getFirst();
                        check(!offline.discovered() && offline.manualHost().equals("::1")
                                        && offline.manualPort() == 5000,
                                        "Manual unresolved contact");
                        check(service.getContacts("УЧАСТНИК 002", 10, 0).size() == 1, "Contact public name search");
                        service.addContact(id(3), null);
                        check(service.searchDiscovered("участник 003", 10, 0).isEmpty(),
                                        "Selected contact still visible");
                        service.addContact(id(501), "New contact", "2001:db8::1", 57725);
                        var added = service.getEntry(id(501));
                        check(added.contact() && "New contact".equals(added.nickname())
                                        && "2001:db8::1".equals(added.manualHost())
                                        && Integer.valueOf(57725).equals(added.manualPort()), "Atomic contact address");
                        service.addContact(id(501), "Replacement", "example.org", 1234);
                        var retained = service.getEntry(id(501));
                        check(added.equals(retained), "Duplicate add changed contact");
                        try {
                                service.addContact(id(502), "Invalid", "::1", 65536);
                                throw new AssertionError("Invalid address accepted");
                        } catch (IllegalArgumentException expected) {
                        }
                        check(!service.getEntry(id(502)).contact(), "Invalid add left a contact");
                        try {
                                service.addContact(id(503), "Invalid", null, 57725);
                                throw new AssertionError("Port without host accepted");
                        } catch (IllegalArgumentException expected) {
                        }
                        check(!service.getEntry(id(503)).contact(), "Port-only add left a contact");

                        try {
                                service.searchDiscovered("", 501, 0);
                                throw new AssertionError("Invalid page accepted");
                        } catch (IllegalArgumentException expected) {
                        }
                        for (int i = 600; i < 1150; i++)
                                peers.savePeer(
                                                new PeerInfo(id(i), new byte[] { 1 },
                                                                "Scroll " + String.format(Locale.ROOT, "%04d", i), 1,
                                                                1));
                        var prefix = service.discoveredPrefix("scroll", 31);
                        check(prefix.size() == 31, "Initial scroll prefix");
                        var extended = service.discoveredPrefix("scroll", 61);
                        check(extended.size() == 61 && extended.subList(0, 31).equals(prefix), "Growing scroll prefix");
                        var complete = service.discoveredPrefix("scroll", 601);
                        check(complete.size() == 550
                                        && complete.stream().map(e -> e.nodeId()).distinct().count() == 550,
                                        "Scroll prefix truncated at legacy page limit or duplicated");
                        service.addContact(id(600), null);
                        var refreshed = service.discoveredPrefix("scroll", 61);
                        check(refreshed.size() == 61 && refreshed.getFirst().nodeId().equals(id(601))
                                        && refreshed.getLast().nodeId().equals(id(661)),
                                        "Scroll prefix refresh after removal");
                        check(service.discoveredPrefix(id(900), 31).size() == 1, "Scroll prefix search by Node ID");
                        for (int i = 601; i < 1150; i++)
                                contacts.add(id(i), null);
                        var savedPrefix = service.contactsPrefix("SCROLL", 51);
                        var savedAll = service.contactsPrefix("scroll", 601);
                        check(savedAll.size() == 550
                                        && savedAll.stream().map(e -> e.nodeId()).distinct().count() == 550,
                                        "Saved contacts prefix truncated or duplicated");
                        check(savedAll.subList(0, 51).equals(savedPrefix), "Saved prefix ordering");
                        try {
                                service.getContacts("", 501, 0);
                                throw new AssertionError("Paged contacts lost limit");
                        } catch (IllegalArgumentException expected) {
                        }
                        service.addContact(id(1200), "Awaiting discovery");
                        check(service.getEntry(id(1200)).contact() && !service.getEntry(id(1200)).discovered(),
                                        "Unknown saved node should remain distinguishable");
                        peers.savePeer(new PeerInfo(id(1200), new byte[] { 1 }, "Newly discovered", 1, 1));
                        var discovered = service.getEntry(id(1200));
                        check(discovered.discovered() && "Awaiting discovery".equals(discovered.nickname()),
                                        "Discovery must clear unknown state and preserve nickname");
                        long now = System.currentTimeMillis();
                        peers.updateLastSeen(id(4), now);
                        peers.updateLastSeen(id(5), now - 1);
                        peers.saveAddress(new PeerAddress(id(4), "2001:db8::4", 1001, null, now - 1000,
                                        new byte[] { 1 }));
                        peers.saveAddress(
                                        new PeerAddress(id(4), "2001:db8::4", 1002, now, now - 1000, new byte[] { 2 }));
                        peers.saveAddress(new PeerAddress(id(4), "2001:db8::4", 1003, null, now, new byte[] { 3 }));
                        peers.saveAddress(new PeerAddress(id(5), "2001:db8::5", 1001, null, now, new byte[] { 4 }));
                        peers.saveAddress(new PeerAddress(id(6), "2001:db8::6", 1001, null,
                                        now - PeerAddress.ADDRESS_TTL_MILLIS - 1000, new byte[] { 5 }));
                        peers.saveAddress(new PeerAddress(id(7), "2001:db8::7", 1001, null, now, null));
                        peers.saveAddress(new PeerAddress(id(1), "2001:db8::1", 1001, null, now, new byte[] { 6 }));
                        var announced = peers.findAnnouncedAddresses(id(1));
                        check(announced.size() == 4,
                                        "Joined announcements exclude local, expired, unsigned and addressless peers");
                        check(announced.stream().map(row -> row.address().port()).toList()
                                        .equals(List.of(1003, 1002, 1001, 1001)),
                                        "Joined announcement ordering");
                        check(announced.stream().map(row -> row.peer().nodeId()).toList()
                                        .equals(List.of(id(4), id(4), id(4), id(5))),
                                        "Joined address ownership");
                        var separate = peers.findAddresses(id(4));
                        for (int i = 0; i < separate.size(); i++) {
                                var joined = announced.get(i).address();
                                var address = separate.get(i);
                                check(joined.port() == address.port()
                                                && Objects.equals(joined.lastSuccessful(), address.lastSuccessful())
                                                && Arrays.equals(joined.signature(), address.signature()),
                                                "Joined address fields");
                        }
                        System.out.println("Sencentra directory and continuous scroll prefix checks passed");
                } finally {
                        try (var paths = Files.walk(root)) {
                                for (Path p : paths.sorted(Comparator.reverseOrder()).toList())
                                        Files.deleteIfExists(p);
                        }
                }
        }
}
