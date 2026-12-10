"""CLI process support for the opt-in networking benchmark."""

import os
import pathlib
import re
import socket
import sqlite3
import subprocess
import sys
import time

ROOT = pathlib.Path(__file__).resolve().parents[1]
PASSWORD = "sencentra-audit-test-password"
TIMEOUT = 180
MAIN = "io.github.q7nm.sencentra.SencentraApplication"
JAVA = ("java", "--enable-native-access=ALL-UNNAMED", "--illegal-native-access=deny")


def wait(description, predicate, timeout=TIMEOUT):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            value = predicate()
            if value:
                return value
        except sqlite3.OperationalError:
            pass
        time.sleep(0.5)
    raise AssertionError("Timed out: " + description)


def ports(count):
    sockets = []
    try:
        for _ in range(count):
            sock = socket.socket()
            sock.bind(("127.0.0.1", 0))
            sockets.append(sock)
        return [sock.getsockname()[1] for sock in sockets]
    finally:
        for sock in sockets:
            sock.close()


class Node:
    def __init__(self, directory, name, port, classpath, advertised_host="127.0.0.1"):
        self.directory = directory / name
        self.directory.mkdir()
        self.name = name
        self.port = port
        self.classpath = classpath
        self.advertised_host = advertised_host
        profile = (self.directory / "Library" / "Application Support"
                   if sys.platform == "darwin" else self.directory / "data")
        self.db = profile / "sencentra" / "sencentra.db"
        self.log = self.directory / "console.log"
        self.process = None
        self.node_id = None
        self.password = PASSWORD

    def rows(self, sql, *args):
        if not self.db.exists():
            return []
        with sqlite3.connect(self.db, timeout=2) as db:
            return db.execute(sql, args).fetchall()

    def scalar(self, sql, *args):
        rows = self.rows(sql, *args)
        return rows[0][0] if rows else None

    def start(self):
        existing = self.db.exists()
        env = dict(os.environ, XDG_DATA_HOME=str(self.directory / "data"),
                   XDG_CONFIG_HOME=str(self.directory / "config"),
                   LOCALAPPDATA=str(self.directory / "data"), APPDATA=str(self.directory / "config"))
        with self.log.open("w", encoding="utf-8") as log:
            self.process = subprocess.Popen(
                [*JAVA, "-Duser.home=" + str(self.directory.resolve()), "-cp", self.classpath, MAIN, "--bind", "127.0.0.1",
                 "--host", self.advertised_host, "--port", str(self.port)],
                cwd=ROOT, env=env, stdin=subprocess.PIPE, stdout=log,
                stderr=subprocess.STDOUT, text=True, encoding="utf-8")
        self.command(self.password)
        if not existing:
            self.command(self.password)

        def ready():
            self.assert_running()
            output = re.sub(r"\x1b\[[0-9;]*m", "", self.log.read_text(encoding="utf-8"))
            match = re.search(r"Node ID: ([0-9a-f]{64})", output)
            return match.group(1) if match else None

        node_id = wait(self.name + " startup", ready)
        if self.node_id is not None and node_id != self.node_id:
            raise AssertionError("Identity changed after restart")
        self.node_id = node_id
        self.command("lan off")
        wait(self.name + " LAN disabled", lambda: self.scalar(
            "SELECT setting_value FROM settings WHERE setting_key='lan_discovery_enabled'") == "false")

    def assert_running(self):
        if self.process is None or self.process.poll() is not None:
            raise AssertionError(self.name + " exited: " + self.log.read_text(encoding="utf-8"))

    def command(self, value):
        self.assert_running()
        self.process.stdin.write(value + "\n")
        self.process.stdin.flush()

    def stop(self):
        if self.process is None:
            return
        process = self.process
        try:
            if process.poll() is None:
                self.command("quit")
                process.wait(timeout=15)
            if process.returncode != 0:
                raise AssertionError(self.name + " stopped with status " + str(process.returncode))
        finally:
            if process.poll() is None:
                process.kill()
                process.wait()
            process.stdin.close()
            self.process = None
