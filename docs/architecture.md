# Architecture

Sencentra is a Java 25 peer-to-peer messaging prototype. The console and GTK desktop frontend use the same application core. There is no central account server. Authenticated peers can forward packets or provide optional store-and-forward storage; connectivity and delivery depend on available paths.

| Layer | Implementation |
| --- | --- |
| Entry points | SencentraApplication; DistributionLauncher for the executable JAR |
| Application | NodeRuntime composes services and owns their lifecycle. PeerConnections selects endpoints, coordinates connection attempts and restores saved neighbors. ChatService and ContactService expose operations. AppEventBus carries typed events |
| Console | ConsoleApplication handles input, routing and asynchronous output. ChatCommands, FileCommands, NetworkCommands, ProfileCommands, StorageCommands and BackupCommands implement the command handlers |
| Desktop | GTK 4 and Libadwaita via Java-GI; GuiWorkers isolates background operations from GTK widgets |
| Transport | Netty TCP connections, framing, admission, deadlines and bounded queues; separate UDP LAN discovery |
| Protocol and routes | The protocol packages hold packet models, payloads and the frame codec. PacketDispatcher lives in network.dispatch and coordinates authenticated peer exchange, route discovery, probing and forwarding |
| Messaging | Encrypted local outbox, live sessions, message/receipt validation, offline delivery and history |
| Files | Authenticated manifests, encrypted chunks, SQLite spool, direct and relay transfer, pause/resume and durable progress. Services depend on FileMessages contracts for file-specific messaging operations |
| Storage | SQLite JDBC, vault-protected content, directory, messages, file/relay records, placement history and settings |
| Backup | Encrypted snapshots and explicit profile restoration; no automatic merge |

Backup export writes and flushes a temporary archive in the destination directory, then publishes it with a hard link. Choose a destination filesystem that supports hard links. If publication fails, the export reports the error and cleans up the temporary archive.

The reviewed Maven dependency families are Netty 4.2.21.Final, Java-GI GTK/Adw 1.0.0-RC3, Batik 1.20, Jackson Databind 3.3.0, Bouncy Castle 1.87 and SQLite JDBC 3.54.1.0. The POM is authoritative for versions. Transitive versions follow upstream POMs/BOMs; the Netty BOM aligns its modules. The executable JAR preserves original dependency JARs, including signed provider and native SQLite resources. Native GTK versions depend on the actual operating system or distribution bundle.

## GTK desktop boundaries

Startup creates the main window, which routes menu actions and owns the chat session view. Dialogs own native presentation and closing. Settings supplies pages and form behavior. Shared styling and workers are leaves of the package graph. See the [GTK package map](gtk-dependencies.md). For wider windows the chat uses its original resizable pane. At 720sp or narrower, the same sidebar and conversation widgets move into an Adw.NavigationSplitView with one visible page and native back navigation. The chat window keeps the selection and drafts while the existing history logic handles viewport changes. See the [mobile GUI audit and verification](mobile-gui.md).

The main window stores its last normal size and maximized state in the existing profile settings at clean shutdown. Settings uses a native navigation view for secondary pages and keeps the adaptive split for its categories. The GTK main context schedules background writes and renders their outcomes. Independent switches restore their last confirmed value after a failed write.

The existing storage maintenance lane runs bounded SQLite planner-statistics optimization after 15 minutes and then every six hours. It skips active transfers, insufficient free space and database contention. The GUI's explicit Compact database action uses the existing checkpoint and VACUUM flow guarded by the same maintenance lock.

## Message flow

1. A local send encrypts and persists a message with a stable UUID before attempting the network.
2. ChatService prepares a verified route and an end-to-end session. Netty carries framed packets; relays forward toward the destination according to routing and admission policy.
3. The recipient validates identity, signature and ciphertext, imports the message durably and sends an authenticated acknowledgement. Duplicate imports do not display a second message.
4. When live delivery is unavailable, an eligible relay can retain a signed HPKE-encrypted envelope. The sender retains its own copy; relay storage is not recipient delivery. Authenticated receipts reconcile actual prior placement attempts.
5. The outbox retries missing acknowledgements and can refresh a stale session. A receiver with no session may return a rate-limited Ed25519-signed SESSION_MISSING on the reverse route, bound to the DATA ciphertext hash and message ID. A matching outstanding attempt can be expedited atomically; the usual 30-second retry and authenticated key exchange remain. The outbox admits up to 32 active recipients and preserves order within each recipient. Route and session preparation release the send workers while waiting. Sending and offline placement use separate eight-worker pools.

Node identities use Ed25519; live key agreement uses X25519 and direction-specific session keys with AES-GCM protection. Offline HPKE uses a persistent recipient key derived from the unlocked vault, not one-time recipient keys. Payload encryption is not full-channel encryption.

## Persistence and history

MessageStorage delegates to SQL repositories. MessageRows contains shared result types. The package-private MessageSql helper uses its caller’s connection so message and file-offer operations keep their existing transaction boundaries.

The profile directory is lowercase `sencentra` under the platform data directory. SQLite schema version 1 and application ID SNDB (0x534E4442) identify the current format. The runtime initializes WAL, foreign keys, synchronous FULL and a 5000 ms busy timeout. Old incompatible formats are rejected rather than silently migrated; retain the old profile and matching build separately. Vault keys, identity and encrypted local content are distinct from public routing/identity and database metadata.

History is decrypted in memory when read. Search scans at most 128 eligible rows per call, returns at most 50 matches, and uses a bounded recent candidate query with an ordinary SQL fallback for sparse or exhausted ranges. There is no plaintext search index. The GTK history window loads up to 100 messages with 50-message navigation steps and stable anchor IDs; the sidebar still aggregates conversation history and native performance requires measurement. Remote profile details use bounded encrypted persistent caching; profile visibility is not retrospective revocation.

File transfer progress is durable; direct and relay routes use bounded four-chunk windows, with individual relayed chunk attempts. A relay that cannot forward a valid FILE_CHUNK or FILE_FINISH may send a rate-limited Ed25519-signed FILE_REJECT (UNREACHABLE), bound to the outstanding attempt and original path. This can expedite a retry but does not confirm delivery. Transient path exclusions remain distinct from policy/capacity/rate exclusions: prefer a verified alternative, otherwise freshly probe a transiently excluded path before sending. The acknowledgement timeout remains the fallback. Receipt verification, reservation quotas and explicit file export are separate from transport acknowledgement. Quotas do not preallocate disk or cover all physical database overhead.

## Development

Use Java 25 and Maven 3.9 or newer. The [README](../README.md) contains command and user instructions; [packaging](../packaging/README.md) describes EXE, DMG and JAR construction. Select relevant local tests with Maven and JUnit tags. Use `mvn test` for component and unit tests, and `mvn verify` for loopback integration as well. CI is disabled on the development branch. Preserve explicit Java imports, Red Hat Java/Eclipse JDT formatting and zero diagnostics without suppressions.

Read the [verification status](validation.md) before treating an implementation as validated.
