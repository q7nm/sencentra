<p align="center">
  <img src="data/icons/hicolor/scalable/apps/io.github.q7nm.sencentra.svg" alt="Sencentra" width="112" />
</p>

<h1 align="center">Sencentra</h1>

<p align="center">
  <a href="#overview">Overview</a> ·
  <a href="#core-capabilities">Core capabilities</a> ·
  <a href="#architecture">Architecture</a> ·
  <a href="#build">Build</a>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/license-GPL--3.0--only-blue?style=flat-square" alt="GPL-3.0-only license" />
</p>

---

## Overview

Sencentra is a prototype of a secure peer-to-peer messaging system with adaptive route discovery, relay nodes, and end-to-end encryption.

## Core capabilities

| Area | Description |
|:--|:--|
| **Messaging** | Exchange end-to-end encrypted messages between peers. |
| **File transfers** | Send files and photos, with pause and resume support. |
| **Direct connections** | Connect peers directly whenever a suitable network path is available. |
| **Relay nodes** | Route traffic through other peers and temporarily store encrypted messages for offline recipients, subject to available capacity and retention. |

## Architecture

Sencentra uses a peer-to-peer network rather than a central account server. Peers discover and probe routes, then forward traffic across multiple hops when a direct connection is unavailable. The GTK 4 / Libadwaita desktop interface and command-line client share the same application core.

## Build

See the [build and packaging guide](packaging/README.md).

## License

Sencentra is available under the [GNU General Public License v3.0](LICENSE) (GPL-3.0-only).
