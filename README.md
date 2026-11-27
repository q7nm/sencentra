# SPARK P2P

SPARK is a peer-to-peer messaging project with authenticated nodes, route discovery and end-to-end encryption.

The current development version is controlled through an interactive console. Console colors are enabled automatically in terminals that advertise color support. Set `NO_COLOR=1` to disable them or `FORCE_COLOR=1` to force them.

## Requirements

- Java 25
- Maven 3.9 or newer

## Build

```bash
mvn clean package
```

## Run

```bash
mvn exec:java
```

By default, SPARK listens on TCP port 5000.

To choose another port and the address announced to other peers:

```bash
mvn exec:java -Dexec.args="--port 5001 --host 192.168.1.10"
```

The host value is the address other nodes should use to connect to this node. It is not the address used to bind the server socket.

On the first launch, SPARK creates a local vault protected by a master password. The vault contains a random master key encrypted with Argon2id-derived key material and AES-256-GCM. The same password unlocks the node's private identity key and local conversation history. The password itself is never stored.

This development build supports only the current identity format and does not import identity files from older builds. If an old identity file exists without a vault, remove the SPARK data directory and restart to create a new identity.

## Testing two nodes on one computer

Each node must have its own identity and database. Open two terminals in the project directory.

Terminal A:

```bash
XDG_DATA_HOME=/tmp/spark-node-a XDG_CONFIG_HOME=/tmp/spark-config-a mvn exec:java -Dexec.args="--port 5000 --host 127.0.0.1"
```

Terminal B:

```bash
XDG_DATA_HOME=/tmp/spark-node-b XDG_CONFIG_HOME=/tmp/spark-config-b mvn exec:java -Dexec.args="--port 5001 --host 127.0.0.1"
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

Send a message:

```text
send <nodeId-of-B> Hello from SPARK!
```

The receiver displays the decrypted message. The sender receives a signed delivery acknowledgement and changes the stored message status to `DELIVERED`.

## Project structure

- `app` — application startup and high-level chat workflow
- `cli` — interactive console and terminal colors
- `config` — platform-specific application paths
- `identity` — node identity and protected key storage
- `messaging` — message encryption, signatures and delivery
- `network` — TCP connections
- `peer` — known peers and peer exchange
- `protocol` — packets, payloads, framing and packet dispatch
- `routing` — route discovery, route probing and packet forwarding
- `security` — authentication, key agreement, secure sessions and the local password vault
- `storage` — SQLite database and repositories

`ChatService` is the interface intended for both the console and the future GTK user interface. It prepares the route and secure session before sending a message. The console does not implement that workflow itself.

## Console commands

| Command | Description |
| --- | --- |
| `help` | Show available commands |
| `status` | Show node status |
| `peers` | Show known peers |
| `connect <host> <port>` | Connect to another node |
| `disconnect <nodeId>` | Disconnect from a peer |
| `routes` | Show known routes |
| `discover <nodeId>` | Start route discovery |
| `probe <nodeId>` | Check an existing route |
| `session <nodeId>` | Find or verify a route and establish a secure session |
| `send <nodeId> <message>` | Prepare the route/session and send an encrypted message |
| `history <nodeId> [limit]` | Show locally saved conversation history |
| `quit` | Stop SPARK |

The network payload remains end-to-end encrypted. A separate local AES-256-GCM key, derived from the vault master key, encrypts message text before it is saved to SQLite. The local history key is different from the identity key and from E2E session keys. The `history <nodeId> [limit]` command displays saved conversation history after restart.

SQLite still contains peer IDs, message IDs, timestamps and delivery statuses as metadata. Existing messages saved before local-history encryption was introduced do not have a recoverable local plaintext copy.

## Checks

The vault check verifies password unlock, independent derived keys, identity encryption, encrypted history, wrong-password rejection and password changes:

```bash
mvn -q test-compile exec:java -Dexec.mainClass=io.github.q7nm.spark.VaultManagerCheck -Dexec.classpathScope=test
```

The routed integration check creates four local nodes and verifies automatic route discovery, end-to-end session establishment, encrypted delivery, signed delivery acknowledgement and relay isolation:

```bash
mvn -q test-compile exec:java -Dexec.mainClass=io.github.q7nm.spark.RoutedHandshakeCheck -Dexec.classpathScope=test
```

## Data location

SPARK stores its database, encrypted identity and password vault in the user's application data directory.

- Linux: `~/.local/share/spark` by default
- Windows: `%LOCALAPPDATA%/SPARK`
- macOS: `~/Library/Application Support/SPARK`

On Linux, `XDG_DATA_HOME` can override the default data directory.
