import sys
import argparse
import os
import pathlib
import re
import random
import socket
import sqlite3
import struct
import subprocess
import tempfile
import time
import zlib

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
        self.db = self.directory / "data" / "sencentra" / "sencentra.db"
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
                   XDG_CONFIG_HOME=str(self.directory / "config"))
        with self.log.open("w", encoding="utf-8") as log:
            self.process = subprocess.Popen(
                [*JAVA, "-cp", self.classpath, MAIN, "--bind", "127.0.0.1",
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


def message_status(node, message_id):
    return node.scalar("SELECT status FROM messages WHERE message_id=?", message_id)


def run_vault_password(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-vault-password-audit-") as path:
        root=pathlib.Path(path)
        a,b=[Node(root,name,port,classpath) for name,port in zip(("sender","recipient"),ports(2))]
        nodes=[a,b]
        new_password="sencentra-audit-new-password"

        def output(node):
            return node.log.read_text(encoding="utf-8")

        def change(node,current,new,confirmation):
            node.command("password")
            node.command(current)
            node.command(new)
            node.command(confirmation)

        try:
            a.start()
            b.start()
            a.command("connect 127.0.0.1 "+str(b.port))
            wait("password test peer key",lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            text="password-history-"+os.urandom(5).hex()
            a.command("send "+b.node_id+" "+text)
            message=wait("password test history queued",lambda: a.scalar(
                "SELECT message_id FROM messages WHERE control=0"))
            wait("password test history received",lambda: message_status(b,message)=="RECEIVED")
            vault=a.directory/"data"/"sencentra"/"keys"/"vault.bin"
            identity=vault.with_name("identity.bin")
            before=vault.read_bytes()
            identity_before=identity.read_bytes()
            change(a,PASSWORD,new_password,"different-test-password")
            wait("password confirmation mismatch",lambda: "Passwords do not match" in output(a))
            assert vault.read_bytes()==before
            change(a,"wrong-test-password",new_password,new_password)
            wait("wrong current password rejected",lambda: "Master password change refused" in output(a))
            assert vault.read_bytes()==before
            a.command("history "+b.node_id)
            wait("history readable after refused change",lambda: text in output(a))
            change(a,PASSWORD,new_password,new_password)
            wait("password change succeeded",lambda: "Master password changed." in output(a))
            assert vault.read_bytes()!=before and identity.read_bytes()==identity_before
            a.password=new_password
            a.stop()
            env=dict(os.environ,XDG_DATA_HOME=str(a.directory/"data"),XDG_CONFIG_HOME=str(a.directory/"config"))
            rejected=subprocess.run([*JAVA,"-cp",classpath,MAIN,"--bind","127.0.0.1",
                                     "--host",a.advertised_host,"--port",str(a.port)],
                                    cwd=ROOT,env=env,input=PASSWORD+"\n",text=True,
                                    stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=30)
            assert rejected.returncode!=0 and "Incorrect password or damaged vault" in rejected.stdout
            a.start()
            a.command("history "+b.node_id)
            wait("history readable after new password restart",lambda: text in output(a))
            assert identity.read_bytes()==identity_before
            fresh="password-followup-"+os.urandom(5).hex()
            a.command("send "+b.node_id+" "+fresh)
            follow=wait("new message queued after password change",lambda: a.scalar(
                "SELECT message_id FROM messages WHERE control=0 AND message_id<>?",message))
            wait("new message received",lambda: message_status(b,follow)=="RECEIVED")
            for node in nodes:
                assert PASSWORD not in output(node) and new_password not in output(node)
            print("Sencentra interactive master password change and restart checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- "+node.name+" ---\n"+output(node))
            raise
        finally:
            for node in nodes:
                node.stop()



def run_backup_cli(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-backup-cli-audit-") as path:
        root=pathlib.Path(path)
        a,b=[Node(root,name,port,classpath) for name,port in zip(("sender","recipient"),ports(2))]
        archive=root/"manual backup.sencentrabackup"
        key=root/"private recovery.key"
        recovered_password="sencentra-backup-recovered-password"

        def output(node):
            return node.log.read_text(encoding="utf-8")

        def restore(node,args,secret):
            env=dict(os.environ,XDG_DATA_HOME=str(node.directory/"data"),
                     XDG_CONFIG_HOME=str(node.directory/"config"))
            return subprocess.run([*JAVA,"-cp",classpath,MAIN,*args],cwd=ROOT,env=env,input=secret,
                                  text=True,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,timeout=60)

        try:
            a.start()
            b.start()
            a.command("connect 127.0.0.1 "+str(b.port))
            wait("backup recipient key",lambda:a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            a.command("add "+b.node_id+" backup-contact")
            wait("backup saved contact",lambda:a.scalar(
                "SELECT COUNT(*) FROM contacts WHERE node_id=?",b.node_id)==1)
            message="backup-history-"+os.urandom(8).hex()
            a.command("send "+b.node_id+" "+message)
            mid=wait("backup message queued",lambda:a.scalar("SELECT message_id FROM messages WHERE control=0"))
            wait("backup message delivered",lambda:message_status(a,mid)=="DELIVERED")
            a.command("backup-key "+str(key))
            wait("recovery key created",lambda:"Recovery key file created." in output(a))
            assert key.stat().st_size==32
            if os.name=="posix":
                assert key.stat().st_mode & 0o077==0
            before=key.read_bytes()
            a.command("backup-key "+str(key))
            wait("key overwrite rejected",lambda:"Error:" in output(a))
            assert key.read_bytes()==before
            a.command("backup-auto-key "+str(key))
            wait("recovery configured",lambda:"Backup recovery key configured." in output(a))
            a.command("backup-categories contacts,settings,profile,directory,history")
            wait("categories configured",lambda:"Backup categories configured." in output(a))
            a.command("backup "+str(archive))
            wait("manual archive published",lambda:"Backup created:" in output(a))
            assert archive.exists()
            a.command("backup-status")
            wait("backup status",lambda:"Recovery key: CONFIGURED" in output(a))
            locked=restore(a,["--restore",str(archive),"--replace"],PASSWORD+"\n")
            assert locked.returncode!=0 and "already in use" in locked.stdout,locked.stdout
            a.stop()
            no_replace=restore(a,["--restore",str(archive)],PASSWORD+"\n")
            assert no_replace.returncode!=0,no_replace.stdout
            failed=restore(a,["--restore",str(archive),"--replace"],"wrong-password\n")
            assert failed.returncode!=0,failed.stdout
            assert a.scalar("SELECT COUNT(*) FROM messages WHERE message_id=?",mid)==1
            ok=restore(a,["--restore",str(archive),"--replace","--recovery-key",str(key)],
                       recovered_password+"\n"+recovered_password+"\n")
            assert ok.returncode==0 and "Profile restored. Node ID: "+a.node_id in ok.stdout,ok.stdout
            assert "Sencentra is running." not in ok.stdout
            assert a.db.parent.with_name(".sencentra.restore-previous").is_dir()
            assert a.scalar("SELECT COUNT(*) FROM settings WHERE setting_key LIKE 'backup_%'")==0
            a.password=recovered_password
            a.start()
            a.command("history "+b.node_id)
            wait("restored message readable",lambda:message in output(a))
            assert a.scalar("SELECT COUNT(*) FROM contacts WHERE node_id=?",b.node_id)==1
            fresh="backup-followup-"+os.urandom(8).hex()
            a.command("send "+b.node_id+" "+fresh)
            wait("restored identity can send",lambda:fresh in output(b))
            for node in (a,b):
                assert PASSWORD not in output(node) and recovered_password not in output(node)
            print("Sencentra manual backup, offline CLI restore and restored messaging checks passed")
        except Exception:
            for node in (a,b):
                if node.log.exists():
                    print("\n--- "+node.name+" ---\n"+output(node))
            raise
        finally:
            a.stop()
            b.stop()


def run_network(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-network-audit-") as path:
        root = pathlib.Path(path)
        a, r, b = [Node(root, name, port, classpath)
                   for name, port in zip(("sender", "relay", "recipient"), ports(3))]
        nodes = [a, r, b]
        try:
            for node in nodes:
                node.start()
            a.command("connect 127.0.0.1 " + str(r.port))
            b.command("connect 127.0.0.1 " + str(r.port))
            wait("sender learns recipient offline key", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            wait("recipient learns sender offline key", lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", a.node_id) == 1)

            b.stop()
            text = "offline-audit-" + os.urandom(8).hex()
            a.command("send " + b.node_id + " " + text)
            message_id = wait("outgoing message persisted", lambda: a.scalar(
                "SELECT message_id FROM messages WHERE destination_id=?", b.node_id))
            reservation_id = wait("relay committed message", lambda: r.scalar(
                "SELECT reservation_id FROM relay_reservations WHERE owner_id=? AND destination_id=? "
                "AND committed=1 AND kind='MESSAGE'", a.node_id, b.node_id))
            wait("sender received storage confirmation", lambda: a.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", message_id) == "STORED")
            assert message_status(a, message_id) != "DELIVERED"
            a.stop()
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation_id) == 1
            r.command("storage-limit 0 0")
            wait("zero storage quota", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'") == "0:0")
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation_id) == 1
            r.stop()
            r.start()
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation_id) == 1

            b.start()
            wait("offline recipient imported message", lambda: message_status(b, message_id) == "RECEIVED")
            wait("relay receipt persisted", lambda: r.scalar(
                "SELECT COUNT(*) FROM relay_receipts WHERE reservation_id=? AND message_id=?",
                reservation_id, message_id) == 1)
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?", reservation_id) == 0
            assert r.scalar("SELECT COUNT(*) FROM relay_chunks WHERE reservation_id=?", reservation_id) == 0
            assert b.scalar("SELECT COUNT(*) FROM messages WHERE message_id=?", message_id) == 1
            for payload in b.rows("SELECT local_payload,encrypted_payload FROM messages WHERE message_id=?", message_id)[0]:
                assert text.encode() not in payload
            b.command("history " + a.node_id)
            wait("recipient can decrypt local history", lambda: text in b.log.read_text(encoding="utf-8"))
            wait("original message marked locally read", lambda: b.scalar(
                "SELECT unread FROM messages WHERE message_id=?", message_id) == 0)
            b.stop()

            a.start()
            wait("sender receives delayed receipt while recipient offline",
                 lambda: message_status(a, message_id) == "DELIVERED")
            assert a.scalar("SELECT COUNT(*) FROM messages WHERE message_id=?", message_id) == 1

            b.start()
            direct_text = "live-audit-" + os.urandom(8).hex()
            a.command("send " + b.node_id + " " + direct_text)
            direct_id = wait("second outgoing message", lambda: a.scalar(
                "SELECT message_id FROM messages WHERE control=0 AND destination_id=? AND message_id<>?", b.node_id, message_id))
            wait("live message received", lambda: message_status(b, direct_id) == "RECEIVED")
            wait("live message acknowledged", lambda: message_status(a, direct_id) == "DELIVERED")
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations") == 0
            live_reply = "live-reply-" + os.urandom(8).hex()
            b.command("reply " + a.node_id + " " + direct_id + " " + live_reply)
            live_reply_id = wait("reply queued", lambda: b.scalar(
                "SELECT message_id FROM messages WHERE control=0 AND source_id=? AND destination_id=?", b.node_id, a.node_id))
            wait("live reply received", lambda: message_status(a, live_reply_id) == "RECEIVED")
            wait("live reply acknowledged", lambda: message_status(b, live_reply_id) == "DELIVERED")
            a.command("history " + b.node_id)
            wait("live reply reference visible", lambda: live_reply in a.log.read_text(encoding="utf-8")
                 and "Reply to: " + direct_id in a.log.read_text(encoding="utf-8"))

            wait("live read receipt", lambda: message_status(b, live_reply_id) == "READ")
            assert a.scalar("SELECT unread FROM messages WHERE message_id=?", live_reply_id) == 0
            wait("original read receipt after reconnect", lambda: message_status(a, message_id) == "READ")
            r.command("storage-limit 16 0")
            wait("relay storage enabled", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'") == "16777216:0")
            a.stop()
            offline_reply = "offline-reply-" + os.urandom(8).hex()
            b.command("reply " + a.node_id + " " + message_id + " " + offline_reply)
            offline_reply_id = wait("offline reply queued", lambda: b.scalar(
                "SELECT message_id FROM messages WHERE control=0 AND source_id=? AND destination_id=? AND message_id<>?",
                b.node_id, a.node_id, live_reply_id))
            wait("offline reply placed", lambda: b.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", offline_reply_id) == "STORED")
            b.stop()
            a.start()
            wait("offline reply received", lambda: message_status(a, offline_reply_id) == "RECEIVED")
            a.command("history " + b.node_id)
            wait("offline reply reference visible", lambda: offline_reply in a.log.read_text(encoding="utf-8")
                 and "Reply to: " + message_id in a.log.read_text(encoding="utf-8"))
            wait("offline reply locally read", lambda: a.scalar(
                "SELECT unread FROM messages WHERE message_id=?", offline_reply_id) == 0)
            read_control = wait("offline read control placed", lambda: a.scalar(
                "SELECT m.message_id FROM messages m JOIN offline_placements p ON p.message_id=m.message_id "
                "WHERE m.control=1 AND m.destination_id=? AND p.state='STORED'", b.node_id))
            assert a.scalar("SELECT COUNT(*) FROM messages WHERE message_id=? AND control=1 AND unread=0",
                            read_control) == 1
            a.stop()
            b.start()
            wait("offline read receipt while reader is disconnected",
                 lambda: message_status(b, offline_reply_id) == "READ")
            assert b.scalar("SELECT COUNT(*) FROM messages WHERE message_id=? AND control=1 AND unread=0",
                            read_control) == 1
            assert b.scalar("SELECT COUNT(*) FROM messages WHERE message_id=? AND control=0",
                            offline_reply_id) == 1
            print("Sencentra three-node offline and live checks passed")
            print("Sencentra live and offline reply checks passed")
            print("Sencentra live and offline read receipt checks passed")

            a.start()
            live_edit = "live-edit-" + os.urandom(8).hex()
            b.command("edit " + a.node_id + " " + offline_reply_id + " " + live_edit)
            wait("local edit version 1", lambda: b.scalar(
                "SELECT revision FROM message_edits WHERE message_id=?", offline_reply_id) == 1)
            live_edit_id = wait("live edit queued", lambda: b.scalar(
                "SELECT message_id FROM messages WHERE depends_on=?", offline_reply_id))
            wait("remote edit version 1", lambda: a.scalar(
                "SELECT revision FROM message_edits WHERE message_id=?", offline_reply_id) == 1)
            wait("live edit delivered", lambda: message_status(b, live_edit_id) == "DELIVERED")
            a.command("history " + b.node_id)
            wait("live edit text and marker", lambda: live_edit in a.log.read_text(encoding="utf-8")
                 and "(edited v1)" in a.log.read_text(encoding="utf-8")
                 and "Reply to: " + message_id in a.log.read_text(encoding="utf-8"))

            a.stop()
            offline_edit = "offline-edit-" + os.urandom(8).hex()
            b.command("edit " + a.node_id + " " + offline_reply_id + " " + offline_edit)
            wait("local edit version 2", lambda: b.scalar(
                "SELECT revision FROM message_edits WHERE message_id=?", offline_reply_id) == 2)
            offline_edit_id = wait("offline edit queued", lambda: b.scalar(
                "SELECT message_id FROM messages WHERE depends_on=? AND message_id<>?",
                offline_reply_id, live_edit_id))
            wait("offline edit placed", lambda: b.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", offline_edit_id) == "STORED")
            b.stop()
            a.start()
            wait("offline edit applied while author disconnected", lambda: a.scalar(
                "SELECT revision FROM message_edits WHERE message_id=?", offline_reply_id) == 2)
            a.command("history " + b.node_id)
            wait("offline edit text and marker", lambda: offline_edit in a.log.read_text(encoding="utf-8")
                 and "(edited v2)" in a.log.read_text(encoding="utf-8")
                 and "Reply to: " + message_id in a.log.read_text(encoding="utf-8"))
            assert a.scalar("SELECT COUNT(*) FROM messages WHERE message_id=? AND control=0",
                            offline_reply_id) == 1
            assert a.scalar("SELECT unread FROM messages WHERE message_id=?", offline_reply_id) == 0
            b.start()
            wait("offline edit acknowledged", lambda: message_status(b, offline_edit_id) == "DELIVERED")
            assert message_status(b, offline_reply_id) == "READ"
            print("Sencentra live and offline edit checks passed")

            b.command("delete " + a.node_id + " " + direct_id + " local")
            wait("local deletion", lambda: message_status(b, direct_id) == "DELETED")
            assert message_status(a, direct_id) in ("DELIVERED", "READ")
            assert b.scalar("SELECT local_payload IS NULL AND length(encrypted_payload)=0 "
                            "FROM messages WHERE message_id=?", direct_id) == 1

            b.command("delete " + a.node_id + " " + offline_reply_id + " both")
            wait("author deleted edited reply", lambda: message_status(b, offline_reply_id) == "DELETED")
            wait("live remote deletion", lambda: message_status(a, offline_reply_id) == "DELETED")
            for node in (a, b):
                assert node.scalar("SELECT COUNT(*) FROM message_edits WHERE message_id=?",
                                   offline_reply_id) == 0
                assert node.scalar("SELECT local_payload IS NULL AND length(encrypted_payload)=0 "
                                   "FROM messages WHERE message_id=?", offline_reply_id) == 1
                assert node.scalar("SELECT COUNT(*) FROM messages WHERE depends_on=? "
                                   "AND status<>'DELETED'", offline_reply_id) == 0

            a.stop()
            before = {row[0] for row in b.rows(
                "SELECT message_id FROM messages WHERE control=1 AND source_id=? AND destination_id=?",
                b.node_id, a.node_id)}
            b.command("delete " + a.node_id + " " + live_reply_id + " both")
            wait("offline deletion applied locally", lambda: message_status(b, live_reply_id) == "DELETED")
            delete_id = wait("deletion control queued", lambda: next(iter(
                {row[0] for row in b.rows(
                    "SELECT message_id FROM messages WHERE control=1 AND source_id=? AND destination_id=?",
                    b.node_id, a.node_id)} - before), None))
            wait("offline deletion placed", lambda: b.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", delete_id) == "STORED")
            b.stop()
            a.start()
            wait("offline deletion applied while author disconnected",
                 lambda: message_status(a, live_reply_id) == "DELETED")
            assert a.scalar("SELECT local_payload IS NULL AND length(encrypted_payload)=0 "
                            "FROM messages WHERE message_id=?", live_reply_id) == 1
            b.start()
            wait("offline deletion acknowledged", lambda: message_status(b, delete_id) == "DELIVERED")
            print("Sencentra local, live and offline deletion checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:", error)



def run_profile_network(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-profile-network-") as path:
        root=pathlib.Path(path)
        a,r,b=[Node(root,name,port,classpath) for name,port in zip(("owner","relay","requester"),ports(3))]
        nodes=[a,r,b]
        secret="profile-private-"+os.urandom(8).hex()
        def output(node):
            return node.log.read_text(encoding="utf-8")
        def command_result(node,command,prefix):
            count=output(node).count(prefix)
            node.command(command)
            return wait(command,lambda: (
                output(node).rsplit(prefix,1)[-1].splitlines()[0].strip()
                if output(node).count(prefix)>count and "\n" in output(node).rsplit(prefix,1)[-1]
                else None),40)
        try:
            for node in nodes: node.start()
            a.command("connect 127.0.0.1 "+str(r.port))
            b.command("connect 127.0.0.1 "+str(r.port))
            wait("profile owner known",lambda:b.scalar("SELECT COUNT(*) FROM peers WHERE node_id=?",a.node_id)==1)
            a.command("profile-description "+secret)
            wait("description persisted",lambda:"Profile description updated." in output(a))
            assert command_result(b,"profile-fetch "+a.node_id,"Peer profile: ")=="unavailable"
            assert secret not in output(b)
            a.command("add "+b.node_id+" authorized")
            wait("owner saved contact",lambda:a.scalar("SELECT COUNT(*) FROM contacts WHERE node_id=?",b.node_id)==1)
            def chunk(kind,data):
                return struct.pack(">I",len(data))+kind+data+struct.pack(">I",zlib.crc32(kind+data))
            avatar=root/"avatar.png"
            random_bytes=random.Random(817).randbytes(512*512*3)
            pixels=b"".join(b"\x00"+random_bytes[i:i+512*3] for i in range(0,len(random_bytes),512*3))
            avatar.write_bytes(b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",512,512,8,2,0,0,0))
                               +chunk(b"IDAT",zlib.compress(pixels))+chunk(b"IEND",b""))
            imported=command_result(a,"profile-avatar "+str(avatar),"Profile avatar updated: ")
            avatar_bytes=int(imported.split()[0])
            assert 128*1024<avatar_bytes<=384*1024, imported
            time.sleep(5.2)
            assert command_result(b,"profile-fetch "+a.node_id,"Peer profile: ")=="available"
            wait("authenticated profile text",lambda:secret in output(b))
            wait("large profile avatar via relay",lambda:f"  Avatar: {avatar_bytes} bytes" in output(b))
            assert command_result(b,"profile-cached "+a.node_id,"Cached profile: ")=="available"
            assert command_result(a,"profile-visibility local","Profile visibility: ")=="LOCAL"
            time.sleep(5.2)
            assert command_result(b,"profile-fetch "+a.node_id,"Peer profile: ")=="unavailable"
            assert command_result(b,"profile-cached "+a.node_id,"Cached profile: ")=="unavailable"
            assert command_result(a,"profile-visibility public","Profile visibility: ")=="PUBLIC"
            assert command_result(r,"profile-fetch "+a.node_id,"Peer profile: ")=="available"
            wait("public profile text",lambda:secret in output(r))
            for node in nodes:
                assert node.scalar("SELECT COUNT(*) FROM messages")==0
                assert node.scalar("SELECT COUNT(*) FROM relay_reservations")==0
                assert node.scalar("SELECT COUNT(*) FROM settings WHERE setting_value LIKE ?","%"+secret+"%")==0
            assert b.scalar("SELECT COUNT(*) FROM settings WHERE setting_key='profile_details_v1'")==0
            assert r.scalar("SELECT COUNT(*) FROM settings WHERE setting_key='profile_details_v1'")==0
            print("Sencentra authenticated live profile exchange and visibility checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists(): print("\n--- "+node.name+" ---\n"+output(node))
            raise
        finally:
            for node in nodes:
                node.stop()


def run_typing(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-typing-audit-") as path:
        root = pathlib.Path(path)
        a, r, b = [Node(root, name, port, classpath)
                   for name, port in zip(("sender", "relay", "recipient"), ports(3))]
        nodes = [a, r, b]

        def output(node):
            return node.log.read_text(encoding="utf-8")

        def command_result(node, command, prefix):
            count = output(node).count(prefix)
            node.command(command)
            return wait(command, lambda: (
                output(node).rsplit(prefix, 1)[-1].splitlines()[0].strip()
                if output(node).count(prefix) > count and
                "\n" in output(node).rsplit(prefix, 1)[-1] else None), 10)

        def typing_status(node, peer):
            return command_result(node, "typing-status " + peer.node_id, "Typing: " + peer.node_id + " ")

        def typing_signal(node, peer, flag):
            return command_result(node, "typing " + peer.node_id + " " + flag, "Typing signal sent: ")

        try:
            for node in nodes:
                node.start()
            a.command("connect 127.0.0.1 " + str(r.port))
            b.command("connect 127.0.0.1 " + str(r.port))
            wait("typing peer known", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            assert typing_signal(a, b, "on") == "false"
            a.command("session " + b.node_id)
            wait("typing session established", lambda: "Route ready. Secure session established." in output(a))
            assert typing_signal(a, b, "on") == "true"
            wait("typing start received", lambda: typing_status(b, a) == "true", 5)
            assert typing_signal(a, b, "off") == "true"
            wait("typing stop received", lambda: typing_status(b, a) == "false", 5)
            time.sleep(0.7)
            assert typing_signal(a, b, "on") == "true"
            wait("typing start received again", lambda: typing_status(b, a) == "true", 5)
            wait("typing expires without refresh", lambda: typing_status(b, a) == "false", 10)
            for node in nodes:
                assert node.scalar("SELECT COUNT(*) FROM messages") == 0
                assert node.scalar("SELECT COUNT(*) FROM relay_reservations") == 0
            b.stop()
            typing_signal(a, b, "on")
            assert a.scalar("SELECT COUNT(*) FROM messages") == 0
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations") == 0
            b.start()
            assert typing_status(b, a) == "false"

            a.command("send " + b.node_id + " typing-live-smoke")
            message_id = wait("live smoke message queued", lambda: a.scalar(
                "SELECT message_id FROM messages WHERE destination_id=? AND control=0", b.node_id))
            wait("live smoke received", lambda: message_status(b, message_id) == "RECEIVED")
            wait("live smoke acknowledged", lambda: message_status(a, message_id) == "DELIVERED")
            print("Sencentra live typing and expiry checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + output(node))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:", error)


def run_file_offers(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-file-offers-audit-") as path:
        root = pathlib.Path(path)
        a, r, b = [Node(root, name, port, classpath)
                   for name, port in zip(("sender", "relay", "recipient"), ports(3))]
        nodes = [a, r, b]
        source = root / "offer sample.bin"
        source.write_bytes(os.urandom(2048))

        def state(node, transfer_id):
            return node.scalar("SELECT state FROM file_offers WHERE transfer_id=?", transfer_id)

        def offer():
            before = {row[0] for row in a.rows("SELECT transfer_id FROM file_offers")}
            a.command("file-offer " + b.node_id + " " + str(source))
            return wait("file offer queued", lambda: next(iter(
                {row[0] for row in a.rows("SELECT transfer_id FROM file_offers")} - before), None))

        try:
            for node in nodes:
                node.start()
            a.command("connect 127.0.0.1 " + str(r.port))
            b.command("connect 127.0.0.1 " + str(r.port))
            wait("sender learns recipient offline key", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            wait("recipient learns sender offline key", lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", a.node_id) == 1)

            b.stop()
            transfer = offer()
            wait("offline offer stored", lambda: a.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", transfer) == "STORED")
            assert state(a, transfer) == "PENDING"
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE kind='FILE'") == 0
            a.stop()
            b.start()
            wait("offline offer imported", lambda: state(b, transfer) == "PENDING")
            assert b.scalar("SELECT COUNT(*) FROM file_spools") == 0
            assert b.scalar("SELECT unread FROM messages WHERE message_id=?",transfer)==1
            assert b.scalar("SELECT length(attachment_metadata) FROM messages WHERE message_id=?",transfer)>29
            b.command("chats")
            wait("offline attachment visible in chat summary before acceptance", lambda:
                 "[FILE offer sample.bin" in b.log.read_text(encoding="utf-8"))
            b.command("file-accept " + transfer)
            wait("manual acceptance", lambda: state(b, transfer) == "ACCEPTED")
            assert b.scalar("SELECT state FROM file_spools WHERE transfer_id=?", transfer) == "RECEIVING"
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks") == 0
            decision = wait("acceptance queued", lambda: b.scalar(
                "SELECT message_id FROM messages WHERE source_id=? AND destination_id=? AND control=1",
                b.node_id, a.node_id))
            wait("offline acceptance stored", lambda: b.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", decision) == "STORED")
            b.stop()
            a.start()
            wait("sender received offline acceptance", lambda: state(a, transfer) == "ACCEPTED")
            b.start()
            rejected = offer()
            wait("unknown sender requires manual choice", lambda: state(b, rejected) == "PENDING")
            b.command("file-reject " + rejected)
            wait("rejected offer synchronized", lambda: state(a, rejected) == "REJECTED")
            assert b.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?", rejected) == 0

            b.stop()
            cancelled = offer()
            wait("offline cancellable offer stored", lambda: a.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", cancelled) == "STORED")
            before = {row[0] for row in a.rows("SELECT message_id FROM messages")}
            a.command("file-cancel " + cancelled)
            control = wait("offline cancellation queued", lambda: next(iter(
                {row[0] for row in a.rows("SELECT message_id FROM messages WHERE source_id=? AND control=1", a.node_id)} - before), None))
            wait("offline cancellation stored", lambda: a.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?", control) == "STORED")
            a.stop()
            b.start()
            wait("offline cancellation imported with offer", lambda: state(b, cancelled) == "CANCELLED")
            assert b.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?", cancelled) == 0
            a.start()
            assert state(a, cancelled) == "CANCELLED"
            print("Sencentra offline file cancellation checks passed")

            b.command("add " + a.node_id + " trusted")
            wait("sender saved as contact", lambda: b.scalar(
                "SELECT COUNT(*) FROM contacts WHERE node_id=?", a.node_id) == 1)
            automatic = offer()
            wait("automatic contact acceptance", lambda: state(a, automatic) == "ACCEPTED")
            assert state(b, automatic) == "ACCEPTED"
            assert b.scalar("SELECT state FROM file_spools WHERE transfer_id=?", automatic) in ("RECEIVING", "COMPLETE")
            for node in nodes:
                assert node.scalar("SELECT COUNT(*) FROM messages WHERE control=0") == 0
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE kind='FILE'") == 0
            print("Sencentra live and offline file offer checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:", error)


def run_attachment_history(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-attachment-history-") as path:
        root=pathlib.Path(path)
        a,b=[Node(root,name,port,classpath) for name,port in zip(("sender","recipient"),ports(2))]
        nodes=[a,b]
        source=root/"history sample.bin"
        source.write_bytes(os.urandom(2048))

        def output(node):
            return re.sub(r"\x1b\[[0-9;]*m","",node.log.read_text(encoding="utf-8"))

        try:
            a.start()
            b.start()
            a.command("connect 127.0.0.1 "+str(b.port))
            wait("attachment peer key",lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            a.command("send "+b.node_id+" attachment-parent")
            parent=wait("parent message",lambda: a.scalar("SELECT message_id FROM messages WHERE control=0"))
            wait("parent received",lambda: message_status(b,parent)=="RECEIVED")
            a.command("file-reply "+b.node_id+" "+parent+" "+str(source))
            transfer=wait("attachment queued",lambda: a.scalar(
                "SELECT message_id FROM messages WHERE attachment_metadata IS NOT NULL"))
            wait("attachment received",lambda: b.scalar("SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="PENDING")
            assert b.scalar("SELECT unread FROM messages WHERE message_id=?",transfer)==1
            b.command("chats")
            wait("attachment summary",lambda: "[FILE history sample.bin" in output(b))
            b.command("history "+a.node_id)
            wait("attachment reply reference",lambda: "ID: "+transfer+" | Reply to: "+parent in output(b))
            wait("file offer read receipt",lambda: message_status(a,transfer)=="READ")
            caption="updated-caption-"+os.urandom(5).hex()
            a.command("edit "+b.node_id+" "+transfer+" "+caption)
            wait("caption edit imported",lambda: b.scalar(
                "SELECT revision FROM message_edits WHERE message_id=?",transfer)==1)
            b.command("history "+a.node_id)
            wait("caption displayed",lambda: caption in output(b))
            b.command("reply "+a.node_id+" "+transfer+" reply-to-file")
            reply=wait("text reply to attachment queued",lambda: b.scalar(
                "SELECT message_id FROM messages WHERE source_id=? AND control=0",b.node_id))
            wait("text reply received",lambda: message_status(a,reply)=="RECEIVED")
            a.command("history "+b.node_id)
            wait("text reply points to file",lambda: "ID: "+reply+" | Reply to: "+transfer in output(a))
            b.command("file-reject "+transfer)
            wait("file rejected",lambda: a.scalar("SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="REJECTED")
            b.stop()
            b.start()
            b.command("history "+a.node_id)
            wait("attachment survives restart",lambda: caption in output(b)
                 and "[FILE history sample.bin | 2048 bytes | REJECTED]" in output(b))
            assert b.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",transfer)==0
            assert b.scalar("SELECT COUNT(*) FROM messages WHERE message_id=? AND attachment_metadata IS NOT NULL",transfer)==1
            print("Sencentra attachment history, caption and reply checks passed")

            a.command("file-offer "+b.node_id+" "+str(source))
            completed=wait("new attachment offer",lambda: a.scalar(
                "SELECT transfer_id FROM file_offers WHERE transfer_id<>?",transfer))
            wait("new offer pending",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",completed)=="PENDING")
            b.command("file-accept "+completed)
            wait("file delivered before deletion",lambda: all(node.scalar(
                "SELECT delivered FROM file_offers WHERE transfer_id=?",completed)==1 for node in nodes))
            exported=root/"exported.bin"
            b.command("file-save "+completed+" "+str(exported))
            wait("copy exported",lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?",completed))
            original=source.read_bytes()
            assert exported.read_bytes()==original
            b.command("file-remove "+completed)
            wait("recipient copy and key removed",lambda: b.scalar(
                "SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",completed)==0
                and b.rows("SELECT local_payload,length(encrypted_payload) FROM messages WHERE message_id=?",completed)==[(None,0)])
            assert b.scalar("SELECT length(attachment_metadata) FROM messages WHERE message_id=?",completed)>29
            assert b.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?",completed)==1
            b.stop()
            b.start()
            b.command("history "+a.node_id)
            wait("removed attachment remains visible",lambda: "ID: "+completed in output(b)
                 and "[FILE history sample.bin | 2048 bytes | DELIVERED | local copy removed]" in output(b))
            b.command("reply "+a.node_id+" "+completed+" removed-file-reply")
            wait("reply to removed copy received",lambda: a.scalar(
                "SELECT COUNT(*) FROM messages WHERE source_id=? AND control=0",b.node_id)==2)
            a.command("file-remove "+completed)
            wait("source copy and key removed",lambda: a.scalar(
                "SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",completed)==0
                and a.rows("SELECT local_payload,length(encrypted_payload) FROM messages WHERE message_id=?",completed)==[(None,0)])
            a.command("delete "+b.node_id+" "+completed+" both")
            wait("attachment deletion propagated",lambda: all(message_status(node,completed)=="DELETED" for node in nodes))
            for node in nodes:
                assert node.rows("SELECT local_payload,attachment_metadata,length(encrypted_payload),file_offer_record "
                                 "FROM messages WHERE message_id=?",completed)==[(None,None,0,1)]
                assert node.scalar("SELECT COUNT(*) FROM file_offers WHERE transfer_id=?",completed)==0
                assert node.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",completed)==0
            assert exported.read_bytes()==original and source.read_bytes()==original

            a.command("file-offer "+b.node_id+" "+str(source))
            pending=wait("pending attachment for deletion",lambda: a.scalar(
                "SELECT transfer_id FROM file_offers WHERE transfer_id<>?",transfer))
            wait("pending attachment received",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",pending)=="PENDING")
            b.command("delete "+a.node_id+" "+pending+" both")
            time.sleep(1)
            assert message_status(b,pending)=="RECEIVED"
            a.command("delete "+b.node_id+" "+pending+" both")
            wait("active offer deleted by author",lambda: all(message_status(node,pending)=="DELETED" for node in nodes))
            assert all(node.scalar("SELECT COUNT(*) FROM file_offers WHERE transfer_id=?",pending)==0 for node in nodes)
            assert a.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",pending)==0
            print("Sencentra attachment copy removal and authenticated deletion checks passed")

            a.command("file-offer "+b.node_id+" "+str(source))
            active=wait("active attachment for local removal",lambda: a.scalar(
                "SELECT transfer_id FROM file_offers WHERE transfer_id<>?",transfer))
            wait("active offer received",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",active)=="PENDING")
            b.command("file-remove "+active)
            wait("active removal cancels on both nodes",lambda: all(node.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",active)=="CANCELLED" for node in nodes))
            for node in nodes:
                wait("cancelled key removed",lambda: node.rows(
                    "SELECT local_payload,length(encrypted_payload) FROM messages WHERE message_id=?",active)==[(None,0)])
                assert node.scalar("SELECT length(attachment_metadata) FROM messages WHERE message_id=?",active)>29
                assert node.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",active)==0

            a.command("file-offer "+b.node_id+" "+str(source))
            hidden=wait("active attachment to hide",lambda: a.scalar(
                "SELECT transfer_id FROM file_offers WHERE transfer_id NOT IN (?,?)",transfer,active))
            wait("offer to hide received",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",hidden)=="PENDING")
            b.command("delete "+a.node_id+" "+hidden+" local")
            wait("local deletion and cancellation committed",lambda: message_status(b,hidden)=="DELETED"
                 and a.scalar("SELECT state FROM file_offers WHERE transfer_id=?",hidden)=="CANCELLED")
            assert b.scalar("SELECT COUNT(*) FROM file_offers WHERE transfer_id=?",hidden)==0
            assert b.rows("SELECT local_payload,attachment_metadata,length(encrypted_payload) FROM messages WHERE message_id=?",hidden)==[(None,None,0)]
            assert a.scalar("SELECT length(attachment_metadata) FROM messages WHERE message_id=?",hidden)>29
            wait("remote cancelled key removed",lambda: a.rows(
                "SELECT local_payload,length(encrypted_payload) FROM messages WHERE message_id=?",hidden)==[(None,0)])
            assert a.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",hidden)==0
            b.stop()
            b.start()
            assert message_status(b,hidden)=="DELETED"
            assert source.read_bytes()==original and exported.read_bytes()==original
            print("Sencentra active attachment removal and atomic local cancellation checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- "+node.name+" ---\n"+node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                node.stop()


def run_image_files(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-image-file-audit-") as path:
        root=pathlib.Path(path)
        a,b=[Node(root,name,port,classpath) for name,port in zip(("sender","recipient"),ports(2))]
        nodes=[a,b]
        source=root/"transparent image.png"
        width,height=2100,100

        def chunk(kind,data):
            return struct.pack(">I",len(data))+kind+data+struct.pack(">I",zlib.crc32(kind+data))

        original=(b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",width,height,8,6,0,0,0))
                  +chunk(b"tEXt",b"Comment\x00private-metadata")
                  +chunk(b"IDAT",zlib.compress((b"\x00"+bytes([40,100,200,128])*width)*height))
                  +chunk(b"IEND",b""))
        source.write_bytes(original)

        def send(mode):
            known={row[0] for row in a.rows("SELECT transfer_id FROM file_offers")}
            a.command("image-offer "+b.node_id+" "+mode+" "+str(source))
            transfer=wait("image offer queued",lambda: next(iter(
                {row[0] for row in a.rows("SELECT transfer_id FROM file_offers")}-known),None))
            wait("image offer received",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="PENDING")
            b.command("file-accept "+transfer)
            wait("image delivered",lambda: all(node.scalar(
                "SELECT delivered FROM file_offers WHERE transfer_id=?",transfer)==1 for node in nodes))
            output=root/(mode+".png")
            b.command("file-save "+transfer+" "+str(output))
            wait("image exported",lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?",transfer))
            return output.read_bytes()

        try:
            a.start()
            b.start()
            a.command("connect 127.0.0.1 "+str(b.port))
            wait("image peer key",lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            assert send("original")==original
            compressed=send("compressed")
            assert compressed[:8]==b"\x89PNG\r\n\x1a\n"
            assert struct.unpack_from(">II",compressed,16)==(2048,98)
            assert compressed[25]==6
            assert b"private-metadata" not in compressed and compressed!=original
            assert source.read_bytes()==original
            print("Sencentra original and compressed image delivery checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- "+node.name+" ---\n"+node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                node.stop()


def run_offline_image_history(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-offline-image-history-") as path:
        root=pathlib.Path(path)
        a_port,r_port,b_port=ports(3)
        a=Node(root,"sender",a_port,classpath,advertised_host="127.0.0.2")
        r=Node(root,"relay",r_port,classpath)
        b=Node(root,"recipient",b_port,classpath,advertised_host="127.0.0.2")
        nodes=[a,r,b]
        source=root/"offline image.png"
        width,height=2100,100

        def chunk(kind,data):
            return struct.pack(">I",len(data))+kind+data+struct.pack(">I",zlib.crc32(kind+data))

        original=(b"\x89PNG\r\n\x1a\n"+chunk(b"IHDR",struct.pack(">IIBBBBB",width,height,8,6,0,0,0))
                  +chunk(b"tEXt",b"Comment\x00private-offline-image")
                  +chunk(b"IDAT",zlib.compress((b"\x00"+bytes([20,90,160,128])*width)*height))
                  +chunk(b"IEND",b""))
        source.write_bytes(original)

        def quota(files):
            r.command("storage-limit 256 "+str(files))
            wait("image relay quota",lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'")
                =="268435456:"+str(files*1024*1024))

        def controls(node,peer):
            return {row[0] for row in node.rows(
                "SELECT message_id FROM messages WHERE source_id=? AND destination_id=? AND control=1",
                node.node_id,peer.node_id)}

        def stored(node,message):
            return node.scalar("SELECT state FROM offline_placements WHERE message_id=?",message)=="STORED"

        def delivered(node,transfer):
            return node.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?",transfer)==1

        def output(node):
            return re.sub(r"\x1b\[[0-9;]*m","",node.log.read_text(encoding="utf-8"))

        try:
            for node in nodes:
                node.start()
            quota(0)
            r.command("relay-limit 0")
            wait("no live file transit",lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'")=="0")
            for endpoint in (a,b):
                endpoint.command("connect 127.0.0.1 "+str(r.port))
            wait("sender learns recipient",lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            wait("recipient learns sender",lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",a.node_id)==1)
            a.command("image-offer "+b.node_id+" compressed "+str(source))
            transfer=wait("image offer queued",lambda: a.scalar("SELECT transfer_id FROM file_offers"))
            wait("image pending",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="PENDING")
            caption="offline-caption-"+os.urandom(5).hex()
            a.command("edit "+b.node_id+" "+transfer+" "+caption)
            wait("image caption edit received",lambda: b.scalar(
                "SELECT revision FROM message_edits WHERE message_id=?",transfer)==1)
            assert b.scalar("SELECT unread FROM messages WHERE message_id=?",transfer)==1
            assert b.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",transfer)==0
            b.command("file-accept "+transfer)
            wait("image accepted",lambda: a.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="ACCEPTED")
            before=controls(b,a)
            b.stop()
            quota(128)
            reservation=wait("offline encrypted image stored",lambda: r.scalar(
                "SELECT reservation_id FROM relay_reservations WHERE kind='FILE' AND committed=1 AND owner_id=? AND destination_id=?",
                a.node_id,b.node_id))
            assert not delivered(a,transfer)
            a.stop()
            b.start()
            wait("image recovered with sender offline",lambda: delivered(b,transfer))
            wait("image receipt committed",lambda: r.scalar(
                "SELECT COUNT(*) FROM relay_file_receipts WHERE reservation_id=?",reservation)==1)
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?",reservation)==0
            final_id=wait("completion queued",lambda: next(iter(controls(b,a)-before),None))
            wait("final image proof stored offline",lambda: stored(b,final_id))
            exported=root/"offline-export.png"
            b.command("file-save "+transfer+" "+str(exported))
            wait("image exported",lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?",transfer))
            compressed=exported.read_bytes()
            assert compressed[:8]==b"\x89PNG\r\n\x1a\n"
            assert struct.unpack_from(">II",compressed,16)==(2048,98) and compressed[25]==6
            assert b"private-offline-image" not in compressed
            b.command("file-remove "+transfer)
            wait("image spool and key erased",lambda: b.scalar(
                "SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",transfer)==0
                and b.rows("SELECT local_payload,length(encrypted_payload) FROM messages WHERE message_id=?",transfer)==[(None,0)])
            b.stop()
            b.start()
            b.command("history "+a.node_id)
            wait("retired image history and caption",lambda: caption in output(b)
                 and "[FILE offline image-compressed.png" in output(b)
                 and "DELIVERED | local copy removed]" in output(b))
            b.command("reply "+a.node_id+" "+transfer+" offline-image-reply")
            reply=wait("reply queued after image key retirement",lambda: b.scalar(
                "SELECT message_id FROM messages WHERE source_id=? AND control=0",b.node_id))
            wait("reply stored offline",lambda: stored(b,reply))
            b.stop()
            a.start()
            wait("sender receives completion with recipient offline",lambda: delivered(a,transfer))
            wait("sender receives offline image reply",lambda: message_status(a,reply)=="RECEIVED")
            a.command("history "+b.node_id)
            wait("reply retains attachment reference",lambda: "ID: "+reply+" | Reply to: "+transfer in output(a))
            wait("reply read receipt queued",lambda: a.scalar(
                "SELECT unread=0 AND read_receipt_pending=0 FROM messages WHERE message_id=?",reply)==1)
            before=controls(a,b)
            a.command("delete "+b.node_id+" "+transfer+" both")
            wait("author image deletion",lambda: message_status(a,transfer)=="DELETED")
            deletion=wait("deletion queued",lambda: next(iter(controls(a,b)-before),None))
            wait("deletion stored offline",lambda: stored(a,deletion))
            a.stop()
            b.start()
            wait("offline deletion applied",lambda: message_status(b,transfer)=="DELETED")
            for node in (a,b):
                assert node.rows("SELECT local_payload,attachment_metadata,length(encrypted_payload),file_offer_record "
                                 "FROM messages WHERE message_id=?",transfer)==[(None,None,0,1)]
                assert node.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?",transfer)==0
                assert node.scalar("SELECT COUNT(*) FROM file_offers WHERE transfer_id=?",transfer)==0
                assert node.scalar("SELECT COUNT(*) FROM message_edits WHERE message_id=?",transfer)==0
            assert b.scalar("SELECT COUNT(*) FROM messages WHERE message_id=?",reply)==1
            assert source.read_bytes()==original and exported.read_bytes()==compressed
            print("Sencentra offline image history, key retirement and remote deletion checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- "+node.name+" ---\n"+node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                node.stop()


def run_live_files(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-live-file-audit-") as path:
        root = pathlib.Path(path)
        a_port, r_port, b_port = ports(3)
        a = Node(root, "sender", a_port, classpath, advertised_host="127.0.0.2")
        r = Node(root, "relay", r_port, classpath)
        b = Node(root, "recipient", b_port, classpath, advertised_host="127.0.0.2")
        nodes = [a, r, b]
        original = os.urandom(2 * 240 * 1024 + 19)
        source = root / "live file.bin"
        source.write_bytes(original)

        def offer(path):
            before = {row[0] for row in a.rows("SELECT transfer_id FROM file_offers")}
            a.command("file-offer " + b.node_id + " " + str(path))
            return wait("file offer queued", lambda: next(iter(
                {row[0] for row in a.rows("SELECT transfer_id FROM file_offers")} - before), None))

        def state(node, transfer):
            return node.scalar("SELECT state FROM file_offers WHERE transfer_id=?", transfer)

        def delivered(node, transfer):
            return node.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?", transfer) == 1

        def assert_progress(node, transfer, expected):
            marker="File progress: "+expected
            count=node.log.read_text(encoding="utf-8").count(marker)
            node.command("file-progress "+transfer)
            wait("file progress view "+node.name+" "+expected,lambda:
                 node.log.read_text(encoding="utf-8").count(marker)>count)

        def assert_relay_only(node, other):
            marker = "Known peers"
            def output():
                return re.sub(r"\x1b\[[0-9;]*m", "", node.log.read_text(encoding="utf-8"))
            count = output().count(marker)
            node.command("peers")
            listing = wait("peer listing for " + node.name, lambda: (
                output().rsplit(marker, 1)[-1].split("sencentra>", 1)[0]
                if output().count(marker) > count and "sencentra>" in output().rsplit(marker, 1)[-1] else None), 10)
            assert re.search(r"(?m)^ONLINE\s+" + re.escape(r.node_id) + r"\s*$", listing), listing
            assert re.search(r"(?m)^OFFLINE\s+" + re.escape(other.node_id) + r"\s*$", listing), listing

        def set_relay_limit(mib):
            marker = "Configured maximum relay file size: " + str(mib) + " MiB"
            before = r.log.read_text(encoding="utf-8").count(marker)
            r.command("relay-limit " + str(mib))
            wait("relay applied limit", lambda: r.log.read_text(encoding="utf-8").count(marker) > before)
            assert r.scalar("SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'") == str(mib * 1024 * 1024)

        try:
            for node in nodes:
                node.start()
            r.command("storage-limit 256 0")
            wait("offline file storage disabled for live test", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'") == "268435456:0")
            for node in (a, b):
                try:
                    with socket.create_connection((node.advertised_host, node.port), timeout=1):
                        raise AssertionError("Test endpoint unexpectedly accepts direct connections")
                except OSError:
                    pass
            a.command("connect 127.0.0.1 " + str(r.port))
            b.command("connect 127.0.0.1 " + str(r.port))
            wait("sender learns recipient key", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            wait("recipient learns sender key", lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", a.node_id) == 1)
            wait("sender learns only the unreachable advertised recipient address", lambda:
                a.rows("SELECT DISTINCT host,port FROM peer_addresses WHERE node_id=?", b.node_id)
                == [(b.advertised_host, b.port)])
            wait("recipient learns only the unreachable advertised sender address", lambda:
                b.rows("SELECT DISTINCT host,port FROM peer_addresses WHERE node_id=?", a.node_id)
                == [(a.advertised_host, a.port)])
            transfer = offer(source)
            wait("manual offer pending", lambda: state(b, transfer) == "PENDING")
            assert_progress(a,transfer,"0/"+str(len(original))+" bytes; PENDING; localPaused=false; remotePaused=false; localCopy=true; exported=false")
            assert_progress(b,transfer,"0/"+str(len(original))+" bytes; PENDING; localPaused=false; remotePaused=false; localCopy=false; exported=false")
            assert_relay_only(a, b)
            assert_relay_only(b, a)
            assert b.scalar("SELECT COUNT(*) FROM file_spools WHERE transfer_id=?", transfer) == 0
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?", transfer) == 0
            set_relay_limit(0)
            b.command("file-accept " + transfer)
            wait("sender receives acceptance", lambda: state(a, transfer) == "ACCEPTED")
            wait("sender actually attempts a file route", lambda: a.scalar(
                "SELECT next_attempt_at FROM file_offers WHERE transfer_id=?", transfer) > 0)
            time.sleep(3)
            assert_relay_only(a, b)
            assert_relay_only(b, a)
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", transfer) == 0
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?", transfer) == 0
            assert not delivered(a, transfer)
            a.command("file-pause " + transfer)
            wait("sender pause reaches recipient", lambda: b.scalar(
                "SELECT source_paused FROM file_offers WHERE transfer_id=?", transfer) == 1)
            b.command("file-pause " + transfer)
            wait("recipient pause reaches sender", lambda: a.scalar(
                "SELECT destination_paused FROM file_offers WHERE transfer_id=?", transfer) == 1)
            a.stop()
            a.start()
            assert a.rows("SELECT source_paused,destination_paused FROM file_offers WHERE transfer_id=?", transfer) == [(1, 1)]
            a.command("file-resume " + transfer)
            wait("sender resumes its own pause", lambda: b.scalar(
                "SELECT source_paused FROM file_offers WHERE transfer_id=?", transfer) == 0)
            assert_progress(a,transfer,"0/"+str(len(original))+" bytes; PAUSED; localPaused=false; remotePaused=true")
            assert_progress(b,transfer,"0/"+str(len(original))+" bytes; PAUSED; localPaused=true; remotePaused=false")
            set_relay_limit(100)
            time.sleep(2)
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?", transfer) == 0
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", transfer) == 0
            b.command("file-resume " + transfer)
            wait("receiver verified entire file", lambda: delivered(b, transfer))
            wait("sender received final proof", lambda: delivered(a, transfer))
            assert_relay_only(a, b)
            assert_relay_only(b, a)
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?", transfer) == 3
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", transfer) == 3
            assert b.scalar("SELECT state FROM file_spools WHERE transfer_id=?", transfer) == "COMPLETE"
            for (ciphertext,) in b.rows("SELECT ciphertext FROM file_spool_chunks WHERE transfer_id=?", transfer):
                assert ciphertext not in original
            assert r.scalar("SELECT COUNT(*) FROM file_spool_chunks") == 0
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE kind='FILE'") == 0
            export = root / "export.bin"
            b.command("file-save " + transfer + " " + str(export))
            wait("verified export", lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?", transfer))
            assert export.read_bytes() == original
            assert_progress(b,transfer,str(len(original))+"/"+str(len(original))+" bytes; DELIVERED; localPaused=false; remotePaused=false; localCopy=true; exported=true")
            b.stop()
            b.start()
            assert delivered(b, transfer)
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", transfer) == 3

            empty = root / "empty.bin"
            empty.write_bytes(b"")
            empty_id = offer(empty)
            wait("empty offer pending", lambda: state(b, empty_id) == "PENDING")
            b.command("file-accept " + empty_id)
            wait("empty file delivered", lambda: delivered(a, empty_id))
            assert delivered(b, empty_id)
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", empty_id) == 0
            assert_progress(b,empty_id,"0/0 bytes; DELIVERED")
            cancelled = offer(source)
            wait("cancellable offer", lambda: state(b, cancelled) == "PENDING")
            a.command("file-cancel " + cancelled)
            wait("cancel propagated", lambda: state(b, cancelled) == "CANCELLED")
            wait("cancel releases outgoing spool", lambda: a.scalar(
                "SELECT COUNT(*) FROM file_spools WHERE transfer_id=?", cancelled) == 0)
            assert state(a, cancelled) == "CANCELLED"
            assert_progress(b,cancelled,"0/"+str(len(original))+" bytes; CANCELLED")
            print("Sencentra file attachment progress and bilateral pause view checks passed")
            assert source.read_bytes() == original and export.read_bytes() == original
            print("Sencentra live file pause, resume and cancellation checks passed")
            print("Sencentra live encrypted file transfer checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:", error)




def run_session_recovery(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-session-recovery-") as path:
        root = pathlib.Path(path)
        a_port, r_port, b_port = ports(3)
        a = Node(root, "sender", a_port, classpath, advertised_host="127.0.0.2")
        r = Node(root, "relay", r_port, classpath)
        b = Node(root, "recipient", b_port, classpath, advertised_host="127.0.0.2")
        nodes = [a, r, b]

        def connect_recipient():
            b.command("connect 127.0.0.1 " + str(r.port))
            wait("recipient knows sender", lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", a.node_id) == 1)

        def check_route(node, online, offline):
            offset = node.log.stat().st_size
            node.command("peers")
            def ready():
                output = re.sub(r"\x1b\[[0-9;]*m", "", node.log.read_bytes()[offset:].decode("utf-8", errors="replace"))
                return ("ONLINE  " + online.node_id in output
                        and "OFFLINE  " + offline.node_id in output)
            wait("relay-only route for " + node.name, ready)

        def send(value):
            before = {row[0] for row in a.rows("SELECT message_id FROM messages WHERE control=0")}
            started = time.monotonic()
            a.command("send " + b.node_id + " " + value)
            message = wait("new message queued", lambda: next((row[0] for row in a.rows(
                "SELECT message_id FROM messages WHERE control=0 AND destination_id=?", b.node_id)
                if row[0] not in before), None))
            wait("message received", lambda: message_status(b, message) == "RECEIVED")
            wait("message acknowledged", lambda: message_status(a, message) == "DELIVERED")
            elapsed = time.monotonic() - started
            assert b.scalar("SELECT COUNT(*) FROM messages WHERE message_id=?", message) == 1
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations") == 0
            return elapsed

        try:
            for node in nodes:
                node.start()
            r.command("storage-limit 0 0")
            wait("offline storage disabled", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'") == "0:0")
            a.command("connect 127.0.0.1 " + str(r.port))
            connect_recipient()
            wait("sender knows recipient", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            offsets = {node.name: node.log.stat().st_size for node in (a, b)}
            started = time.monotonic()
            a.command("send " + b.node_id + " crossed-a")
            b.command("send " + a.node_id + " crossed-b")
            for source, target in ((a, b), (b, a)):
                wait("crossed message delivered", lambda: source.scalar(
                    "SELECT COUNT(*) FROM messages WHERE source_id=? AND destination_id=? "
                    "AND control=0 AND status='DELIVERED'", source.node_id, target.node_id) == 1, timeout=20)
                assert target.scalar("SELECT COUNT(*) FROM messages WHERE source_id=? AND destination_id=? "
                                     "AND control=0 AND status='RECEIVED'", source.node_id, target.node_id) == 1
            assert time.monotonic() - started < 20, "Crossed delivery fell back to retry"
            for node in (a, b):
                output = node.log.read_bytes()[offsets[node.name]:].decode("utf-8", errors="replace")
                assert not re.search(r"DATA from [^\n]+ failed:", output), output
            print("Sencentra simultaneous bidirectional session checks passed")
            for attempt in range(2):
                b.stop()
                b.start()
                connect_recipient()
                elapsed = send("after-restart-" + str(attempt + 1))
                check_route(a, r, b)
                check_route(b, r, a)
                assert elapsed < 20, "Recovery fell back to the 30-second retry: " + str(elapsed)
                print(f"Sencentra session recovery {attempt + 1}: {elapsed:.3f}s")
                if attempt == 0:
                    time.sleep(5.2)
            print("Sencentra session recovery checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                node.stop()


def run_text_relay(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-text-relay-") as path:
        root=pathlib.Path(path)
        a_port,r_port,s_port,b_port=ports(4)
        a=Node(root,"sender",a_port,classpath,advertised_host="127.0.0.2")
        r=Node(root,"first-relay",r_port,classpath)
        s=Node(root,"second-relay",s_port,classpath)
        b=Node(root,"recipient",b_port,classpath,advertised_host="127.0.0.2")
        nodes=[a,r,s,b]
        def send(source,target,value):
            before={row[0] for row in source.rows("SELECT message_id FROM messages WHERE control=0")}
            source.command("send "+target.node_id+" "+value)
            return wait("new message queued",lambda:next((row[0] for row in source.rows(
                "SELECT message_id FROM messages WHERE control=0 AND destination_id=?",target.node_id)
                if row[0] not in before),None))
        def delivered(source,target,message):
            wait("message received",lambda:message_status(target,message)=="RECEIVED")
            wait("message acknowledged",lambda:message_status(source,message)=="DELIVERED")
        try:
            for node in nodes: node.start()
            for node in (r,s):
                node.command("storage-limit 0 0")
                wait("offline storage disabled",lambda:node.scalar(
                    "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'")=="0:0")
            for node in (a,b):
                node.command("connect 127.0.0.1 "+str(r.port))
            wait("recipient known",lambda:a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            original=send(a,b,"before-relay-change")
            delivered(a,b,original)
            before={row[0] for row in b.rows("SELECT message_id FROM messages WHERE control=0")}
            b.command("forward "+a.node_id+" "+original+" "+a.node_id)
            forwarded=wait("forwarded text queued",lambda:next((row[0] for row in b.rows(
                "SELECT message_id FROM messages WHERE control=0 AND destination_id=?",a.node_id)
                if row[0] not in before),None))
            delivered(b,a,forwarded)
            r.command("text-relay off")
            wait("relay disabled",lambda:r.scalar("SELECT setting_value FROM settings WHERE setting_key='text_relay_policy'")=="1:0:0:0")
            delivered(r,a,send(r,a,"own-message-still-works"))
            for node in (a,b):
                node.command("connect 127.0.0.1 "+str(s.port))
            wait("alternative knows endpoints",lambda:s.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id IN (?,?)",a.node_id,b.node_id)==2)
            s.command("add "+a.node_id+" authorized")
            wait("relay contact saved",lambda:s.scalar("SELECT COUNT(*) FROM contacts WHERE node_id=?",a.node_id)==1)
            s.command("relay-scope contacts")
            wait("contacts relay",lambda:s.scalar("SELECT setting_value FROM settings WHERE setting_key='text_relay_policy'")=="1:1:1:0")
            a.command("relay-avoid "+r.node_id)
            wait("excluded first relay",lambda:a.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_avoided_nodes'")==r.node_id)
            delivered(a,b,send(a,b,"alternative-relay-message"))
            for node in (r,s):
                assert node.scalar("SELECT COUNT(*) FROM relay_reservations")==0
            print("Sencentra live text relay policy and alternative route checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists(): print("\n--- "+node.name+" ---\n"+node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try: node.stop()
                except Exception as error: print("Cleanup:",error)


def run_file_failover(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-file-failover-audit-") as path:
        root = pathlib.Path(path)
        a_port, r_port, s_port, b_port = ports(4)
        a = Node(root, "sender", a_port, classpath, advertised_host="127.0.0.2")
        r = Node(root, "first-relay", r_port, classpath)
        s = Node(root, "second-relay", s_port, classpath)
        b = Node(root, "recipient", b_port, classpath, advertised_host="127.0.0.2")
        nodes = [a, r, s, b]
        original = os.urandom(32 * 240 * 1024 + 17)
        source = root / "failover.bin"
        source.write_bytes(original)

        def listing(node):
            marker = "Known peers"
            def output():
                return re.sub(r"\x1b\[[0-9;]*m", "", node.log.read_text(encoding="utf-8"))
            count = output().count(marker)
            node.command("peers")
            return wait("peer listing for " + node.name, lambda: (
                output().rsplit(marker, 1)[-1].split("sencentra>", 1)[0]
                if output().count(marker) > count and "sencentra>" in output().rsplit(marker, 1)[-1] else None), 10)

        def assert_online(node, peer, expected):
            status = "ONLINE" if expected else "OFFLINE"
            result = listing(node)
            assert re.search(r"(?m)^" + status + r"\s+" + re.escape(peer.node_id) + r"\s*$", result), result

        def progress():
            return a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?", transfer)

        def received():
            return b.rows("SELECT chunk_index,ciphertext FROM file_spool_chunks WHERE transfer_id=? ORDER BY chunk_index", transfer)

        try:
            for node in nodes:
                node.start()
            for relay in (r,s):
                relay.command("storage-limit 256 0")
                wait("offline file storage disabled for failover test", lambda: relay.scalar(
                    "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'") == "268435456:0")
            for node in (a, b):
                try:
                    with socket.create_connection((node.advertised_host, node.port), timeout=1):
                        raise AssertionError("Unexpected direct endpoint")
                except OSError:
                    pass
                node.command("connect 127.0.0.1 " + str(r.port))
            wait("sender learns recipient", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            wait("recipient learns sender", lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", a.node_id) == 1)
            wait("sender sees unreachable recipient address", lambda:
                a.rows("SELECT DISTINCT host,port FROM peer_addresses WHERE node_id=?", b.node_id)
                == [(b.advertised_host, b.port)])
            wait("recipient sees unreachable sender address", lambda:
                b.rows("SELECT DISTINCT host,port FROM peer_addresses WHERE node_id=?", a.node_id)
                == [(a.advertised_host, a.port)])
            assert_online(a, r, True)
            assert_online(b, r, True)
            assert_online(a, b, False)
            assert_online(b, a, False)

            a.command("file-offer " + b.node_id + " " + str(source))
            transfer = wait("offer persisted", lambda: a.scalar("SELECT transfer_id FROM file_offers"))
            wait("offer pending on recipient", lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?", transfer) == "PENDING")
            b.command("file-accept " + transfer)
            first = wait("partial file acknowledged through first relay", lambda: progress() or None)
            assert 0 < first < 33, first

            r.command("relay-limit 0")
            wait("first relay disables file transit", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'") == "0")
            before = progress()
            assert first <= before < 33, before
            prefix = dict(received())
            assert len(prefix) >= before
            assert a.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?", transfer) == 0
            assert_online(a, b, False)
            assert_online(b, a, False)

            for node in (a, b):
                node.command("connect 127.0.0.1 " + str(s.port))
            wait("second relay learns both endpoints", lambda: s.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id IN (?,?)", a.node_id, b.node_id) == 2)
            assert_online(a, s, True)
            assert_online(b, s, True)
            assert_online(a, b, False)
            assert_online(b, a, False)

            highest = before
            deadline = time.monotonic() + TIMEOUT
            while time.monotonic() < deadline:
                current = progress()
                assert current >= highest, "confirmed progress regressed"
                highest = current
                if a.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?", transfer) == 1:
                    break
                time.sleep(0.25)
            else:
                raise AssertionError("File did not complete over alternative relay")

            assert highest == 33
            assert b.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?", transfer) == 1
            final = dict(received())
            assert set(final) == set(range(33))
            assert all(final[index] == ciphertext for index, ciphertext in prefix.items())
            assert r.scalar("SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'") == "0"
            assert_online(a, b, False)
            assert_online(b, a, False)
            for relay in (r, s):
                assert relay.scalar("SELECT COUNT(*) FROM file_spool_chunks") == 0
                assert relay.scalar("SELECT COUNT(*) FROM relay_reservations WHERE kind='FILE'") == 0
            output = root / "received.bin"
            b.command("file-save " + transfer + " " + str(output))
            wait("verified failover export", lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?", transfer))
            assert output.read_bytes() == original
            print("Sencentra live file route failover checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:", error)


def run_offline_files(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-offline-file-audit-") as path:
        root = pathlib.Path(path)
        a_port, r_port, s_port, b_port = ports(4)
        a = Node(root, "sender", a_port, classpath, advertised_host="127.0.0.2")
        r = Node(root, "first-relay", r_port, classpath)
        s = Node(root, "second-relay", s_port, classpath)
        b = Node(root, "recipient", b_port, classpath, advertised_host="127.0.0.2")
        nodes = [a,r,s,b]
        original = os.urandom(2 * 240 * 1024 + 19)
        source = root / "offline.bin"
        source.write_bytes(original)

        def quota(relay, files):
            relay.command("storage-limit 256 " + str(files))
            wait("relay storage policy applied", lambda: relay.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'")
                == "268435456:" + str(files * 1024 * 1024))

        def file_objects(relay):
            return relay.rows("SELECT reservation_id FROM relay_reservations WHERE kind='FILE' "
                              "AND committed=1 AND owner_id=? AND destination_id=?", a.node_id,b.node_id)

        def delivered(node, transfer):
            return node.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?", transfer) == 1

        try:
            for node in nodes:
                node.start()
            for relay in (r,s):
                quota(relay,0)
                relay.command("relay-limit 0")
                wait("live file transit disabled", lambda: relay.scalar(
                    "SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'") == "0")
            for endpoint in (a,b):
                for relay in (r,s):
                    endpoint.command("connect 127.0.0.1 " + str(relay.port))
            wait("sender learns recipient offline key", lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", b.node_id) == 1)
            wait("recipient learns sender offline key", lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", a.node_id) == 1)
            a.command("file-offer " + b.node_id + " " + str(source))
            transfer = wait("offer persisted", lambda: a.scalar("SELECT transfer_id FROM file_offers"))
            wait("offer received", lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?", transfer) == "PENDING")
            b.command("file-accept " + transfer)
            wait("sender receives acceptance", lambda: a.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?", transfer) == "ACCEPTED")
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?", transfer) == 0
            before = {row[0] for row in b.rows("SELECT message_id FROM messages WHERE source_id=?",b.node_id)}
            b.stop()
            for relay in (r,s):
                quota(relay,128)
            wait("two distinct committed file replicas", lambda: len(file_objects(r)) == 1
                 and len(file_objects(s)) == 1 and a.scalar(
                     "SELECT COUNT(DISTINCT relay_id) FROM file_shard_placements WHERE transfer_id=? AND state='STORED'",
                     transfer) == 2)
            assert not delivered(a,transfer)
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?",transfer) == 0
            assert a.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?",transfer) == 3
            a.stop()
            r.stop()
            s.stop()
            s.start()
            assert len(file_objects(s)) == 1
            b.start()
            wait("recipient restores file with sender and first relay offline", lambda: delivered(b,transfer))
            assert b.scalar("SELECT state FROM file_spools WHERE transfer_id=?",transfer) == "COMPLETE"
            output = root / "received.bin"
            b.command("file-save " + transfer + " " + str(output))
            wait("verified offline export", lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?",transfer))
            assert output.read_bytes() == original
            wait("file receipt persisted on remaining relay", lambda: s.scalar(
                "SELECT COUNT(*) FROM relay_file_receipts WHERE sender_id=? AND recipient_id=?",a.node_id,b.node_id) == 1)
            assert not file_objects(s)
            final_id = wait("durable final completion queued", lambda: next(iter(
                {row[0] for row in b.rows("SELECT message_id FROM messages WHERE source_id=? AND destination_id=? AND control=1",
                                         b.node_id,a.node_id)} - before),None))
            wait("final completion placed offline", lambda: b.scalar(
                "SELECT state FROM offline_placements WHERE message_id=?",final_id) == "STORED")
            b.stop()
            a.start()
            wait("sender receives final proof with recipient offline", lambda: delivered(a,transfer))
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?",transfer) == 3
            assert a.scalar("SELECT COUNT(*) FROM messages WHERE message_id=?",final_id) == 1
            r.start()
            b.start()
            wait("redundant replica released after relay reconnects", lambda: r.scalar(
                "SELECT COUNT(*) FROM relay_file_receipts WHERE sender_id=? AND recipient_id=?",a.node_id,b.node_id) == 1)
            assert not file_objects(r)
            assert b.scalar("SELECT COUNT(*) FROM file_spool_chunks WHERE transfer_id=?",transfer) == 3
            assert output.read_bytes() == original and source.read_bytes() == original
            print("Sencentra automatic replicated offline file delivery checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:",error)


def run_mixed_files(classpath):
    with tempfile.TemporaryDirectory(prefix="sencentra-mixed-file-audit-") as path:
        root = pathlib.Path(path)
        a_port, r_port, s_port, b_port = ports(4)
        a = Node(root, "sender", a_port, classpath, advertised_host="127.0.0.2")
        r = Node(root, "head-relay", r_port, classpath)
        s = Node(root, "tail-relay", s_port, classpath)
        b = Node(root, "recipient", b_port, classpath, advertised_host="127.0.0.2")
        nodes = [a,r,s,b]
        chunk_bytes = 240 * 1024
        original = os.urandom(8 * chunk_bytes)
        source = root / "mixed.bin"
        source.write_bytes(original)

        def quota(relay, files):
            relay.command("storage-limit 256 " + str(files))
            wait("relay storage policy applied", lambda: relay.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'")
                == "268435456:" + str(files * 1024 * 1024))

        def transit(relay, mib):
            relay.command("relay-limit " + str(mib))
            wait("relay transit policy applied", lambda: relay.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'") == str(mib * 1024 * 1024))

        def placed(relay, transfer):
            rows = a.rows("SELECT reservation_id,header FROM file_shard_placements "
                          "WHERE transfer_id=? AND relay_id=? AND state='STORED'",transfer,relay.node_id)
            if len(rows) != 1:
                return None
            reservation, header = rows[0]
            assert len(header) == 304 and header[:4] == b"SSH1"
            size, first, count = struct.unpack_from(">qii",header,132)
            assert size == len(original)
            if relay.scalar("SELECT committed FROM relay_reservations WHERE reservation_id=?",reservation) != 1:
                return None
            return reservation,first,count

        def received(transfer):
            return dict(b.rows("SELECT chunk_index,ciphertext FROM file_spool_chunks "
                               "WHERE transfer_id=? ORDER BY chunk_index",transfer))

        def delivered(node, transfer):
            return node.scalar("SELECT delivered FROM file_offers WHERE transfer_id=?",transfer) == 1

        try:
            for node in nodes:
                node.start()
            for relay in (r,s):
                quota(relay,0)
                transit(relay,0)
            for endpoint in (a,b):
                for relay in (r,s):
                    endpoint.command("connect 127.0.0.1 " + str(relay.port))
            wait("sender learns recipient",lambda: a.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",b.node_id)==1)
            wait("recipient learns sender",lambda: b.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?",a.node_id)==1)
            for endpoint,other in ((a,b),(b,a)):
                wait("only unreachable endpoint address",lambda: endpoint.rows(
                    "SELECT DISTINCT host,port FROM peer_addresses WHERE node_id=?",other.node_id)
                    == [(other.advertised_host,other.port)])
            a.command("file-offer " + b.node_id + " " + str(source))
            transfer=wait("mixed offer persisted",lambda: a.scalar("SELECT transfer_id FROM file_offers"))
            wait("mixed offer pending",lambda: b.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="PENDING")
            b.command("file-accept " + transfer)
            wait("mixed offer accepted",lambda: a.scalar(
                "SELECT state FROM file_offers WHERE transfer_id=?",transfer)=="ACCEPTED")
            b.stop()

            quota(r,1)
            head=wait("first half committed",lambda: placed(r,transfer))
            assert head[1:]==(0,4),head
            assert r.scalar("SELECT SUM(reserved_bytes) FROM relay_reservations WHERE kind='FILE'") <= 1024*1024
            quota(s,1)
            tail=wait("second half committed",lambda: placed(s,transfer))
            assert tail[1:]==(4,4),tail
            assert s.scalar("SELECT SUM(reserved_bytes) FROM relay_reservations WHERE kind='FILE'") <= 1024*1024
            assert a.scalar("SELECT COUNT(*) FROM file_shard_placements WHERE transfer_id=? AND state='STORED'",transfer)==2
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?",transfer)==0
            assert not delivered(a,transfer)
            a.stop()
            r.stop()

            b.start()
            wait("tail imported out of order",lambda: set(received(transfer))==set(range(4,8)))
            wait("tail receipt releases relay quota",lambda: s.scalar(
                "SELECT COUNT(*) FROM relay_file_receipts WHERE reservation_id=?",tail[0])==1)
            assert s.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?",tail[0])==0
            assert not delivered(b,transfer)
            assert b.scalar("SELECT state FROM file_spools WHERE transfer_id=?",transfer)=="RECEIVING"
            b.command("file-progress "+transfer)
            wait("recipient selective progress view",lambda: "File progress: 983040/1966080 bytes; TRANSFERRING" in b.log.read_text(encoding="utf-8"))
            tail_ciphertext=received(transfer)
            b.stop()
            b.start()
            assert received(transfer)==tail_ciphertext
            quota(s,0)
            a.start()
            wait("sender consumes selective tail receipt",lambda: a.rows(
                "SELECT chunk_index FROM file_chunk_confirmations WHERE transfer_id=? ORDER BY chunk_index",transfer)
                == [(4,),(5,),(6,),(7,)])
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?",transfer)==0
            assert not delivered(a,transfer)
            a.command("file-progress "+transfer)
            wait("sender selective progress view",lambda: "File progress: 983040/1966080 bytes; TRANSFERRING" in a.log.read_text(encoding="utf-8"))
            transit(s,100)
            wait("missing head arrives by recovered live route",lambda: delivered(a,transfer) and delivered(b,transfer))
            assert a.scalar("SELECT next_chunk FROM file_offers WHERE transfer_id=?",transfer)==8
            assert a.scalar("SELECT COUNT(*) FROM file_chunk_confirmations WHERE transfer_id=?",transfer)==0
            final=received(transfer)
            assert set(final)==set(range(8))
            assert all(final[i]==data for i,data in tail_ciphertext.items())
            output=root / "mixed-received.bin"
            b.command("file-save " + transfer + " " + str(output))
            wait("mixed file exported",lambda: b.scalar(
                "SELECT exported_at FROM file_spools WHERE transfer_id=?",transfer))
            assert output.read_bytes()==original and source.read_bytes()==original
            r.start()
            wait("obsolete head copy released",lambda: r.scalar(
                "SELECT COUNT(*) FROM relay_file_receipts WHERE reservation_id=?",head[0])==1)
            assert r.scalar("SELECT COUNT(*) FROM relay_reservations WHERE reservation_id=?",head[0])==0
            assert received(transfer)==final
            print("Sencentra quota-split offline shards and mixed live recovery checks passed")
        except Exception:
            for node in nodes:
                if node.log.exists():
                    print("\n--- " + node.name + " ---\n" + node.log.read_text(encoding="utf-8"))
            raise
        finally:
            for node in nodes:
                try:
                    node.stop()
                except Exception as error:
                    print("Cleanup:",error)


def select_suites(base):
    paths = subprocess.check_output(
        ["git", "diff", "--name-only", base, "--"], cwd=ROOT, text=True).splitlines()
    untracked = subprocess.check_output(
        ["git", "ls-files", "--others", "--exclude-standard"], cwd=ROOT, text=True).splitlines()
    paths = set(paths + untracked)
    relevant = {p for p in paths if not p.endswith(".md")}
    if not relevant:
        return set()
    typing_only = {
        "src/main/java/io/github/q7nm/sencentra/messaging/typing/TypingService.java",
        "src/main/java/io/github/q7nm/sencentra/messaging/typing/TypingState.java",
        "src/main/java/io/github/q7nm/sencentra/protocol/payload/messaging/TypingPayload.java",
        "src/test/java/io/github/q7nm/sencentra/TypingCheck.java",
    }
    if relevant <= typing_only:
        return {"typing"}
    file_crypto_only = {
        "src/main/java/io/github/q7nm/sencentra/files/crypto/FileManifest.java",
        "src/main/java/io/github/q7nm/sencentra/files/crypto/FileChunkCipher.java",
        "src/test/java/io/github/q7nm/sencentra/FileCryptoCheck.java",
    }
    file_spool_only = {
        "src/main/java/io/github/q7nm/sencentra/files/storage/FileSpool.java",
        "src/main/java/io/github/q7nm/sencentra/files/storage/FileStoragePolicy.java",
        "src/test/java/io/github/q7nm/sencentra/FileSpoolCheck.java",
        "src/test/java/io/github/q7nm/sencentra/FileSpoolConcurrencyCheck.java",
    }
    file_offer_only = {
        "src/main/java/io/github/q7nm/sencentra/files/model/FileOffer.java",
        "src/main/java/io/github/q7nm/sencentra/protocol/payload/files/FileControl.java",
        "src/main/java/io/github/q7nm/sencentra/files/transfer/FileTransferService.java",
        "src/test/java/io/github/q7nm/sencentra/FileOfferCheck.java",
    }
    file_live_only = {
        "src/main/java/io/github/q7nm/sencentra/files/crypto/FileProof.java",
        "src/main/java/io/github/q7nm/sencentra/files/storage/FileProgressStorage.java",
        "src/main/java/io/github/q7nm/sencentra/files/transfer/LiveFileTransferService.java",
        "src/main/java/io/github/q7nm/sencentra/protocol/payload/files/FileChunkPayload.java",
        "src/main/java/io/github/q7nm/sencentra/protocol/payload/files/FileProofPayload.java",
        "src/test/java/io/github/q7nm/sencentra/FileLiveCheck.java",
    }
    file_transit_only = {
        "src/main/java/io/github/q7nm/sencentra/files/transit/FileTransitGuard.java",
        "src/test/java/io/github/q7nm/sencentra/files/transit/FileTransitCheck.java",
    }
    file_refusal_only = {
        "src/main/java/io/github/q7nm/sencentra/files/transit/FileRouteRefusal.java",
        "src/main/java/io/github/q7nm/sencentra/files/transfer/FileAttemptTracker.java",
        "src/test/java/io/github/q7nm/sencentra/files/transfer/FileRefusalCheck.java",
    }
    file_failover_only = {
        "src/main/java/io/github/q7nm/sencentra/files/transfer/FileRoutePlanner.java",
        "src/main/java/io/github/q7nm/sencentra/routing/FileRouteService.java",
        "src/test/java/io/github/q7nm/sencentra/files/transfer/FileFailoverCheck.java",
    }
    file_shard_only = {
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardHeader.java",
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardReceipt.java",
        "src/test/java/io/github/q7nm/sencentra/FileShardCheck.java",
    }
    file_placement_only = {
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardPlanner.java",
        "src/main/java/io/github/q7nm/sencentra/files/offline/FilePlacementRetry.java",
        "src/test/java/io/github/q7nm/sencentra/files/offline/FilePlacementRetryCheck.java",
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardPlacementStorage.java",
        "src/test/java/io/github/q7nm/sencentra/FileShardPlacementCheck.java",
    }
    file_upload_only = {
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardUploader.java",
        "src/test/java/io/github/q7nm/sencentra/FileShardUploadCheck.java",
    }
    file_receipt_only = {
        "src/test/java/io/github/q7nm/sencentra/FileShardReceiptCheck.java",
    }
    file_import_only = {
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardImporter.java",
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardImportStorage.java",
        "src/test/java/io/github/q7nm/sencentra/FileShardImportCheck.java",
    }
    file_progress_only = {
        "src/main/java/io/github/q7nm/sencentra/files/offline/FileShardReceiptCollector.java",
        "src/test/java/io/github/q7nm/sencentra/FileShardProgressCheck.java",
    }
    file_image_only = {
        "src/main/java/io/github/q7nm/sencentra/files/image/ImageCompression.java",
        "src/test/java/io/github/q7nm/sencentra/ImageCompressionCheck.java",
    }
    selected = set()
    if relevant <= file_image_only:
        return {"file-images"}
    if relevant <= typing_only | file_crypto_only | file_spool_only | file_offer_only | file_live_only | file_transit_only | file_refusal_only | file_failover_only | file_shard_only | file_placement_only | file_upload_only | file_receipt_only | file_import_only | file_progress_only:
        if relevant & typing_only:
            selected.add("typing")
        if relevant & file_crypto_only:
            selected.update(("file-crypto", "file-spool", "file-offers", "file-live"))
        if relevant & file_spool_only:
            selected.update(("file-spool", "file-offers", "file-live"))
        if relevant & file_offer_only:
            selected.update(("file-offers", "file-live"))
        if relevant & file_live_only:
            selected.add("file-live")
        if relevant & (file_crypto_only | file_live_only | file_transit_only):
            selected.add("file-transit")
        if relevant & file_transit_only:
            selected.add("file-live")
        if relevant & (file_crypto_only | file_live_only | file_transit_only | file_refusal_only):
            selected.add("file-refusal")
        if relevant & file_refusal_only:
            selected.add("file-live")
        if relevant & (file_crypto_only | file_spool_only | file_offer_only | file_live_only | file_transit_only | file_refusal_only | file_failover_only):
            selected.add("file-failover")
        if relevant & file_failover_only:
            selected.add("file-live")
        if relevant & (file_spool_only | file_offer_only | file_live_only | file_crypto_only):
            selected.add("file-lifecycle")
        if relevant & (file_shard_only | file_crypto_only):
            selected.add("file-shard")
        if relevant & (file_placement_only | file_shard_only | file_crypto_only | file_offer_only | file_live_only):
            selected.add("file-placement")
        if relevant & (file_upload_only | file_placement_only | file_shard_only | file_crypto_only | file_spool_only | file_offer_only):
            selected.add("file-upload")
        if relevant & (file_receipt_only | file_shard_only | file_crypto_only):
            selected.add("file-receipt")
        if relevant & (file_import_only | file_shard_only | file_crypto_only | file_spool_only | file_offer_only):
            selected.add("file-import")
        if relevant & (file_progress_only | file_import_only | file_placement_only | file_shard_only | file_crypto_only | file_offer_only | file_live_only):
            selected.add("file-progress")
        if relevant & (file_shard_only | file_placement_only | file_upload_only | file_receipt_only | file_import_only | file_progress_only | file_crypto_only | file_spool_only | file_offer_only | file_live_only | file_failover_only | file_refusal_only | file_transit_only):
            selected.add("file-offline")
        if relevant & (file_crypto_only | file_spool_only | file_offer_only | file_live_only):
            selected.add("file-images")
        return selected
    return {"core", "typing", "file-crypto", "file-spool", "file-offers", "file-live", "file-transit", "file-refusal", "file-failover", "file-lifecycle", "file-shard", "file-placement", "file-upload", "file-receipt", "file-import", "file-progress", "file-offline", "file-images", "vault", "backup", "backup-snapshot", "backup-restore", "backup-schedule", "backup-cli", "history-search", "history-export", "notifications", "profile", "profile-network", "directory", "privacy", "conversations", "message-copy", "text-relay", "session-recovery", "storage-maintenance", "core-hardening"}


def main():
    parser = argparse.ArgumentParser(description="Sencentra pre-GTK checks")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--only", nargs="+", action="extend",
                           choices=("typing", "core", "file-crypto", "file-spool", "file-offers", "file-live", "file-transit", "file-refusal", "file-failover", "file-lifecycle", "file-shard", "file-placement", "file-upload", "file-receipt", "file-import", "file-progress", "file-offline", "file-images", "vault", "backup", "backup-snapshot", "backup-restore", "backup-schedule", "backup-cli", "history-search", "history-export", "notifications", "profile", "profile-network", "directory", "privacy", "conversations", "message-copy", "text-relay", "session-recovery", "storage-maintenance", "core-hardening"),
                           metavar="SUITE",
                           help="Run one or more focused suites: typing, core, file-crypto, file-spool, file-offers, file-live, file-transit, file-refusal, file-failover, file-lifecycle, file-shard, file-placement, file-upload, file-receipt, file-import, file-progress, file-offline, file-images, vault, backup, backup-snapshot, backup-restore, backup-schedule, backup-cli, history-search, history-export, notifications, profile, profile-network, directory, privacy, conversations, message-copy, text-relay, session-recovery, storage-maintenance, core-hardening")
    selection.add_argument("--changed-from", metavar="REF",
                           help="Select suites from changes since a known tested Git revision")
    selection.add_argument("--all", action="store_true", help="Run all regression suites")
    args = parser.parse_args()
    suites = set(args.only) if args.only else (
        select_suites(args.changed_from) if args.changed_from else {"core", "typing", "file-crypto", "file-spool", "file-offers", "file-live", "file-transit", "file-refusal", "file-failover", "file-lifecycle", "file-shard", "file-placement", "file-upload", "file-receipt", "file-import", "file-progress", "file-offline", "file-images", "vault", "backup", "backup-snapshot", "backup-restore", "backup-schedule", "backup-cli", "history-search", "history-export", "notifications", "profile", "profile-network", "directory", "privacy", "conversations", "message-copy", "text-relay", "session-recovery", "storage-maintenance", "core-hardening"})
    print("Selected suites: " + (", ".join(sorted(suites)) or "none (documentation only)"), flush=True)
    if not suites:
        return
    with tempfile.TemporaryDirectory(prefix="sencentra-audit-build-") as directory:
        build = pathlib.Path(directory).resolve()
        deps_file = build / "audit-classpath.txt"
        subprocess.run(["mvn", "-B", "-Dsencentra.build.directory=" + str(build),
                        "test-compile", "dependency:build-classpath",
                        "-Dmdep.outputFile=" + str(deps_file)], cwd=ROOT, check=True)
        deps = deps_file.read_text(encoding="utf-8").strip()
        classpath = os.pathsep.join([str(build / "classes"), str(build / "test-classes"), deps])
        run_suites(suites, classpath)


def run_suites(suites, classpath):
    if "core-hardening" in suites:
        for check in ("io.github.q7nm.sencentra.network.transport.TransportHardeningCheck",
                      "io.github.q7nm.sencentra.routing.RouteValidationCheck",
                      "io.github.q7nm.sencentra.network.transport.netty.NettyFrameCheck",
                      "io.github.q7nm.sencentra.network.transport.netty.NetworkInputFuzzCheck",
                      "io.github.q7nm.sencentra.network.transport.netty.NettyConnectionCheck",
                      "io.github.q7nm.sencentra.network.transport.netty.NettyTransportCheck",
                      "io.github.q7nm.sencentra.network.transport.netty.NettyEdgeCheck",
                      "io.github.q7nm.sencentra.network.transport.ConnectionAdmissionCheck",
                      "io.github.q7nm.sencentra.app.CoreConcurrencyCheck",
                      "io.github.q7nm.sencentra.concurrent.ShutdownWaitCheck",
                      "io.github.q7nm.sencentra.CryptoAdversarialCheck",
                      "io.github.q7nm.sencentra.security.session.SessionLifecycleCheck",
                      "io.github.q7nm.sencentra.security.session.SessionCollisionCheck",
                      "io.github.q7nm.sencentra.PeerExchangeSnapshotCheck"):
            subprocess.run([*JAVA,"-cp",classpath,check],cwd=ROOT,check=True)
    if "storage-maintenance" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.StorageMaintenanceCheck"],cwd=ROOT,check=True)
    if "session-recovery" in suites:
        subprocess.run([*JAVA, "-cp", classpath,
                        "io.github.q7nm.sencentra.messaging.SessionRecoveryCheck"], cwd=ROOT, check=True)
        run_session_recovery(classpath)
    if "text-relay" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.TextRelayCheck"],cwd=ROOT,check=True)
        run_text_relay(classpath)
    if "message-copy" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.MessageCopyCheck"],cwd=ROOT,check=True)
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.gui.chat.MessageTextCheck"],cwd=ROOT,check=True)
    if "conversations" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.storage.messaging.ReplayStorageCheck"],cwd=ROOT,check=True)
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.ConversationManagementCheck"],cwd=ROOT,check=True)
    if "privacy" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.PrivacyCheck"],cwd=ROOT,check=True)
    if "directory" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.DirectoryCheck"],cwd=ROOT,check=True)
    if "profile-network" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.ProfileWireCheck"],cwd=ROOT,check=True)
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.network.dispatch.ProfileTrafficCheck"],cwd=ROOT,check=True)
        run_profile_network(classpath)
    if "profile" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.ProfileCheck"],cwd=ROOT,check=True)
    if "notifications" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.app.notifications.NotificationCheck"],cwd=ROOT,check=True)
    if "history-export" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.HistoryExportCheck"],cwd=ROOT,check=True)
    if "history-search" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.HistorySearchCheck"],cwd=ROOT,check=True)
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.gui.chat.HistoryLayoutCheck"],cwd=ROOT,check=True)
    if "backup-cli" in suites:
        run_backup_cli(classpath)
    if "backup-schedule" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.backup.BackupScheduleCheck"],cwd=ROOT,check=True)
    if "backup-restore" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.BackupRestoreCheck"],cwd=ROOT,check=True)
    if "backup-snapshot" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.BackupSnapshotCheck"],cwd=ROOT,check=True)
    if "backup" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.BackupArchiveCheck"],cwd=ROOT,check=True)
    if "vault" in suites:
        subprocess.run([*JAVA,"-cp",classpath,"io.github.q7nm.sencentra.VaultPasswordCheck"],cwd=ROOT,check=True)
        with tempfile.TemporaryDirectory(prefix="sencentra-profile-access-") as directory:
            root = pathlib.Path(directory).resolve()
            env = dict(os.environ, XDG_DATA_HOME=str(root / "data"), XDG_CONFIG_HOME=str(root / "config"),
                       LOCALAPPDATA=str(root / "data"), APPDATA=str(root / "config"))
            if sys.platform == "win32":
                profile_path = root / "data" / "sencentra"
            elif sys.platform == "darwin":
                profile_path = root / "Library" / "Application Support" / "sencentra"
            else:
                profile_path = root / "data" / "sencentra"
            subprocess.run([*JAVA, "-Duser.home=" + str(root), "-cp", classpath,
                            "io.github.q7nm.sencentra.app.ProfileAccessCheck", str(profile_path)],
                           cwd=ROOT, env=env, check=True)
        run_vault_password(classpath)
    if "core" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.PreGuiCheck"],
                       cwd=ROOT, check=True)
        run_network(classpath)
    if "typing" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.TypingCheck"],
                       cwd=ROOT, check=True)
        run_typing(classpath)
    if "file-crypto" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileCryptoCheck"],
                       cwd=ROOT, check=True)

    if "file-images" in suites:
        subprocess.run([*JAVA, "-Djava.awt.headless=true", "-cp", classpath, "io.github.q7nm.sencentra.ImageCompressionCheck"],
                       cwd=ROOT, check=True)
        run_image_files(classpath)
        run_offline_image_history(classpath)

    if "file-spool" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileSpoolCheck"],
                       cwd=ROOT, check=True)
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileSpoolConcurrencyCheck"],
                       cwd=ROOT, check=True, timeout=180)
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.app.FileOperationQueueCheck"],
                       cwd=ROOT, check=True)

    if "file-offers" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileOfferCheck"],
                       cwd=ROOT, check=True)
        run_file_offers(classpath)
        run_attachment_history(classpath)

    if "file-transit" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.files.transit.FileTransitCheck"],
                       cwd=ROOT, check=True)

    if "file-refusal" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.files.transfer.FileRefusalCheck"],
                       cwd=ROOT, check=True)

    if "file-live" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileLiveCheck"],
                       cwd=ROOT, check=True)
        run_live_files(classpath)

    if "file-lifecycle" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileLifecycleCheck"],
                       cwd=ROOT, check=True)
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileExpiryCheck"],
                       cwd=ROOT, check=True)

    if "file-shard" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileShardCheck"],
                       cwd=ROOT, check=True)

    if "file-placement" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileShardPlacementCheck"],
                       cwd=ROOT, check=True)
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.files.offline.FilePlacementRetryCheck"],
                       cwd=ROOT, check=True)

    if "file-upload" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.network.relay.RelayProtocolCheck"],
                       cwd=ROOT, check=True)
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileShardUploadCheck"],
                       cwd=ROOT, check=True)

    if "file-receipt" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileShardReceiptCheck"],
                       cwd=ROOT, check=True)

    if "file-import" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileShardImportCheck"],
                       cwd=ROOT, check=True)

    if "file-progress" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileShardProgressCheck"],
                       cwd=ROOT, check=True)

    if "file-offline" in suites:
        run_offline_files(classpath)
        run_mixed_files(classpath)

    if "file-failover" in suites:
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.files.transfer.FileFailoverCheck"],
                       cwd=ROOT, check=True)
        run_file_failover(classpath)


if __name__ == "__main__":
    main()
