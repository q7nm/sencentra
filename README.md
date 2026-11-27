# SPARK P2P

SPARK is a peer-to-peer messaging project with authenticated nodes, route discovery and end-to-end encryption.

The current development version is controlled through an interactive console.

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
| `quit` | Stop SPARK |

Message sending and persistent delivery are not connected to the console yet.

## Data location

SPARK stores its database and encrypted identity in the user's application data directory.

- Linux: `~/.local/share/spark` by default
- Windows: `%LOCALAPPDATA%/SPARK`
- macOS: `~/Library/Application Support/SPARK`

On Linux, `XDG_DATA_HOME` can override the default data directory.
