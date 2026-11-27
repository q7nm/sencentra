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

On the first launch, SPARK creates an identity protected by a password. On later launches, the same password is required to load it.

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
| `session <nodeId>` | Establish an end-to-end encrypted session |
| `send <nodeId> <message>` | Send a signed and encrypted message |
| `quit` | Stop SPARK |

Messages are stored in SQLite as encrypted payloads. The console displays received plaintext when it is delivered, but this version does not persist plaintext chat history.

## Data location

SPARK stores its database and encrypted identity in the user's application data directory.

- Linux: `~/.local/share/spark` by default
- Windows: `%LOCALAPPDATA%/SPARK`
- macOS: `~/Library/Application Support/SPARK`

On Linux, `XDG_DATA_HOME` can override the default data directory.
