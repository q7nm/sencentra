# Sencentra

Sencentra is a prototype of a secure peer-to-peer messaging system with adaptive route discovery, relay nodes, and end-to-end encryption.

The application has a new display name and Maven artifact ID (`sencentra`). The Java package namespace is `io.github.q7nm.sencentra`; native distributions use the Sencentra name. The desktop application ID is `io.github.q7nm.sencentra` and the Linux desktop entry expects `sencentra` on PATH; profile paths now use lowercase `sencentra` on Linux, Windows and macOS. The database is `sencentra.db`; application settings are stored there. Sencentra does not use a separate application config directory. The desktop launcher inherits standard input/output and does not create persistent log files or log directories. Windows GUI launched without a console may not expose diagnostic output. Existing logs in older locations are not moved or deleted. There is no lookup or automatic migration of old SPARK profile paths. Existing files are left untouched; keep a separate backup before updating. Sencentra uses its own format generation: SQLite schema 1 with application ID SNDB (0x534E4442), identity, encrypted session messages, local history and file chunks version 1, and SENCENTRA cryptographic domains. Original SPARK profiles and pre-reset Sencentra databases and identity files are unsupported. Use a fresh profile and update all peers and relays together; do not manually change database version numbers or ciphertext headers. Earlier development archives containing obsolete identity/database formats cannot be restored. Renaming old files is not a migration; retain the old files and matching build separately if access to historical data is needed.

Sencentra provides an interactive console and an experimental GTK 4/Libadwaita desktop interface over the same application core. It is a development prototype, not a production-ready or independently security-audited messenger. Console colors are enabled automatically in terminals that advertise color support. Set `NO_COLOR=1` to disable them or `FORCE_COLOR=1` to force them.

[Architecture](docs/architecture.md) · [Verification status and remaining release checks](docs/validation.md) · [Distribution build instructions](packaging/README.md)

## Requirements

- Java 25
- Maven 3.9 or newer

## Build and run distributions

```bash
mvn clean package
```

The executable JAR in `target/` contains the Java runtime dependencies (original dependency JARs, including signed Bouncy Castle and SQLite native resources). It defaults to the GTK interface; use `--cli` for the console. Java 25 is required; the GUI additionally requires native GTK 4.14+ and Libadwaita 1.5+.

```bash
java -jar target/sencentra-0.1.0-SNAPSHOT.jar
java -jar target/sencentra-0.1.0-SNAPSHOT.jar --cli
```

Build a distribution locally with `python scripts/package_desktop.py` (Python 3.12+, JDK 25 with `JAVA_HOME`, Maven on PATH). On Windows x64 it produces an EXE; on macOS it produces a DMG for the current architecture; on other systems it produces a single executable JAR. Use `--platform jar` to build the same JAR on any host. Windows/macOS installers include Java and GTK; the JAR requires Java 25 and system GTK/Libadwaita for the GUI. Windows and Linux use the same NSIS installer builder, with no Wine or WiX. On Linux x64 use `bash scripts/package_windows_podman.sh` or `python3 scripts/package_windows.py` with the native build tools installed. Packages and SHA-256 files are written to `dist/` without deleting existing builds. Native installers are development builds, not signed/notarized production releases. CI remains disabled. See [packaging/README.md](packaging/README.md) for prerequisites and testing.

## Run

```bash
mvn exec:java
```

Maven loads `.mvn/jvm.config` automatically to grant native access to classpath libraries, including SQLite JDBC. The focused test runner grants the same access to every Java subprocess and uses `--illegal-native-access=deny` to fail on unauthorized native calls. For direct classpath launches outside Maven or the packaged launcher, pass `--enable-native-access=ALL-UNNAMED` before `-cp`. This is a JVM permission, not a warning filter.

### Experimental GTK interface

Install the native GTK 4 and Libadwaita libraries for your platform:

- Fedora: `sudo dnf install gtk4 libadwaita libnotify`.
- macOS: `brew install gtk4 libadwaita`.
- Windows: MSYS2 MINGW64 terminal, `pacman -S mingw-w64-x86_64-gtk4 mingw-w64-x86_64-libadwaita`; add the matching MSYS2 bin directory to PATH for dependent DLLs. Use an x64 JDK with x64 libraries.

Run from the project directory on any of these systems:

```bash
mvn compile exec:exec@gtk
```

The GUI is launched in a separate JVM. Maven automatically applies the macOS and Windows profiles; Linux uses the default native-access flag. On macOS, the JVM starts GTK on the first thread and searches Homebrew library directories. On Windows, the default library path is C:/msys64/mingw64/bin. Override either with `-Dsencentra.gtk.libraryPath=...` if needed. Override the GTK application's network options with `-Dsencentra.gtk.args="--port 5001 --bind 127.0.0.1"`.

Create a profile or unlock an existing vault in the GTK window. Authentication and startup run on a background worker; the window cannot close during an active startup attempt. Close the main window to stop the node and release its profile lock. The default CLI entry point remains `mvn exec:java`. Enter unlocks an existing profile; on first launch it moves from the first password field to confirmation and submits from confirmation. The main window shows paged chats, archived chats, saved contacts and paged local message history. Contact search is local. Text messages can be sent with Enter (Shift+Enter inserts a newline), replied to, edited, retried when expired or deleted with explicit confirmation. The GUI marks incoming messages read when they meet the active-viewport observation rule described below, subject to the core privacy policy. Typing indicators use the existing ephemeral protocol; active input prepares a route/session when needed, with at most one outstanding typing preparation and a five-second retry interval per current peer. Incoming typing appears below the chat title. The core privacy policy remains authoritative. Up to 64 inactive drafts are retained in memory until shutdown; failed sends keep their text. Add contact opens a paginated list of locally discovered nodes; click a node to save it, or enter its Node ID and optionally a nickname, IP/hostname and peer TCP port in the manual form. The contact is saved even if route preparation fails. Forwarding, history search and desktop notification adapters are implemented; their native desktop behavior still requires verification on the target systems.

By default, Sencentra listens on TCP port 57725. The same number is used for UDP IPv4/IPv6 multicast LAN discovery. This is a private/dynamic port, not an exclusive IANA assignment. Use --port to override it.

To choose another port and the address announced to other peers:

```bash
mvn exec:java -Dexec.args="--port 5001 --host 192.168.1.10"
```

The host value is the address other nodes should use to connect to this node. It is not the address used to bind the server socket.

On the first launch, Sencentra creates a local vault protected by a master password. The vault contains a random master key encrypted with Argon2id-derived key material and AES-256-GCM. The same password unlocks the node's private identity key and local conversation history. The password itself is never stored.

This development build supports only the current identity format and does not import identity files from older builds. If an incompatible identity or database exists, stop Sencentra and move the entire data directory aside before creating a new identity. Keep the original data and backups; never delete the only copy.

## Testing two nodes on one computer

Each node must have its own identity and database. Open two terminals in the project directory.

Terminal A:

```bash
XDG_DATA_HOME=/tmp/sencentra-node-a mvn exec:java -Dexec.args="--port 5000 --host 127.0.0.1"
```

Terminal B:

```bash
XDG_DATA_HOME=/tmp/sencentra-node-b mvn exec:java -Dexec.args="--port 5001 --host 127.0.0.1"
```

Create a separate identity in each terminal. Then, in terminal A, connect to B:

```text
connect 127.0.0.1 5001
```

After the peers authenticate, discover a route to the other node:

```text
discover <nodeId-of-B>
```

Establish an end-to-end session:

```text
session <nodeId-of-B>
```

When preparing a conversation, Sencentra first tries a manually configured contact address, if present, followed by learned peer addresses. It checks cached candidates (including a direct route if available) and discovers paths through connected peers when no cached path verifies. Route discovery collects multiple replies and retains up to four paths per destination, preferring diversity of first hops when space is limited. A directly connected peer is represented as a one-hop candidate; all retained paths are ranked by estimated cost.

Send a message:

```text
send <nodeId-of-B> Hello from Sencentra!
```

The send command immediately saves the message to the encrypted local outbox and returns its stable message ID. The background sender prepares a route and secure session, then transmits the message. The receiver displays the decrypted message. A signed delivery acknowledgement changes the sender's stored status to `DELIVERED`.

## Offline messages

New outgoing messages are saved to SQLite before any network attempt. The locally encrypted text is used to prepare a fresh network ciphertext when sending or retrying. The outbox survives restart and runs only while Sencentra is open and unlocked.

- `QUEUED`: saved locally, no successful write to the network has been recorded.
- `SENT`: written to the network, awaiting a signed delivery acknowledgement.
- `DELIVERED`: authenticated acknowledgement received from the intended recipient.

The outbox supports up to eight active recipients concurrently, with ordered processing within each recipient. Failed attempts are deferred by 15 seconds; missing acknowledgements trigger a retry after 30 seconds. An interrupted attempt may remain reserved for up to 60 seconds. Actual delivery time depends on route discovery and other queued messages. After a recipient restart, the sender can still hold an obsolete session; the recipient rejects such ciphertext and the existing retry path establishes a fresh session. A targeted loopback test observed roughly 30–32 seconds to delivery with acknowledgement after such restarts; this delay remains unresolved. Retries reuse the same message ID, refresh the secure session when a prior ciphertext exists, and use fresh encryption nonces. The receiver checks the signed message identity and acknowledges already stored messages without displaying them again. If direct/routed delivery fails, Sencentra can place a signed HPKE-encrypted offline message at an eligible relay under its quota and retention policy. The recipient retrieves it and issues an authenticated receipt. Stored at a relay does not mean delivered to the recipient. Restored unfinished messages remain expired until an explicit retry.

## Automatic reconnect

After a successful authenticated outgoing `connect <host> [port]`, the initiator remembers the neighbor's Node ID and connection endpoint in SQLite. On startup and after a connection closes, Sencentra attempts to restore these selected links. A manually configured contact address, the newest learned address, the remembered endpoint and remaining learned addresses are considered in that order. Every restoration checks the expected Node ID during authentication. A successful restoration updates the remembered endpoint.

`neighbors` lists the saved automatic reconnect targets. `disconnect <nodeId>` closes the direct connection and removes the local reconnect target, even if it is already disconnected. It does not remove a contact, discard messages or block a new explicit/incoming connection. If the other node independently remembers the link, it can still initiate a connection. Sending a message can also initiate a direct connection independently of this list.

The reconnect worker handles one target at a time, checking every two seconds after the preceding attempt completes. Failed attempts use increasing delays of 5, 10, 20, 40 and up to 60 seconds. Incoming connections and nodes discovered through gossip are not automatically added to the reconnect list. Automatic connections for a particular message are not automatically remembered.

Direct peers exchange PING/PONG every 15 seconds. The authenticated socket idle read timeout is 45 seconds; once a frame starts, its receive deadline is 15 seconds. Stalled socket writes are interrupted by closing the connection after 15 seconds. If both peers connect simultaneously, they prefer the connection initiated by the node with the lexicographically smaller Node ID when resolving opposite-direction duplicates. Closing a replaced connection does not remove the replacement from the peer registry.

Existing peer-directory entries are not automatically promoted to reconnect neighbors. Establish the initial connection with `connect` after updating. This mechanism cannot find an isolated node whose address changed and is unknown to the remaining network; NAT traversal is not implemented.

## Contacts and peer addresses

A contact is identified by its stable Node ID, which is derived from the node's Ed25519 public key. IP addresses and ports are only connection hints and can change.

Peer address announcements are signed by the announcing node. Other peers verify the signature and the Node ID before saving or forwarding an address. Announcements include a timestamp and expire after seven days. A newer signed announcement updates the address information; older announcements cannot replace newer information. This protects the address book from unsigned or modified third-party announcements, but it does not solve NAT traversal or discover a public address when a node has no way to announce to the network.

The `peers` command displays the stable Node ID. Each user can set a public profile name with `profile <name>`; it is included in the node's signed announcement and shared with peers. Use `profile -` to clear it. A user can save a contact with `add <nodeId>` and assign a private local contact name with `rename <nodeId> <name>`. This local name overrides the profile name in that user's contact list and is never sent to other peers. Use `rename <nodeId> -` to clear it. If two contacts have the same name, their Node IDs still distinguish them.

The discovered node directory is separate from locally saved contacts. A contact can be saved using only its full Node ID, even if its public key or address is not known yet. Adding a contact saves it first and then attempts to locate it and establish an authenticated end-to-end session. If resolution fails, the contact remains saved. Use `session <nodeId>` to retry. Use `address <nodeId> <host> <port>` to store a private manual connection hint, or `address <nodeId> -` to clear it. The expected Node ID is checked before registering an authenticated connection. The hint is never included in peer announcements. Removing a contact does not erase its discovered identity or conversation history.

The directory distinguishes DIRECT (directly connected), KNOWN (identity discovered, reachability not established) and UNRESOLVED. Peer lists are sent in batches of at most 100 records; this remains a simple gossip-based directory, not a global presence service.

`ContactService` exposes saved contacts, searchable discovered nodes, paginated results, manual address management and asynchronous contact resolution. UI change notifications are available through `NodeRuntime.subscribe`.

## Conversations and unread messages

The conversation list is derived from locally stored messages, including messages waiting in the outbox. Each entry contains the peer's Node ID, local nickname or public profile name, latest message and timestamp, delivery status and unread count. Pinned conversations appear first; remaining conversations are ordered by the most recent locally saved message. Archived conversations are listed separately. A saved contact with no message history is not yet a conversation.

Use `chats [limit] [offset]` to list conversations and `history <nodeId> [limit] [offset]` to display a page of messages. History is displayed oldest to newest within the selected page, and only the incoming messages actually displayed are marked as read. The `read <nodeId>` command explicitly marks all currently stored incoming messages in that conversation as read. Reading the chat list does not change unread counts. Old messages present before the unread flag was introduced default to read.

Unread status is persisted locally and is independent of delivery acknowledgement. Read receipts are transmitted by default, but can be disabled with privacy settings; local unread tracking remains independent. Duplicate delivery attempts do not create unread entries. Message bodies and previews are decrypted only from the encrypted local history when requested.

The shared application API exposes `ChatService.getConversations(limit, offset)`, `getConversationHistory(peerId, limit, offset)`, `markRead(peerId, messageIds)` and `markConversationRead(peerId)`. Conversation changes are reported through the application event API described below.

## Application events

The console and GTK frontend subscribe to a single typed event stream using `NodeRuntime.subscribe(Consumer<AppEvent>)`. The returned Runnable unsubscribes that listener. Subscribe before loading the initial snapshot and reload the relevant state after a change event. The console subscribes before the runtime starts.

| Event | Meaning |
| --- | --- |
| DirectoryChanged | Contact list or discovered peer information changed |
| ConversationsChanged | Stored messages, delivery state, unread counts or peer labels changed |
| NetworkChanged | Peer connections or remembered neighbors may have changed; also emitted on startup |
| RoutesChanged | Routing table entries changed or expired |
| ProfileChanged | Local public profile name changed |
| MessageReceived | A newly stored incoming message |
| MessageDelivered | A signed delivery acknowledgement was stored |

Change notifications of the same type may be coalesced. Refresh notifications are invalidations, not snapshots or ordered status transitions: query the current state from the service when processing them. Incoming-message, delivery and notification detail events are not coalesced, but at most 128 are queued. On overflow new detail events may be dropped and a conversation refresh is scheduled; `NodeRuntime.droppedApplicationEvents()` counts losses. Events are in-memory notifications, not a persistent event log.

Listeners run sequentially on a separate daemon event-dispatch thread, not on socket reader threads. They should return quickly. GTK must schedule widget changes on its own main thread; database queries and decryption should be performed outside the UI thread. A runtime exception from one listener does not prevent other listeners from running. On shutdown the event bus stops accepting events and discards queued notifications; persisted messages and their statuses remain available at the next launch. Subscribers should also detach when their UI is destroyed.

## Project structure

- `app` — application startup and high-level chat workflow
- `cli` — interactive console and terminal colors
- `config` — platform-specific application paths
- `identity` — node identity and protected key storage
- `messaging` — message encryption, signatures and delivery
- `network` — Netty TCP transport, LAN discovery, metrics and relay operations
- `peer` — known peers and peer exchange
- `protocol` — packets, payloads, framing and packet dispatch
- `routing` — route discovery, route probing and packet forwarding
- `security` — authentication, key agreement, secure sessions and the local password vault
- `storage` — SQLite database and repositories
- `files` — encrypted attachments, local spool, live/offline transfer and transit policy
- `gui` — GTK desktop interface and background workers
- `backup` — encrypted profile snapshots and restoration
- `packaging` — executable JAR launcher and package checks

`ChatService` is the shared interface for the console and GTK user interface. It prepares the route and secure session before sending a message. The console does not implement that workflow itself.

## Console commands

| Command | Description |
| --- | --- |
| `help` | Show available commands |
| `stats` | Show runtime network counters |
| `status` | Show node status |
| `peers` | Show known peers |
| `neighbors` | Show automatic reconnect neighbors |
| `contacts [query]` | Show saved contacts |
| `search [query]` | Search discovered nodes not already saved |
| `add <nodeId> [nickname]` | Save a contact and attempt resolution |
| `remove <nodeId>` | Remove a contact |
| `address <nodeId> <host> <port>` | Set a private manual address |
| `address <nodeId> -` | Clear the manual address |
| `rename <nodeId> <name|->` | Set or clear a local contact name |
| `profile [name| -]` | Show, set or clear your public profile name |
| `connect <host> [port]` | Connect and remember the authenticated neighbor |
| `disconnect <nodeId>` | Disconnect and forget the local reconnect target |
| `routes` | Show known routes |
| `discover <nodeId>` | Start route discovery |
| `probe <nodeId> [rank]` | Check a route by its current rank (1 = primary) |
| `session <nodeId>` | Try a direct connection, select the best route and establish a secure session |
| `send <nodeId> <message>` | Save an encrypted outgoing message for delivery |
| `chats [limit] [offset]` | List conversations with unread counts |
| `history <nodeId> [limit] [offset]` | Show saved history and mark displayed messages as read |
| `read <nodeId>` | Mark all currently stored incoming messages in a conversation as read |
| `quit` | Stop Sencentra |

The network payload remains end-to-end encrypted. A separate local AES-256-GCM key, derived from the vault master key, encrypts message text before it is saved to SQLite. The local history key is different from the identity key and from E2E session keys. The `history <nodeId> [limit]` command displays saved conversation history after restart.

SQLite still contains peer IDs, message IDs, timestamps and delivery statuses as metadata. Existing messages saved before local-history encryption was introduced do not have a recoverable local plaintext copy.


## Resource limits

The default resource limits are centralized in `config/NetworkLimits.java`. They apply to admitted TCP connections (64 total, 16 per remote IP), serialized frames (1 MiB), packet paths (32 hops), request identifiers (64 characters), concurrent route discovery and probe requests (128 each), the seen-request cache and routing table (8192 each), pending E2E handshakes (128) and cached session keys (1024). New handshakes are rejected at capacity. E2E handshake state expires after 20 seconds; periodic maintenance and subsequent handshake operations remove expired state. The TCP read inactivity timeout is 10 seconds before authentication and 45 seconds afterward. The timeout is not a hard deadline for a slow sender that continually transmits bytes.

Only the latest eight announced addresses per peer are returned as connection candidates; new insertions prune older address records. New identities learned solely through peer announcements are declined once the stored peer count reaches 4096; already known peers can still update, and identities established through direct authentication or authenticated E2E handshakes can still be saved. Outgoing peer lists are capped at 4096 announcements.

The local outbox accepts at most 1000 pending outgoing messages and 64 MiB of locally encrypted pending message bodies. The check and insert are performed in one SQL statement. This limit excludes transport ciphertext, indexes and database overhead. Messages already stored are not discarded if a limit is reached. History retention and per-peer packet-rate limiting are separate concerns.

Route request flooding continues through other connected neighbors if one socket write fails. The application periodically prunes expired route requests and incomplete E2E handshakes. Bandwidth limits and frame read/write deadlines are implemented; a full hostile-network audit remains outstanding.

## Traffic rate limits and relay file policy

Inbound TCP admission uses token buckets: 16 attempts burst and 2 per second per remote IP, and 64 burst / 16 per second globally. Idle IP accounting entries expire after 120 seconds. Each connection allows 256 inbound frames burst / 128 per second and 8 MiB burst / 4 MiB per second, checked after the frame header and before allocating or decoding the body. Exceeding either frame budget closes the connection. These budgets count declared wire bytes, including the frame header.

Authenticated connections have independent control-packet budgets (burst / sustained per second): routing and probes 64 / 16, E2E handshake packets 32 / 8, peer announcements and peer lists 96 / 24. Global budgets are 512 / 256, 128 / 64 and 512 / 256 respectively. Over-budget control packets are dropped; 32 local control-limit violations within a ten-second accounting window close the connection. Buckets are scoped to a connection, not a persistent authenticated identity; reconnecting resets them. There is no permanent IP ban. Gossip updates are batched on a five-second schedule with a periodic full refresh every five minutes. Newly authenticated peers receive an initial snapshot. Synchronization is best-effort.

`relay-limit [MiB]` displays or stores the maximum total size of a file the user wishes to relay for others (default 100 MiB, zero disables file relaying). This persisted policy is enforced during file route discovery and probing. Live and offline file transfer are implemented. Relay admission and accounting check declared geometry, cumulative bytes, bounded transfer state and expiry. A route refusal must be scoped to the transfer and rejected node, not invalidate unrelated text routes; a replacement route must be checked before resuming acknowledged chunks. File size and transfer metadata needed by relays are not end-to-end secret; file contents remain encrypted. File-type restrictions alone are not a substitute for aggregate traffic quotas.


## Network statistics

The `stats` command displays in-memory counters since process startup: successfully written frames, fully received frames (including malformed JSON), their serialized bytes including the four-byte header, rejected frame headers, invalid decoded packets, dropped control packets, locally originated/forwarded/processed routed application packets (DATA, DELIVERY_ACK, E2E handshake packets), failed transit forwarding attempts, and successful/failed route probes. Originated and relayed application traffic also have separate outgoing byte counters, including framing. These are subsets of the total sent bytes. Counts exclude TCP/IP overhead and partial socket writes/reads. They are approximate concurrent snapshots, not billing or bandwidth guarantees.

`routes` shows RTT and successful/total probes for the exact path when measurements exist. RTT is measured with the local monotonic clock, smoothed with an EWMA (20% new observation). Failures count unsuccessful locally initiated probes, including timeouts and local send errors. The last 2048 measured paths are retained with LRU eviction. Probe ACKs are not end-to-end signed; results are indicative, not proof of delivery or honest relay behavior. Route ranking combines smoothed RTT, recent probe failures and hop count. Statistics are reset at restart and are not written to SQLite.

`NodeRuntime.getNetworkStatistics()` and `getRouteMetrics()` expose immutable snapshots for the future GUI. `connect <host>` uses TCP port 57725 when no port is specified.

## Alternative routes

The routing table retains up to four paths per destination (one primary and up to three backups), with a total limit of 8192 routes. Routes are ranked by estimated cost, then hop count and a deterministic path tie-breaker. When the per-destination limit is reached, preference is given to distinct first hops; additional paths through the same neighbor may fill remaining slots. A disconnected direct neighbor invalidates only paths using it as their first hop. Routes expire after 60 seconds.

Route requests are deduplicated by origin, request ID and path. Each receiving node admits at most eight distinct prefixes per request within the cache lifetime, with at most two per first hop. Already visited nodes are excluded from forwarding. The origin accepts up to eight distinct replies and collects them for up to 1.5 seconds after the first reply, bounded by the overall discovery deadline. These bounds deliberately trade completeness for lower traffic; the search is not guaranteed to find every possible path or disjoint routes. Route replies and probes are not end-to-end signed.

When preparing a conversation, the cached candidates including a direct path are probed concurrently; failed paths are removed individually and discovery runs again when no cached path verifies. Local probe admission failures do not remove a route. Newly discovered paths are also checked. On a disconnected first hop, the sender tries another cached path. DATA packets may also retry through another cached path after a socket write error, reusing the packet ID; handshake packets are not automatically duplicated after an ambiguous write. Failures deeper inside a route are recovered through subsequent probes and the existing outbox retry after a missing acknowledgement, not through an immediate signed route-error notification. A successful cached path does not automatically trigger discovery of more backup paths; use discover to search for alternatives. Route ranking accounts for RTT and recent probe failures but does not yet enforce relay file policy. `routes` shows PRIMARY and BACKUP ranks and `probe <nodeId> [rank]` allows a specific path to be checked. Ranks can change as routes expire or new ones arrive.

## Adaptive route ranking

`RouteQuality` scores the entire path, not just its destination. Lower cost is preferred. The score is 20 per hop plus a baseline RTT estimate of 150 ms for an unmeasured path. With measurements, the baseline is blended with the observed smoothed RTT plus 300 times the exponentially weighted probe failure rate and 100 times the consecutive failure count (capped at three). The measurement weight declines linearly from one to zero over five minutes since the last probe. RTT and failure rate use EWMA with 20% weight for the latest sample; the recent estimate is reset after five minutes without measurements. These constants are heuristic defaults, not measured physical link costs. Lifetime success/failure counters remain available separately. Ranking recalculates on lookup, with deterministic tie breaking. When candidates exceed the storage limit, different first hops are still preferred.

Probe completion records metrics before returning to the route selector and publishes a route-change notification. Both direct and indirect candidates are checked during conversation preparation; the successful paths are ranked again after probes complete. Outgoing routed packets use the same live ranking through RoutingTable. The selection is not pinned across concurrent table changes or the entire session, and replies retain their existing reverse-path behavior. A successful cached route does not force additional discovery; only known paths can be compared. Probe acknowledgements remain unsigned end-to-end, so the metric is an estimate, not proof of honest forwarding. The existing outbox handles missing delivery acknowledgements; there is no per-message throughput estimate or immediate remote-link error protocol yet.

The `routes` command now displays `cost=` in addition to hop count, RTT and probe counts. File-size policy filtering is available through the separate file-route search.

## File route constraints

Use `relay-limit [MiB]` to set the local transit file-size policy. The default is 100 MiB, and zero rejects file-route requests and probes at this node when it is a relay. Endpoints are exempt from their own transit limit. The limit takes effect immediately and survives restart.

`file-route <nodeId> <MiB> [excludedNodeId ...]` checks cached paths concurrently, including a direct connection if available, then performs constrained discovery if none pass. Requests and probes carry the declared complete file size (positive, at most 1 TiB) and up to 32 excluded node IDs. Intermediate nodes apply their current policy to requests, replies and probes; a refusal stops forwarding without disconnecting the neighbor. The origin checks that the reply/acknowledgment echoes the requested constraints. Paths that pass are ranked by existing route quality and up to four are returned. Constrained discovery results are request-local, not installed into the ordinary routing table. File probe outcomes do not update ordinary route metrics. The API `NodeRuntime.findFileRoutes(destinationId, fileBytes, excludedNodes)` supports the future transfer service in selecting a replacement path after a refusal. A rejection or unreachable path can cause a timeout; there is no explicit refusal packet yet.

This is route admission, not a transfer reservation or guaranteed capacity. Policies may change immediately after a check. Actual file packets, cumulative byte enforcement, scoped refusal notifications, resumable transfer and protection against dishonest metadata remain to be implemented with file transfers. The route protocol has new fields; update all participating nodes together. Relay metadata is visible and the route replies and probes are not end-to-end signed. A malicious relay can misrepresent acceptance. No file is sent by the diagnostic command.

## Local network discovery

LAN discovery is enabled by default and can be disabled persistently with `lan off`, or enabled again with `lan on`. Use `lan` to show the current service status and recent announcements. Discovery uses UDP multicast groups 239.255.77.25 (IPv4) and ff12::e17e:77:25 (IPv6), port 57725, with IP TTL 1. The socket joins eligible active IPv4 and IPv6 multicast interfaces on startup or re-enable. Every ten seconds it attempts to send a small binary SENCENTRA-LAN-V1 announcement containing the public identity key, timestamp and actual TCP listening port (including a custom --port). The beacon is signed with Ed25519; the receiving node derives the ID from the key and uses the observed datagram source IP address, not an advertised hostname. The source must belong to a locally attached subnet. IPv6 link-local addresses retain the receiving interface's zone when available; ambiguous unscoped sources are ignored. Beacon signatures do not authenticate the datagram source address, so every automatic TCP connection also verifies the expected identity through the existing authenticated handshake.

Announcements are held in memory (at most 256 endpoints and eight per node; freshness window 90 seconds). Incoming datagrams are limited to 512 bytes and rate-limited globally and per source. Only the lexicographically smaller node ID initiates automatic links; up to eight live links initiated by discovery are retained, with a 30-second per-endpoint retry interval and a single connection attempt at a time. Overall TCP resource limits still apply. Discovered addresses are available to ordinary connection attempts, but the LAN endpoints and automatic links are not themselves persisted as remembered neighbors. Authenticated peers still participate in ordinary peer exchange. `disconnect` suppresses automatic discovery-initiated reconnection locally for a currently discovered peer until discovery restarts; it does not block incoming or explicitly requested connections. Disabling discovery does not close existing authenticated connections.

This mechanism is opt-out: nearby devices can observe the stable public identity key and listening port while discovery runs. On untrusted networks, disable it using `lan off` (which persists across restart). No central service, IP range scan or port forwarding is required. Multicast filtering, Wi-Fi client isolation, firewall rules, unsupported multicast families and changes to interfaces after startup may prevent discovery. Restart discovery after changing network interfaces. Failure to bind the UDP socket does not stop the TCP node. The same UDP port may be shared by multiple local processes if the operating system supports multicast socket reuse. TCP ports must still be distinct on the same host.

## Dual-stack listening and address selection

By default, the TCP listener binds to the wildcard address, accepting IPv4 and IPv6 on all interfaces where supported by the JVM and OS. `--bind <local-IP>` restricts the TCP listener to a specific local address (for example `--bind 192.168.1.20` or `--bind 200:1234::5678`, illustrative addresses). Binding does not restrict outbound connections. With a specific bind address, LAN discovery joins only the corresponding interface and address family and sends announcements from that address. UDP discovery membership still depends on operating-system multicast support.

`--host <host>` remains an explicit advertised-address override, independent of binding. Without an override, Sencentra enumerates active non-loopback interfaces at announcement time and publishes up to eight distinct usable addresses, interleaving IPv6 and IPv4. Unscoped link-local addresses are not gossiped; scoped IPv6 link-local endpoints can be learned via LAN discovery. An explicit bind to a link-local address is not gossiped automatically. Private and overlay addresses are advertised too, so be aware of address disclosure. The peer list can include several independently signed endpoints for the same identity; the receiver deduplicates per node/host/port, not just per node. A stale endpoint signature that no longer matches the current profile is not forwarded. Address records still expire under the existing seven-day policy; no immediate signed withdrawal is implemented.

Known-peer connection attempts prefer IPv6 literals and interleave other endpoints for fallback within the connection budget. DNS lookup also tries IPv6 results first, with a bounded share of the TCP connect timeout per resolved address. Established healthy connections are not proactively replaced just because another IPv6 address becomes available. Manual commands accept raw IPv6 or bracketed IPv6 hosts with the port as a separate argument, e.g. `connect 200:1234::5678 57725`. The user must supply a local zone for link-local manual addresses if necessary (e.g. `fe80::1234%eth0`). No DNS or NAT traversal guarantee is provided.

Yggdrasil can be used as an ordinary IPv6 transport if installed and connected on both machines and their firewalls allow Sencentra's TCP port. LAN multicast is link-local, not global discovery across Yggdrasil. Bootstrap through a known IPv6 endpoint, then use the usual authenticated peer exchange. This feature does not install or configure Yggdrasil. Update all Sencentra peers together because multi-endpoint peer lists are incompatible with older builds that reject duplicate node IDs.

## Relay storage foundation

`storage-limit` shows local transit storage capacity. `storage-limit <totalMiB> <fileMiB>` changes the persisted total quota and the file subquota (files count toward both). Defaults are 256 MiB total and 128 MiB for files. Zero total disables new reservations, zero file quota disables new file reservations. These settings are independent of `relay-limit`, which controls live file routing. Reducing either quota never evicts accepted objects; it only reduces new admission capacity. The accounting covers ciphertext bytes, not SQLite page overhead or the entire physical database file. The disk check keeps a nominal 256 MiB free and subtracts unfilled reservations from usable disk space; external disk usage and database overhead can still cause write failures. SQLite may retain freed pages for reuse.

`RelayStorage.reserve` atomically checks quota, disk space, total reservation count (1024), per-owner count (64) and per-owner byte budget (one quarter of total quota) with BEGIN IMMEDIATE. Accepted reservations have a maximum retention of seven days from reservation, and an upload deadline of five minutes or the requested retention, whichever is shorter. The reserved bytes must include all ciphertext and authentication overhead stored in chunks. Chunks are limited to 256 KiB and 65536 indices per reservation. A transaction checks owner, deadline, duplicate index and byte count before inserting ciphertext; commit requires the exact reserved byte count and contiguous indices. Incomplete uploads may be cancelled by their owner and are removed after the upload deadline. Committed objects are not deleted to admit newer data. Expiration cleanup is periodic. There is no physical disk preallocation and no guarantee of durability against disk failure, deliberate removal, or node disappearance.

`storage-peer <nodeId>` queries a directly connected authenticated peer for current available ciphertext bytes, file bytes, reservation slots and maximum retention, taking the requesting identity's quota into account. The response is signed using Ed25519 and bound to the requester and request ID. It is an informational snapshot, not an actual reservation; capacity must be rechecked atomically at admission. Queries share the existing control-packet rate limit and time out after five seconds. New protocol packet types require updated peers.

Store-and-forward delivery uses local reservation/chunk/commit APIs and signed network operations. Directly connected peers can reserve, append, commit or cancel an opaque upload; directly connected recipients can list committed objects and fetch ciphertext chunks. Signed offline key distribution, automatic placement, authenticated receipts and sender-side retries are described below. The sender must retain its own copy until the intended recipient acknowledges receipt. A relay acceptance is not a delivery acknowledgement. Do not treat storage capacity as proof that a peer is honest or will remain online.

### Relay upload API

`NodeRuntime.relayUploads()` provides asynchronous `reserve`, `append`, `commit`, and `cancel` operations for directly connected peers. Requests and results are Ed25519-signed with both identities and a unique request ID; requests expire after 30 seconds and a bounded in-memory replay cache rejects duplicates while they are valid. Clocks must be sufficiently synchronized. Reservation IDs are generated by the client and checked against existing reservations. The relay uses the authenticated peer as owner, and the original atomic capacity checks still apply. The caller must pass already-encrypted chunks; this layer does not encrypt data or guarantee they are valid ciphertext. A successful commit acknowledges storage, not delivery. Timeouts are ambiguous; this initial API does not provide status reconciliation or transparent retries. Incomplete reservations expire automatically. Do not send sensitive plaintext through this API.

### Relay download API

`NodeRuntime.relayDownloads()` exposes `list(relayId, afterId)` and `fetch(relayId, reservationId, index)`. List returns up to 32 entries sorted by reservation ID; pass the last ID as the next cursor and periodically restart from null to find newly inserted objects. Fetch returns one ciphertext chunk, or an empty optional if it is unavailable. Requests and replies are signed and tied to the requesting identity and request ID. Only the authenticated intended recipient can list or read committed, unexpired objects. The existing per-peer and global control-packet limits apply. These operations are read-only and retryable; they never release quota or delete objects. End-to-end authentication, decryption, durable recipient import and delivery receipts still need to be implemented before automatic download can be enabled.

### Offline encryption foundation

`OfflineEncryptionService` uses Bouncy Castle's RFC 9180 HPKE base mode (X25519, HKDF-SHA256, AES-256-GCM), plus Ed25519 signatures on recipient public-key bundles and encrypted envelopes. The offline recipient key is deterministically derived from the unlocked vault master key using a separate purpose string. It survives restart and password changes; no new plaintext key file or dependency is required. The envelope binds sender, recipient, message ID, creation time, recipient key fingerprint and ciphertext to the sender's signature. Its maximum plaintext is 512 KiB. Replay-safe message import, recipient receipts and automatic relay integration are implemented (see the following sections). This initial static recipient key does not provide forward secrecy against later compromise of that key; key rotation and one-time prekeys are future work. Existing interactive E2E sessions are unchanged. Identity backups include the vault material needed to reproduce the offline key.

### Offline key discovery

The existing authenticated PEER_LIST exchange now carries independently Ed25519-signed offline public-key bundles. A node sends its own bundle first, then address announcements, then pages of up to 100 cached bundles. Keys are independent of address expiry and stored in SQLite with a foreign key to a known peer. Unknown identities are not created solely from a key bundle; a verified address announcement or authenticated connection must establish the peer first. The cache is bounded by MAX_GOSSIP_PEERS, and invalid bundles are not accepted. Existing cached keys are pinned: subsequent advertisements cannot replace them. Rotation, revocation and recovery after losing the original vault require a separate protocol and are not implemented. `NodeRuntime.findOfflineKey(nodeId)` reads and re-verifies the cached bundle for offline encryption. New keys trigger the existing gossip refresh. Older builds cannot necessarily parse the extended PEER_LIST payload; update all peers together. Automatic relay placement is described below.

### Offline relay placement

`NodeRuntime.offlineDelivery().place(message)` is a blocking worker-side API for a local QUEUED or SENT message. It decrypts local history in memory, builds a signed HPKE envelope for a cached recipient key, and queries up to eight connected neighbors (excluding the recipient). It ranks eligible candidates by available bytes and attempts at most three reservations. The relay atomically checks quota again. Reservations cover the serialized envelope, including cryptographic and JSON overhead, and are uploaded in chunks of at most 256 KiB. Default retention is at most 24 hours, further limited by the advertised maximum. No eligible relay or missing recipient key leaves the local queue intact.

SQLite tracks one placement per message before any reservation is requested. UPLOADING tracks an unfinished or uncertain reservation; COMMITTING tracks a potentially successful commit; STORED means a signed storage acknowledgement was received. Ambiguous operations suppress new placement until the applicable conservative expiry rather than duplicating objects after a lost response. Confirmed cancellation or reservation rejection permits another candidate. The original message and its delivery status remain unchanged. ChatService now invokes the placement service when live delivery fails; signed receipt handling is described below. Call this API on a background worker, never on a peer reader thread.

### Automatic offline text delivery

The existing outbox first attempts ordinary routed delivery and a live E2E session. If preparation or sending fails, it tries offline placement. The local QUEUED/SENT message remains intact. Active placements slow subsequent live retries to two minutes and prevent duplicate relay reservations before expiry. No signed storage response is treated as recipient delivery.

A separate inbox worker polls at most two connected neighbors per cycle, rotating through them, and downloads up to four previously unimported message objects per neighbor. Polls use paginated lists; the worker bounds message envelopes to 1 MiB and verifies canonical chunk sizes, reservation owner, intended recipient, sender signature and HPKE authentication before importing. Message history stores the plaintext only in its existing vault-encrypted form. Duplicate IDs from the same sender are compared with the saved plaintext; conflicting content is rejected, and successful duplicates do not create a second unread message or notification. A bounded SQLite import index avoids downloading the same relay reservation repeatedly across restarts. A crash between saving the message and recording the import results in safe re-import through duplicate detection.

Both endpoints must connect to the same storage relay, possibly at different times. Automatic signed receipt transmission, sender delivery status updates and relay deletion on recipient acknowledgement are implemented as described below. FILE objects are not automatically retrieved by this text inbox. The console displays existing message statuses rather than a separate relay status.

### Offline delivery receipts

After authenticated decryption and durable local history import, the recipient signs an Ed25519 receipt binding relay ID, reservation ID, message ID, sender and recipient identities. The authenticated recipient submits it to the relay. The relay verifies the signature and checks that the committed, unexpired MESSAGE reservation belongs to the stated sender and recipient. In one SQLite transaction it records the receipt and deletes the reservation, cascading to its chunks. A duplicate receipt is idempotent. No storage acknowledgement or ciphertext download alone releases quota. The sender polls signed receipt lists from connected relays, independently verifies the recipient signature and matches the original message identities before marking it DELIVERED, including messages never sent via live E2E. Receipt retrieval is read-only and retryable; receipts persist for seven days, independently of object retention. Both endpoints still need contact with the same relay, at possibly different times.

Receipt metadata is separately bounded to 8192 total entries and 256 per sender. Active reservations consume prospective receipt slots; once slots are exhausted new reservations are refused rather than evicting data. The ordinary ciphertext byte quota does not include receipt metadata or SQLite overhead. An expired receipt may be lost to a sender that stays offline too long; a later ordinary retry can recover delivery status. FILE receipts are separately authenticated and accepted only for matching committed file shards; both receipt kinds share the same bounded metadata budget. Existing imported objects can be acknowledged on a later poll without re-downloading. No forced eviction is used.

### Receipt reconciliation hardening

Before requesting a remote commit, the sender atomically records the reservation/message/relay association in a separate placement history. This association remains available until the conservative object expiry plus the seven-day receipt retention, even when a newer placement replaces the current one. A valid recipient signature alone is not sufficient to mark a queued message delivered: the receipt must match an actual local commit attempt. A failed receipt-list request does not prevent the inbox from attempting downloads from the same relay.

### Pre-GUI verification

Run the core suite with `python3 scripts/check_pre_gui.py --only core` on Linux with JDK 25, Maven and Python 3. It builds the actual project and runs dependency-free component assertions plus a three-process integration scenario using isolated temporary XDG data/config directories and loopback TCP ports. The scenario verifies key propagation, offline placement, persistence after relay restart, quota reduction without eviction, recipient import, delayed signed receipt while the recipient is offline, and a subsequent live message. No production data is used. The script fails on timeouts or failed assertions and prints process logs on failure. It is not a substitute for larger multi-hop, hostile-network, load, cross-platform and GUI tests. Select suites affected by the change; the full regression run (`--all`, also the default) is a separate verification step.

### Reply to a message

Use `history <nodeId>` to obtain message IDs and `reply <nodeId> <messageId> <text>` to reply to a locally available message in the same conversation. The application API accepts `ChatService.sendMessage(destinationId, text, replyToMessageId)`; the existing two-argument overload still sends ordinary text. Both incoming events and conversation history expose the nullable reply reference. The reference is encoded within the authenticated encrypted message content, not in clear packet metadata or a new database column. All message content uses a mandatory binary header; replies additionally carry a 16-byte UUID before UTF-8 text. Old clients cannot interpret reply content correctly; update all endpoints. Received replies may reference messages not yet locally available; the GUI must resolve references only within the current conversation and show an unavailable placeholder otherwise. The existing pre-GTK script now also checks live and offline reply delivery.

### Read receipts

Opening a history page or using `read <nodeId>` marks the displayed messages (or the whole conversation) locally read and atomically sets a persistent pending-receipt flag. A worker materializes each flag as a hidden, encrypted control message in the existing bounded outbox; queue failure rolls back the flag consumption. The control is delivered using the same signed live DATA or signed HPKE relay envelope as a text message. It carries a versioned 20-byte content record identifying the original message. Import records the control and changes the corresponding outgoing visible message to READ in one transaction, only when sender/recipient match and transmission has been attempted. READ implies delivery and cannot be downgraded by late delivery acknowledgements. Control messages receive normal delivery acknowledgements but do not create unread notifications, conversation previews, history rows or further read receipts. Hidden control rows remain in SQLite for duplicate detection. Update all endpoint clients together.

### Development format policy

Only the current schema and packet formats are supported. SQLite initialization creates the full schema in one transaction and records version 1 using PRAGMA user_version and identifies the Sencentra database with PRAGMA application_id (SNDB). Unversioned nonempty databases and mismatched versions are rejected without migration or deletion. For a development format change, stop Sencentra, move sencentra.db (and any journal/WAL sidecars) aside as a backup and restart. Keep the keys directory and vault if you want to retain the same identity. All nodes must run the same development version. No untagged UTF-8 message format or missing route requirements are accepted.

### Message editing

Use `edit <nodeId> <messageId> <text>` or `ChatService.editMessage(destinationId, messageId, text)` to edit your own message. A new numbered revision is stored locally in the same SQLite transaction as an encrypted, signed control message in the bounded outbox. The control depends on the original reaching DELIVERED or READ, so an offline recipient does not receive an edit before the original is durably imported. Multiple edits can arrive out of order; only a strictly higher revision updates the original's effective text. The original ID, reply reference, creation time, transmission payload and delivery status remain unchanged. Editing a message does not reset its read status; read receipts refer to the original message, not each revision. Edits use both existing delivery paths, are excluded from visible history and trigger conversation refreshes. The latest edit is encrypted at rest; the original encrypted content and control records remain for retry and deduplication. Deletion is described below.

The pre-GTK verification covers incompatible-database rejection without deletion, edit dependencies, foreign edits, duplicate and out-of-order revisions, plus live and offline edits of a reply.

### Message deletion

Use `delete <nodeId> <messageId> [local|both]` (default local) or `ChatService.deleteMessage(peerId, messageId, forEveryone)`. Local deletion removes the original and its edits from visible history, erases their stored payload fields and stops further retries. A minimal DELETED marker remains for duplicate detection; already transmitted copies may still reach the peer. Remote deletion is permitted only for your own messages. It atomically erases local content and queues an independent encrypted signed deletion control. It does not depend on original delivery, allowing revocation even before the original reaches the recipient. The recipient checks the author and conversation, applies deletion idempotently and remembers early deletions by (message ID, sender, recipient); a later original is recorded only as a hidden marker. Subsequent edits cannot restore deleted content. Unknown-target markers are capped at 4096 globally and 256 per sender without eviction. Remote deletion is eventual, not a guarantee of erasure on malicious or disconnected devices. Copies already at relays remain subject to normal authenticated receipt/expiry; deletion does not guarantee forensic erasure from SQLite pages, backups or peer devices.

### Typing indicator and focused verification

Use `typing <nodeId> <on|off>` and `typing-status <nodeId>` after establishing a live secure session. Typing signals are ephemeral encrypted TYPING packets with a separate AAD context. They use an existing route/session only, are not saved to SQLite or the outbox, and are not delivered offline. Refresh is rate-limited to once per two seconds while typing, and the receiving state expires within six seconds without refresh. Direct disconnect clears the state; a lost indirect route is handled by expiry. `ChatService.setTyping(peerId, active)` and `getTypingPeers()` are intended for the GUI; `AppEvent.TypingChanged` invalidates the snapshot. No database format change.

For this feature run `python3 scripts/check_pre_gui.py --only typing`. Use `--changed-from <tested-ref>` to select suites based on changed files, `--only core` for the established regression chain, and `--all` for the complete check before GUI development. Unknown/shared changes conservatively select both suites; documentation-only diffs skip compilation and checks. The core suite remains intact rather than deleting previously passed regressions.

### File encryption and manifest

File transfer uses FileManifest (canonical bounded metadata, current 1 GiB limit, SHA-256 of the entire file) and FileChunkCipher (independent 240 KiB chunks, AES-256-GCM, per-file random key and fresh nonce, manifest/index-bound AAD). The encrypted chunk fits the existing relay chunk limit. Key delivery, immutable encrypted storage, acceptance, live transfers, offline distribution and final hash verification are integrated. Run the independent component suite with `python3 scripts/check_pre_gui.py --only file-crypto`; no old network suites need rerunning for isolated changes to these classes.

### Local file spool

FileSpool now provides persistent encrypted chunk storage, separate vault-derived metadata sealing, an atomic logical quota and local progress snapshots. The agreed defaults are 25 MiB auto-accept threshold (saved contacts only), 2 GiB local quota and disabled expiry. Optional expiry applies only to completed, received, not-yet-exported files; successful export retains the encrypted copy until manual removal. New reservations are refused when capacity is exhausted; reducing the quota does not evict accepted files. Export requires an explicit new destination and verifies the entire file hash. Large-file chunks must not be placed at relays before acceptance. Run `python3 scripts/check_pre_gui.py --only file-spool` for the focused storage check.

### Source layout

Packages are grouped by responsibility: network transport/discovery/metrics/relay RPC, protocol payload domains, session/vault/offline security, domain-specific SQLite storage, message models and typing, offline application services, and file crypto/storage. Entry point, protocol formats and database schema are unchanged by this refactoring.

### File offers

`file-offer <nodeId> <path>` prepares an immutable encrypted local spool and queues an authenticated encrypted offer. `file-offers [offset]` lists transfers; `file-accept <transferId>` reserves recipient capacity before sending acceptance; `file-reject <transferId>` rejects. Offers and decisions use the existing live/offline message path and persist across restarts. Offers appear as attachment messages; internal decision controls remain hidden. Saved contacts can auto-accept files up to the configured threshold (25 MiB default), subject to local quota. Larger files and unknown senders require manual acceptance. Accepting an offer is not delivery of the file. Local targeted verification: `python3 scripts/check_pre_gui.py --only file-offers`.

### Live and offline file transfer

Accepted offers now start live encrypted chunk transfer automatically. Each 240 KiB chunk is durably acknowledged using a file-key-authenticated proof, and a separate final acknowledgement follows full-file hash verification. Use `file-progress <transferId>` and `file-save <transferId> <path>` to view confirmed bytes and export a received file. The temporary encrypted copy is retained. The transfer currently uses stop-and-wait with persisted progress, file-route probing and declared-size relay checks; bounded relay accounting validates chunk geometry, binds declared size per ingress transfer, and limits aggregate wire traffic and retries. Authenticated relay refusals now identify a rejected current attempt and shorten retry delay without changing confirmed progress. File routing keeps verified alternatives and temporarily excludes a relay after authenticated refusal or the exact path after a timeout; retries continue from durable confirmed progress. Both parties may pause/resume their own side of an accepted transfer using `file-pause <transferId>` and `file-resume <transferId>`, or cancel an unfinished transfer using `file-cancel <transferId>`. Controls are authenticated and queued for live/offline delivery; local state persists and cancellation is terminal. Rejected/cancelled unfinished spools are released without touching original or exported files. Pending offers expire after seven days; unfinished accepted transfers expire after 30 days without new confirmed progress. Terminal transfer rows are pruned after 30 days when their spool is gone; original encrypted offer messages remain for replay protection. Only active transfers count toward the 4096 limit. Accepted file transfers now automatically attempt offline placement when no usable live file route is found or an active attempt fails. The uploader uses signed capacity queries and exact durable reservations, placing contiguous groups of up to 16 encrypted chunks with a default 24-hour lease. Primary coverage precedes replication; up to two copies on distinct connected relays, capacity permitting. The recipient imports authenticated chunks in arbitrary order, verifies the full file hash and persists signed receipts before submitting them. Relays release storage atomically with receipt persistence; the sender merges selective progress and receives a separate authenticated final completion control through the existing reliable outbox. Route recovery stops new offline upload steps; committed objects remain until receipt or lease expiry. No forced eviction or guarantee of availability after all copies disappear. File transit and storage quotas are independent. The automatic four-process replication scenario passed the maintainer's focused test. The same suite also checks quota-split shards, selective receipt recovery and switching back to a live route; the maintainer confirmed the mixed recovery scenario passed. File offers now appear in conversation history and chat summaries with encrypted metadata, optional captions, reply targets and read receipts. Caption edits use the existing revisioned controls. Delivered local file copies can now be removed while retaining encrypted attachment history; the author can delete the entire attachment message for both endpoints. Original and exported files are untouched. Removing an active local copy now queues terminal cancellation; deleting an active message locally atomically queues cancellation and erases the local attachment while leaving the peer's cancelled history. Early authenticated cancellations are bounded and remembered until an offer arrives or the marker expires. Terminal attachment keys are retired after the original offer no longer needs retransmission. The maintainer confirmed delivered-copy removal, message deletion, active cancellation and terminal cleanup. Use `image-offer <nodeId> <original|compressed> <path>` to send an unchanged file or explicitly compress a static JPEG/PNG before encryption. Compression checks input (32 MiB, 16 megapixels, 16384 per axis), scales the longest edge to at most 2048 pixels, preserves alpha in PNG, encodes opaque images as JPEG quality 0.80, applies EXIF orientation and strips original metadata. No plaintext temporary file or automatic conversion; unsupported formats use original mode. Compression may not always reduce size. The maintainer confirmed the original/compressed image checks. The `file-images` suite now also covers offline image recovery, history after local key retirement, replies and remote deletion; the maintainer confirmed the additional scenario passed. Local focused tests: `python3 scripts/check_pre_gui.py --only file-offline file-live file-failover`. Pass multiple suite names after `--only` to run them with one Maven build.


### File progress and local operations

File progress is available through the immutable attachment view, including selective acknowledged bytes, pending/paused/verifying/delivered/terminal phases, separate local and remote pause, local copy availability and export status. `file-progress <transferId>` uses the same view as conversation history. The maintainer confirmed the view checks. The application facade `NodeRuntime.getFileOperations()` now exposes asynchronous local preparation, export, offer and lifecycle actions via a bounded queue and a separate bounded read lane. Local operation snapshots report hashing, encryption, verification and export bytes, or indeterminate compression/publishing; delivery progress remains independent. Use completion stages without blocking the GUI thread, and refresh on `FileOperationsChanged`. The maintainer confirmed the queue and interruption checks. Offline file receipt polling is independent of shard downloads, failed placement attempts have bounded per-transfer cooldowns, and durable partial imports report progress even if a later chunk fails. The maintainer confirmed the final offline hardening regression. File transfer is implemented; earlier focused results do not establish verification of the current format generation.

Change the master password using the interactive `password` command (current password, new password, confirmation). The same master key is re-encrypted with fresh salt and nonce; identity, history, offline keys and local file ciphertext remain unchanged. The vault is replaced atomically or the change fails. On the next launch use the new password. Existing backup copies retain their original password protection. The focused `vault` suite awaits verification.


## Backups and offline restoration

Sencentra can create a password-protected `.sencentrabackup` containing the same identity and master key, selected contacts, directory, settings, profile, encrypted history and optionally completed local file attachments. Active transfers are not resumed from a backup; pending outgoing messages are restored as expired. Relay data and automatic backup configuration are excluded. Metadata-only replay markers remain even when history is excluded.

In the running console:

```text
backup-key /path/to/private-recovery.key
backup-auto-key /path/to/private-recovery.key
backup-categories contacts,settings,profile,directory,history
backup /path/to/manual.sencentrabackup
backup-auto 24 5 /path/to/existing-backup-directory
backup-status
backup-auto off
```

The independent recovery key is optional. Its file contains 32 secret bytes and is never printed. Store it separately from archives, do not share it. `backup-auto-key -` stops adding recovery envelopes to new archives; old copies are unaffected. The configured key applies to manual and automatic backups. Use `backup-categories default` for standard categories, `none` for identity and replay markers only, or include `attachments` together with `history`. Backups never overwrite a file and require a hard-link capable destination filesystem outside the live/retained profile. Automatic backups run only while Sencentra is open; interval 6, 12, 24 or 168 hours, retention 1–30 versions. Automatic rotation affects owned automatic filenames only.

Stop the original instance before restoring. Restore with the password used when the archive was created:

```bash
mvn exec:java -Dexec.args="--restore /path/to/manual.sencentrabackup"
```

For recovery using the separate key file and a new password:

```bash
mvn exec:java -Dexec.args="--restore /path/to/manual.sencentrabackup --recovery-key /path/to/private-recovery.key"
```

Add `--replace` only if deliberately replacing an existing profile. The previous profile is retained as a sibling directory and must be moved aside before another replacement. Restoration validates the archive, identity, database, history and stored files before publishing, then exits without starting networking. Run Sencentra normally afterwards. Do not run clones with the same identity on separate machines. No password is passed as a command argument. Backups cannot recover data without the applicable password or recovery key, or prevent replay of events occurring after the snapshot.


## Search local history

`history-search <nodeId|*> <query>` searches one conversation or all local conversations, case-insensitively, including current edited text, file captions and filenames. `history-search-next` continues the bounded scan even when a page has no matches. Search never marks messages read, excludes deleted and internal records, and decrypts only in memory without a plaintext index. Each call scans at most 128 eligible history rows and returns at most 50 matches. Both global and single-conversation search try a bounded chronological SQL candidate query before falling back to the full query when the candidate batch is insufficient. This limits returned candidates, not all database work; sparse or exhausted searches can still be expensive. Results can change as the live history changes. File contents are not searched.


## Export a conversation

`history-export <nodeId> <txt|json> <path>` exports one conversation in chronological order, including full current text, message IDs, replies, edits and attachment names/metadata (not file bytes). Type `EXPORT` when prompted: the output is **not encrypted** and can be read by anyone with file access. It never includes keys, deleted content, hidden controls or other conversations, and does not mark messages read. Use an existing destination directory and a new filename ending in `.txt` or `.json` on a hard-link capable filesystem. A temporary plaintext file may remain after a crash. Backups remain encrypted and are separate from export.


## Notification preferences

`notifications` shows settings. `notifications all|messages|files|previews|sound on|off` sets an individual preference (for example `notifications previews on`). `mute <nodeId>` and `unmute <nodeId>` control alerts for an individual chat. Preferences survive restart. Message and incoming file alerts are enabled by default; sensitive previews and sound are disabled. The portable core emits separate notification requests without changing unread or delivery state. The GTK frontend includes Linux, Windows and macOS notification adapters and active-window tracking (see Desktop notifications and GTK structure). Actual platform behavior still requires native testing; the console does not display system notifications.


## Expanded profile (live exchange)

`profile-description <text|->` sets or clears the local description. `profile-visibility local|contacts|public` controls expanded fields (description, status, avatar); default `contacts` means contacts saved by the owner, not the requester. The existing public name stays public. `profile-fetch <nodeId>` requests the profile from its owner over an authenticated encrypted route, and validates a signature bound to the request. Expanded data is never gossiped or stored by relays. The remote cache holds up to 256 detailed profiles in memory and persists up to 256 encrypted profile records in the local database under a separate vault-derived key. Cached data can survive restart and may be stale until refreshed. A denied fresh response clears the cached profile; blocking also withdraws cached access locally. Previously acquired copies on another device cannot be revoked. Requests are rate-limited; descriptions are limited to 500 code points, statuses to 80, and avatars to 512 pixels per edge and 384 KiB. Received avatars must be validated raster images; SVG is accepted only through the local import pipeline. Update all nodes and relays together.


## Profile editing and contact picker

`profile-status <text|->`, `profile-avatar <path|->`, `profile-details` and `profile-cached <nodeId>` edit or inspect profiles. Use `search [query]` or `search-page <offset> [query]` to browse locally discovered nodes, then `add-selected <row> [nickname]` to save a displayed node. Existing contacts and your own identity are excluded from discovered results. Manual `add <nodeId> [nickname]` remains available. DIRECT means directly connected, KNOWN does not guarantee current reachability. Directory pages may shift as discovery changes.


## Messaging privacy

`privacy` displays policy; `privacy incoming all|contacts`, `privacy read on|off`, `privacy typing on|off` change it. `block <nodeId>`, `unblock <nodeId>`, `blocked` control new incoming messages, edits, file offers and typing; blocked peers cannot obtain expanded profiles. Existing transfer obligations and old history remain; this is not a network/relay ban. Private reading still clears local unread counts; queued read receipts are retired when disabled, but already transmitted or placed receipts cannot be recalled. A rejected offline message may be offered again later if policy changes.


## Conversation management

`pin <nodeId>` / `unpin <nodeId>` prioritize a conversation; `archive <nodeId>` / `unarchive <nodeId>` hide or restore it in the main list. `archived [limit] [offset]` lists archived conversations. New visible messages unarchive the conversation. Archive is local and does not suppress notifications or search. `history-clear <nodeId>` requires typing `CLEAR`, cancels active transfers and removes local history and internal file copies. Export copies you want to keep before clearing. It preserves deduplication markers and necessary cancellation/deletion controls, not message content. It does not erase the other participant's history, previously exported files or backups. An unseen delayed message may still arrive. File cancellation can partially succeed before a failure; retry if necessary.


## Retry and forwarding

`retry <peerId> <messageId>` manually retries an expired outgoing text. An unchanged message retains its ID; an edited expired message is sent as a new independent message. `forward <peerId> <messageId> <destinationId>` forwards the latest text with a forwarded marker, not the original author's identity or reply ID. `file-forward <peerId> <transferId> <destinationId>` copies a complete internal attachment with new encryption and ID; `file-retry <peerId> <transferId>` creates a new offer for an expired outgoing file if a complete local copy still exists. If terminal cleanup removed it, offer the original or exported file manually. Update peers for the extended content format.


## Text transit and intermediary selection

`text-relay off|on`, `relay-scope all|contacts`, `traffic-limit <KiB/s>` (0 = no extra limit, 128..65536) govern forwarded non-file-chunk packets. Own endpoint communication is unaffected. DATA contains encrypted text and file controls, so text transit restrictions can also affect file setup. The rate budget is aggregate with a burst allowance; excess frames are dropped and existing delivery retries apply. New offline MESSAGE reservations honor text admission; already accepted storage remains. `relay-avoid <nodeId>` / `relay-allow <nodeId>` / `relay-avoided` manage up to 16 excluded intermediaries for routes and new offline placements. Direct endpoint communication and previous storage obligations remain; separate from chat blocking. Update nodes for text route exclusions.


## Local storage management

`storage` reports physical database/profile usage, logical encrypted history and file/relay usage, free disk and owned automatic backups at the configured location. Do not sum logical DB payload categories with the database size. `storage-local-limit [MiB]` changes the existing local quota without eviction; `storage-retention [days]` enables optional cleanup of old unexported local copies (0 disables). `storage-clean exported|all <minimumAgeDays>` requires CLEAR-style confirmation `CLEAN`, removes only delivered complete internal copies and preserves history; `all` may permanently remove unexported bytes. `storage-optimize` requires `OPTIMIZE`, uses SQLite VACUUM with active-transfer and free-space checks; use while idle. Existing relay obligations remain. Manual backups/exports are not tracked or removed. Local and relay reservation admission now accounts for the shared disk.


## Core hardening and verification

Use `python3 scripts/check_pre_gui.py --only core-hardening` for hostile frame, bounded-queue and cryptographic negative checks, or `python3 scripts/check_pre_gui.py --all` for the entire regression suite (Java 25 and Maven required). CI workflows are disabled on the development branch; use focused local checks. Run the entire regression suite only as a deliberate separate step. Frame parsing rejects duplicate JSON fields, trailing tokens and null frames. Chat mutations and direct connection tasks use bounded workers, and event consumers must reconcile with persisted state after refresh. Shutdown cancels pending work and closes network connections before waiting for workers. In-flight distributed operations may still finish; blocking callbacks and OS/DNS/SQLite operations are not universally interruptible.

This is a development build, not an independently audited security product. Static offline HPKE recipient keys do not provide forward secrecy against recipient-key compromise; transport and routing metadata are not fully encrypted, NAT traversal is not implemented, and logical deletion is not guaranteed secure physical erasure. See [verification status and remaining release checks](docs/validation.md) for tested scope, known recovery behavior and unresolved risks.


### Two local GTK nodes (Linux)

Compile once and start the following in two terminals from the project directory. Keep both windows open. These paths are separate from the primary profile and persist across launches.

```bash
XDG_DATA_HOME="$HOME/.local/share/sencentra-test-a" mvn compile exec:exec@gtk -Dsencentra.gtk.args="--port 57725 --bind 127.0.0.1 --host 127.0.0.1"
```

```bash
XDG_DATA_HOME="$HOME/.local/share/sencentra-test-b" mvn exec:exec@gtk -Dsencentra.gtk.args="--port 57726 --bind 127.0.0.1 --host 127.0.0.1"
```

Copy B's Node ID from its sidebar. In A, choose Add contact, enter B's ID, host 127.0.0.1, peer port 57726 and save. In B, add A using A's ID and peer port 57725. Select the contact and send a message. The manually specified address is the recipient's endpoint, not the local listening port. LAN multicast discovery is not required for this test. If the primary profile already occupies either port, stop it or choose distinct free ports.


### GTK attachments

Select a contact and click **Send file** to choose an original file, or **Compress image** to choose a PNG/JPEG for the existing bounded compression pipeline. The composer text becomes the optional caption and the selected reply is preserved. File selection is local only. Accept/reject, pause/resume, cancel, save verified incoming files, remove local copies and retry expired outgoing files are available when the core attachment state allows them. Local preparation progress is separate from network delivery; the latter reaches 100% only on verified delivery. Native file dialogs require GTK 4.10 or later. Image thumbnails and inline previews are not yet implemented. Existing destination files remain subject to the core's export restrictions.


File transfer pause is independent on each participant: resuming releases only your own pause; GTK shows which side is paused. A verified delivery receipt for the sender's current RESUME clears an outstanding chunk retry delay, without overriding the recipient's pause or a newer revision. Local file preparation includes hashing, encrypted SQLite storage, and a complete verification pass; the encryption phase is not a pure cipher benchmark.


File preparation now commits up to 16 newly encrypted outgoing chunks per transaction, with a bounded in-memory ciphertext batch and complete authenticated SHA-256 verification before publication. Incoming chunk admission/durability is unchanged. The live sender polls every 25 ms during activity and 250 ms when idle; it still waits for authenticated acknowledgement of each chunk. History updates reuse unchanged message widgets and preserve the scroll position, following the bottom only when already near it. `FileSpoolCheck` prints a preparation throughput sample (not a performance assertion).


Live sender is now woken immediately after authenticated durable chunk ACKs (one coalesced wake task, periodic fallback remains). Incoming chunk and ACK paths read authenticated manifest metadata without scanning the chunk list. GTK keeps attachment controls/progress widgets in place and coalesces file-driven refreshes at 200 ms. The transport still uses stop-and-wait, not a multiple-block flight window; disk commit latency and round trips remain limiting factors.


Direct live file routes now send bounded aligned windows of up to four chunks, retaining individual authenticated ACKs and durable out-of-order confirmations. Relay routes retain one-chunk attempts and signed relay refusal handling. TCP_NODELAY applies to accepted and outgoing sockets. GTK shows transferred bytes only once per attachment. Actual speed remains dependent on database commits, transport and hardware.


GTK uses non-overlay scrollbars for chat, contacts and composer. Unauthenticated connection byte budget stays at 4 MiB/s; authenticated connections have a bounded 24 MiB/s wire budget. Direct live file sending is paced per recipient at 16 MiB/s estimated wire bytes and 64 frames/s, with bounded bursts; relay limits remain unchanged. Direct receiver coalesces up to four adjacent chunks in one atomic SQLite transaction and returns individually authenticated ACKs only after commit. This does not change the packet format or schema. Actual throughput depends on disk and CPU; the wire budget is not a speed measurement.


### GTK profiles, contacts, forwarding and history search

**My profile** opens display name, status, description, details visibility and avatar import/removal. **Contact / chat** shows the selected node, cached shared profile and explicit refresh; edit nickname/address, resolve, remove contact, block/unblock, pin/archive and confirm local history clearing. **Forward** selects a saved contact and creates a newly encrypted copy using the existing core API. **Search history** searches all conversations; **Search chat** limits search to the selected conversation, with bounded older-page scanning and jump to the page containing a result. **Preview** opens a verified available static JPEG/PNG (up to 32 MiB, existing dimension limits, 768px output) from memory without a plaintext temporary file or exported marker. Preview is on demand, not inline thumbnails. Modal panels use existing worker/core queues; no schema or wire changes. History windows and search queries have received targeted performance improvements; actual GTK scrolling, rendering and end-to-end search/jump performance still need native measurements.


GTK automatically prepares the active conversation and requests available shared profile details in the background (bounded attempts, at most once per minute per selected peer, no requests for blocked peers). Opening contact details refreshes the remote profile without locking the form; saving an address starts resolution. Read receipts are generated through the existing privacy-aware core only for incoming unread messages observed in the active viewport on two consecutive 500 ms ticks (at least 60% of the smaller of the message and viewport height). Inactive windows, modal panels and unloaded history are excluded. Notification focus is set only when the latest page is active and near the bottom. No manual mark-page-read or connect button required. Explicit destructive or sending actions still require user input.


Profile synchronization is periodic: the selected chat requests current shared details at most once per minute even while the main window is inactive. The runtime cycles through saved contacts, requesting at most one reachable contact per 10-second tick (one outstanding background request, blocked contacts skipped). Profile visibility and the existing signed encrypted exchange are unchanged; offline contacts are retried when reachable. Open contact panels reflect the cache automatically. The main sidebar uses a draggable GTK Paned divider, initially at 260 pixels, with compact ellipsized rows; its actual minimum depends on the theme and controls.


### GTK settings

The main sidebar no longer displays the Node ID. Find the full selectable ID under **My profile**. **Settings** opens separate Network, Privacy, Relay and offline storage, Local storage, Notifications and Security pages. Network startup port/bind/advertised host are persisted in the profile database and take effect on restart. Explicit `--port`, `--bind` and `--host` override the corresponding saved values for that launch. If a saved address or port prevents startup, use `mvn compile exec:exec@gtk -Dsencentra.gtk.args="--network-defaults"` (and optionally an explicit free port), then reset or edit the saved settings. LAN discovery applies immediately. Privacy, blocked nodes, relay text/file policy, excluded intermediaries, offline relay quotas, auto-acceptance, local quota/retention, storage report and maintenance, notification preferences/mutes and vault password changes use existing core services. Destructive cleanup and enabling/changing automatic retention require confirmation. Native notification adapters and backup/restore are implemented as described below; platform-specific verification and remaining visual polish are open.


### GTK backups and restore

Open **Settings → Backups** to create a manual encrypted `.sencentrabackup` archive, choose included data, generate a separate recovery key file, or configure scheduled backups (6/12/24/168 hours, 1–30 versions). History is required for completed attachments. Automatic backup status is refreshed while the page is open; automatic backups run only while Sencentra is running. Recovery keys are optional and should be stored separately. Existing destinations are not overwritten. To restore, close Sencentra, reopen and choose **Restore from backup** before unlocking. Select archive and either its original password or its recovery key plus a new password. Replacement requires explicit confirmation, retains the previous profile and does not merge histories. The graphical restore reuses the already-held profile lock, with no running node or unlocked vault, then returns to the unlock screen. Move an already-retained previous profile aside before replacing again. Never run two copies of the same identity simultaneously. The CLI restore remains available.


### Desktop notifications and GTK structure

The GUI consumes privacy-filtered notification events using a bounded dedicated worker. Linux uses native libnotify (`libnotify.so.4`, install `libnotify` on Fedora or `libnotify4` on Debian/Ubuntu); Windows uses the JDK system tray notification facility; macOS uses the system Notification Center via `/usr/bin/osascript` with escaped script sent over stdin, not command-line message text. Native desktop session, OS permission and notification settings are required. Windows tray notifications are not packaged WinRT toasts; sound and presentation ultimately depend on OS settings. No notification click-to-open behavior yet. The code now separates `gui/chat`, `gui/dialogs`, `gui/settings`, `gui/startup`, `gui/widgets`, and `gui/notifications`. Chat history, attachment widgets and background conversation activity are separate classes. Shared dialog widgets wrap long text, reserve scrollbar space and allow horizontal scrolling if necessary. Recovery key explanation is visible in backup settings.

Desktop notification sender visibility is independent of message previews. **Settings → Notifications → Show sender name and avatar** controls the sender label on all desktop backends and cached, validated profile avatar on Linux (libnotify/GdkPixbuf, memory only). Unknown or unnamed peers receive a generic label; no network lookup delays notification display. New default preferences show sender but hide message text; the current version-1 preferences store sender visibility independently of previews; obsolete preference encodings are rejected with notifications disabled. Windows tray balloons and macOS AppleScript notifications do not support individual sender pictures via these adapters. OS notification presentation and sound remain platform-dependent.

Notification titles now contain only the sender (or a generic event title); the desktop supplies the app name. Linux notifications and profile dialogs use a shared in-memory 128px circular avatar renderer, with stable color/initial or `?` when the photo is absent or invalid. The underlying stored avatar is unchanged. Sound is generated locally as a short chime and played independently of notification hints: Linux tries `paplay` (Fedora `pulseaudio-utils`, PipeWire PulseAudio compatibility) then Java Sound then `canberra-gtk-play`; macOS/Windows use Java Sound with platform fallbacks. No sound process receives message data. Linux requests suppression of notification-server sound to prevent double playback. OS-controlled notification sounds, mixer availability, volume and quiet modes still vary. Windows/macOS avatars remain unsupported in the current system notification adapters.

When sending a new text in the GTK chat, earlier received messages from that peer are marked read in the same database transaction as successful outgoing enqueue. Failed sends, edits, forwarding and retrying do not clear unread; arrivals after the transaction remain unread. Read receipt policy remains enforced. The bottom global status/progress area is removed; active local file operations appear only in the corresponding chat history and actual transfer progress remains in attachment cards. Error and reply/edit confirmation areas are visible only when relevant.


### GTK layout redesign (23.10.1)

Settings now use a two-column window with permanent category navigation and grouped native GTK controls. The seven settings pages are independent classes under `gui/settings/pages`, and share `SettingsForm` for section frames, rows, switches, fields, actions and node-list management. Existing save/confirmation semantics remain, including explicit saves for grouped preferences and restart-required network settings. Successful new text/file sends return to the newest chat page and force scrolling to the bottom; incoming updates follow the bottom only when already there, otherwise attempt to retain the first visible message anchor. Editing does not force a jump. The native layout and scrolling still require interactive desktop verification.
