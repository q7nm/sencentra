import argparse
import hashlib
import json
import math
import os
import pathlib
import platform
import re
import sqlite3
import shutil
import statistics
import subprocess
import tempfile
import threading
import time
from contextlib import closing
from datetime import datetime

from benchmark_nodes import ROOT, Node, ports, wait


def command(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, stderr=subprocess.STDOUT).strip()


def poll(description, predicate, timeout=180):
    start = time.monotonic()
    while time.monotonic() - start < timeout:
        result = predicate()
        if result:
            return result
        time.sleep(0.02)
    raise RuntimeError("Timed out: " + description)


def query(node, sql, *args):
    with closing(sqlite3.connect(node.db, timeout=2)) as db:
        return db.execute(sql, args).fetchone()[0]


def received(node, sender):
    return query(node, "SELECT COUNT(*) FROM messages WHERE source_id=? AND control=0", sender.node_id)


def send_pair(a, b, count):
    results = []
    for i in range(count):
        targets = ((a, b), (b, a))
        pending = []
        for source, target in targets:
            before = received(target, source)
            start = time.monotonic()
            source.command("send " + target.node_id + " baseline-" + str(i))
            pending.append((source, target, before, start))
        while pending:
            source, target, before, start = pending.pop(0)
            if received(target, source) > before:
                results.append(round((time.monotonic() - start) * 1000, 3))
            else:
                if time.monotonic() - start > 180:
                    raise RuntimeError("Message delivery timed out")
                pending.append((source, target, before, start))
                time.sleep(0.02)
    return results


def describe(values):
    if not values:
        return None
    ordered = sorted(values)
    return {"count": len(values), "median_ms": statistics.median(values),
            "p95_ms": ordered[math.ceil(0.95 * len(values)) - 1], "max_ms": max(values),
            "samples_ms": values}


def duration_ms(value):
    duration = re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(\d+(?:\.\d+)?)?S?", value)
    if duration is None:
        raise RuntimeError("Unexpected JFR duration: " + value)
    hours, minutes, seconds = duration.groups()
    return 1000 * (3600 * int(hours or 0) + 60 * int(minutes or 0) + float(seconds or 0))


def operation_recording(recording, accept_wall, delivery_wall):
    raw = json.loads(command("jfr", "print", "--json", "--events",
                             "sencentra.SQLiteOperation", str(recording)))
    groups = {"whole_recording": {}, "accept_to_observed_delivery": {}}
    for event in raw["recording"]["events"]:
        value = event["values"]
        operation = value["operation"]
        if not operation:
            continue
        elapsed = duration_ms(value["duration"])
        groups["whole_recording"].setdefault(operation, []).append(elapsed)
        start = datetime.fromisoformat(value["startTime"]).timestamp()
        if accept_wall <= start and start + elapsed / 1000 <= delivery_wall:
            groups["accept_to_observed_delivery"].setdefault(operation, []).append(elapsed)
    result = {}
    for phase, operations in groups.items():
        result[phase] = {}
        for name, durations in sorted(operations.items()):
            stats = describe(durations)
            del stats["samples_ms"]
            stats["total_ms"] = sum(durations)
            result[phase][name] = stats
    return result


def sqlite_recording(recording, elapsed):
    raw = json.loads(command("jfr", "print", "--json", "--events",
                             "sencentra.SQLiteConnection", str(recording)))
    values = [event["values"] for event in raw["recording"]["events"]]
    if not values:
        raise RuntimeError("No SQLite connection events in " + str(recording))
    durations = []
    for value in values:
        duration = re.fullmatch(r"PT(?:(\d+)H)?(?:(\d+)M)?(\d+(?:\.\d+)?)?S?", value["duration"])
        if duration is None:
            raise RuntimeError("Unexpected JFR duration: " + value["duration"])
        hours, minutes, seconds = duration.groups()
        durations.append(1000 * (3600 * int(hours or 0) + 60 * int(minutes or 0) + float(seconds or 0)))
    stats = describe(durations)
    del stats["samples_ms"]
    return {"recording_wall_seconds_approx": elapsed, "opens_per_second_approx": len(values) / elapsed,
            "successful": sum(value["successful"] for value in values),
            "failed": sum(not value["successful"] for value in values), "setup_duration": stats}


def process_sample(node):
    root = pathlib.Path("/proc") / str(node.process.pid)
    stat = (root / "stat").read_text().rsplit(")", 1)[1].split()
    status = {}
    for line in (root / "status").read_text().splitlines():
        key, _, value = line.partition(":")
        if key in ("VmRSS", "Threads"):
            status[key] = int(value.split()[0])
    return {"t": time.monotonic(), "cpu_seconds": (int(stat[11]) + int(stat[12])) / os.sysconf("SC_CLK_TCK"),
            "rss_kib": status["VmRSS"], "threads": status["Threads"]}


def sample_processes(nodes, samples, stop, errors):
    try:
        while not stop.is_set():
            for node in nodes:
                samples[node.name].append(process_sample(node))
            stop.wait(1)
    except Exception as error:
        errors.append(str(error))
        stop.set()


def summarize_process(samples):
    if len(samples) < 2:
        return {"samples": samples}
    first, last = samples[0], samples[-1]
    return {"mean_cpu_percent_one_core": 100 * (last["cpu_seconds"] - first["cpu_seconds"]) /
            (last["t"] - first["t"]), "peak_sampled_rss_kib": max(s["rss_kib"] for s in samples),
            "peak_sampled_threads": max(s["threads"] for s in samples), "samples": samples}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def scenario(root, output, classpath, args):
    if args.topology == "relay":
        a, r, b = [Node(root, name, port, classpath, advertised_host=host)
                   for name, port, host in zip(("sender", "relay", "recipient"), ports(3),
                                               ("127.0.0.2", "127.0.0.1", "127.0.0.2"))]
        nodes = (a, r, b)
    else:
        a, b = [Node(root, name, port, classpath)
                for name, port in zip(("sender", "recipient"), ports(2))]
        nodes = (a, b)
    stop = threading.Event()
    sampler = None
    samples = {node.name: [] for node in nodes}
    errors = []
    recordings = []
    recording_starts = {}
    sqlite_metrics = {}
    operation_metrics = {}
    relay_refusals = {}
    observation_stop = threading.Event()
    observer = None
    try:
        for node in nodes:
            node.start()
        if args.topology == "relay":
            r.command("relay-limit " + str(args.relay_limit_mib))
            wait("relay file policy", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='max_relay_file_bytes'")
                == str(args.relay_limit_mib * 1024 * 1024))
            r.command("relay-rate " + str(args.relay_rate_kib))
            wait("relay forwarding rate", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='file_relay_bytes_per_second'")
                == str(args.relay_rate_kib * 1024))
            a.command("relay-send-rate " + str(args.relay_send_rate_kib))
            wait("sender relay rate", lambda: a.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_send_bytes_per_second'")
                == str(args.relay_send_rate_kib * 1024))
            r.command("storage-limit 0 0")
            wait("relay storage disabled", lambda: r.scalar(
                "SELECT setting_value FROM settings WHERE setting_key='relay_storage_limits'") == "0:0")
            a.command("connect 127.0.0.1 " + str(r.port))
            b.command("connect 127.0.0.1 " + str(r.port))
        else:
            a.command("connect 127.0.0.1 " + str(b.port))
        for source, target in ((a, b), (b, a)):
            wait("peer key", lambda: source.scalar(
                "SELECT COUNT(*) FROM offline_peer_keys WHERE node_id=?", target.node_id) == 1)
            if args.topology == "relay":
                wait("relay-only advertised address", lambda: source.rows(
                    "SELECT DISTINCT host,port FROM peer_addresses WHERE node_id=?", target.node_id)
                    == [(target.advertised_host, target.port)])
        send_pair(a, b, args.history // 2)
        for node in nodes:
            pid = str(node.process.pid)
            command("jcmd", pid, "JFR.start", "name=baseline", "settings=profile",
                    "+sencentra.SQLiteConnection#enabled=true", "+sencentra.SQLiteConnection#threshold=0ns",
                    "+sencentra.SQLiteOperation#enabled=true", "+sencentra.SQLiteOperation#threshold=0ns",
                    "+sencentra.FileRelayRefusal#enabled=true", "+sencentra.FileRelayWindowSend#enabled=true",
                    "+sencentra.FileRelayRateChange#enabled=true")
            recordings.append(node)
            recording_starts[node.name] = time.monotonic()
        sampler = threading.Thread(target=sample_processes, args=(nodes, samples, stop, errors))
        sampler.start()
        time.sleep(args.idle_seconds)
        baseline = send_pair(a, b, args.pairs)
        source = root / "payload.bin"
        with source.open("wb") as stream:
            for _ in range(args.file_mib):
                stream.write(os.urandom(1024 * 1024))
        start = time.monotonic()
        a.command("file-offer " + b.node_id + " " + str(source))
        transfer = poll("offer", lambda: a.scalar("SELECT transfer_id FROM file_offers"))
        poll("offer pending", lambda: b.scalar(
            "SELECT state FROM file_offers WHERE transfer_id=?", transfer) == "PENDING")
        preparation = time.monotonic() - start

        observed = {}
        progress = []
        observation_errors = []
        done = threading.Event()

        def observe():
            previous = None
            try:
                while not observation_stop.is_set():
                    with closing(sqlite3.connect(a.db, timeout=2)) as db:
                        row = db.execute(
                            "SELECT next_chunk,delivered,next_attempt_at FROM file_offers WHERE transfer_id=?",
                            (transfer,)).fetchone()
                    now = time.monotonic()
                    if row is not None and row != previous:
                        progress.append({"seconds_after_accept": now - accepted,
                                         "next_chunk": row[0], "delivered": bool(row[1]),
                                         "next_attempt_at": row[2]})
                        previous = row
                    if row is not None and row[1] == 1:
                        observed["monotonic"] = now
                        observed["wall"] = time.time()
                        return
                    if now - accepted >= args.file_timeout:
                        raise RuntimeError("File delivery timed out")
                    observation_stop.wait(0.02)
            except Exception as error:
                observation_errors.append(str(error))
            finally:
                done.set()

        accept_wall = time.time()
        accepted = time.monotonic()
        b.command("file-accept " + transfer)
        observer = threading.Thread(target=observe)
        observer.start()
        active = []
        ambiguous = []
        for _ in range(args.pairs):
            if done.is_set():
                break
            values = send_pair(a, b, 1)
            if done.is_set():
                ambiguous.extend(values)
                break
            active.extend(values)
        observer.join()
        if observation_errors or not observed:
            failure = {"topology": args.topology, "file_mib": args.file_mib,
                       "relay_limit_mib": args.relay_limit_mib if args.topology == "relay" else None,
                       "elapsed_seconds": time.monotonic() - accepted, "errors": observation_errors,
                       "progress_observed": progress, "sha256_verified": False}
            (output / "failure.json").write_text(json.dumps(failure, indent=2) + "\n")
            raise RuntimeError("Delivery observation failed: " + "; ".join(observation_errors))
        transfer_seconds = observed["monotonic"] - accepted
        poll("recipient verified", lambda: b.scalar(
            "SELECT delivered FROM file_offers WHERE transfer_id=?", transfer) == 1)
        export = root / "export.bin"
        b.command("file-save " + transfer + " " + str(export))
        poll("export", lambda: b.scalar("SELECT exported_at FROM file_spools WHERE transfer_id=?", transfer))
        if digest(export) != digest(source):
            raise RuntimeError("Export digest mismatch")
        stop.set()
        sampler.join()
        if errors:
            raise RuntimeError("Process sampling failed: " + "; ".join(errors))
        for node in nodes:
            pid = str(node.process.pid)
            (output / (node.name + ".heap.txt")).write_text(command("jcmd", pid, "GC.heap_info") + "\n")
            recording = output / (node.name + ".jfr")
            command("jcmd", pid, "JFR.stop", "name=baseline", "filename=" + str(recording))
            recordings.remove(node)
            elapsed = time.monotonic() - recording_starts[node.name]
            (output / (node.name + ".jfr-summary.txt")).write_text(command("jfr", "summary", str(recording)) + "\n")
            sqlite_metrics[node.name] = sqlite_recording(recording, elapsed)
            operation_metrics[node.name] = operation_recording(recording, accept_wall, observed["wall"])
            raw_refusals = json.loads(command("jfr", "print", "--json", "--events",
                                               "sencentra.FileRelayRefusal", str(recording)))
            counts = {}
            for event in raw_refusals["recording"]["events"]:
                reason = event["values"]["reason"]
                counts[reason] = counts.get(reason, 0) + 1
            relay_refusals[node.name] = counts
        window_events = json.loads(command("jfr", "print", "--json", "--events",
                                           "sencentra.FileRelayWindowSend", str(output / (a.name + ".jfr"))))
        pending_counts = [event["values"]["pendingAttempts"] for event in window_events["recording"]["events"]]
        window_evidence = {"sends": len(pending_counts), "max_pending_attempts": max(pending_counts, default=0),
                           "sends_with_multiple_pending": sum(count > 1 for count in pending_counts)}
        rate_events = json.loads(command("jfr", "print", "--json", "--events",
                                         "sencentra.FileRelayRateChange", str(output / (a.name + ".jfr"))))
        rate_changes = [{"time": event["values"]["startTime"], "reason": event["values"]["reason"],
                         "effective_bytes_per_second": event["values"]["effectiveRate"]}
                        for event in rate_events["recording"]["events"]]
        effective_rates = [event["values"]["effectiveRate"] for event in window_events["recording"]["events"]]
        sender_ops = operation_metrics[a.name]["whole_recording"]
        recipient_ops = operation_metrics[b.name]["whole_recording"]
        direct_count = sender_ops.get("FileProgressStorage.acknowledgeDirect", {}).get("count", 0)
        ack_count = sender_ops.get("FileProgressStorage.acknowledge", {}).get("count", 0)
        relay_ack_count = sender_ops.get("FileProgressStorage.acknowledgeRelayed", {}).get("count", 0)
        direct_batches = recipient_ops.get("FileSpool.appendDirectBatch", {}).get("count", 0)
        single_appends = recipient_ops.get("FileSpool.append", {}).get("count", 0)
        if args.topology == "direct" and not (direct_count and direct_batches):
            raise RuntimeError("No direct data/acknowledgement evidence")
        if args.topology == "relay" and (direct_count or direct_batches or not relay_ack_count or not single_appends):
            raise RuntimeError("Unexpected or missing relayed data/acknowledgement evidence")
        return {"topology": args.topology,
                "relay_limit_mib": args.relay_limit_mib if args.topology == "relay" else None,
                "relay_rate_kib": args.relay_rate_kib if args.topology == "relay" else None,
                "relay_send_rate_kib": args.relay_send_rate_kib if args.topology == "relay" else None,
                "path_evidence": {"direct_ack_calls": direct_count, "ack_calls": ack_count,
                                  "relay_ack_calls": relay_ack_count,
                                  "direct_append_batches": direct_batches, "single_append_calls": single_appends},
                "history_requested_total": args.history, "baseline_messages": describe(baseline),
                "messages_before_file_completion_observed": describe(active),
                "messages_straddling_completion": describe(ambiguous),
                "file": {"bytes": source.stat().st_size, "offer_to_pending_seconds": preparation,
                         "accept_to_observed_delivery_seconds": transfer_seconds,
                         "effective_mib_per_second": args.file_mib / transfer_seconds, "sha256_verified": True,
                         "progress_observed": progress},
                "sqlite_connection_setup": sqlite_metrics, "sqlite_operations": operation_metrics,
                "accepted_relay_refusals": relay_refusals,
                "relay_window": window_evidence,
                "relay_adaptation": {"changes": rate_changes,
                                     "min_send_bytes_per_second": min(effective_rates, default=None),
                                     "max_send_bytes_per_second": max(effective_rates, default=None)},
                "processes": {name: summarize_process(rows) for name, rows in samples.items()}}
    finally:
        observation_stop.set()
        if observer is not None:
            observer.join()
        stop.set()
        if sampler is not None:
            sampler.join()
        for node in recordings:
            try:
                command("jcmd", str(node.process.pid), "JFR.stop", "name=baseline",
                        "filename=" + str(output / (node.name + ".partial.jfr")))
            except (OSError, subprocess.SubprocessError) as error:
                print("JFR cleanup:", error)
        for node in nodes:
            try:
                if node.log.exists():
                    shutil.copyfile(node.log, output / (node.name + ".log"))
            finally:
                try:
                    node.stop()
                except Exception as error:
                    print("Node cleanup:", error)


def main():
    parser = argparse.ArgumentParser(description="Linux Sencentra loopback performance baseline")
    parser.add_argument("--output", type=pathlib.Path, required=True)
    parser.add_argument("--history", type=int, default=100)
    parser.add_argument("--pairs", type=int, default=20)
    parser.add_argument("--file-mib", type=int, default=16)
    parser.add_argument("--topology", choices=("direct", "relay"), default="relay")
    parser.add_argument("--matrix", action="store_true", help="Run both topologies at 16, 64 and 256 MiB")
    parser.add_argument("--file-timeout", type=int, default=600)
    parser.add_argument("--relay-rate-kib", type=int, default=4096)
    parser.add_argument("--relay-send-rate-kib", type=int, default=3584)
    parser.add_argument("--exercise-relay-rate-feedback", action="store_true",
                        help="Allow isolated sender rate above relay rate to exercise congestion feedback")
    parser.add_argument("--relay-limit-mib", type=int, default=256,
                        help="File policy of the isolated benchmark relay, not the application default")
    parser.add_argument("--idle-seconds", type=int, default=10)
    parser.add_argument("--repeat", type=int, default=3)
    args = parser.parse_args()
    if platform.system() != "Linux":
        parser.error("Linux /proc is required")
    if args.history < 2 or args.history % 2 or args.pairs < 1 or not 1 <= args.file_mib <= 256 \
            or args.idle_seconds < 2 or args.repeat < 1 or args.file_timeout < 1:
        parser.error("Invalid workload (history must be positive and even; file 1-256 MiB)")
    if not 1024 <= args.relay_rate_kib <= 16384 or not 1024 <= args.relay_send_rate_kib <= 16384:
        parser.error("Relay rates must be 1024-16384 KiB/s")
    if args.relay_send_rate_kib > args.relay_rate_kib and not args.exercise_relay_rate_feedback:
        parser.error("Sender relay rate must not exceed the benchmark forwarding rate")
    if not 1 <= args.relay_limit_mib <= 1024:
        parser.error("Relay limit must be 1-1024 MiB")
    required_relay_mib = 256 if args.matrix else args.file_mib if args.topology == "relay" else 0
    if args.relay_limit_mib < required_relay_mib:
        parser.error("Benchmark file exceeds the configured relay file policy")
    for tool in ("git", "mvn", "java", "jcmd", "jfr"):
        if shutil.which(tool) is None:
            parser.error("Missing " + tool)
    args.output = args.output.resolve()
    args.output.mkdir(parents=True, exist_ok=False)
    metadata = {"revision": command("git", "rev-parse", "HEAD"), "git_status": command("git", "status", "--porcelain"),
                "java": command("java", "-version"), "maven": command("mvn", "-version"),
                "platform": platform.platform(), "cpu_count": os.cpu_count(),
                "settings": {key: value for key, value in vars(args).items() if key != "output"},
                "notes": "Loopback CLI; poll-observed SQLite receipt and file completion; polling and JFR add overhead. "
                         "Storage operation events include non-SQL work and may overlap; BEGIN IMMEDIATE events measure "
                         "statement wall time including contention. Phase filtering uses wall timestamps. "
                         "No GUI or production performance claims."}
    (args.output / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
    with tempfile.TemporaryDirectory(prefix="sencentra-baseline-build-") as directory:
        build = pathlib.Path(directory)
        deps = build / "classpath.txt"
        subprocess.run(["mvn", "-B", "-Dsencentra.build.directory=" + str(build), "test-compile",
                        "dependency:build-classpath", "-Dmdep.outputFile=" + str(deps)], cwd=ROOT, check=True)
        classpath = os.pathsep.join((str(build / "classes"), str(build / "test-classes"), deps.read_text().strip()))
        cases = ([(topology, size) for topology in ("direct", "relay") for size in (16, 64, 256)]
                 if args.matrix else [(args.topology, args.file_mib)])
        for topology, size in cases:
            case = argparse.Namespace(**vars(args))
            case.topology = topology
            case.file_mib = size
            case_output = args.output / (topology + "-" + str(size) + "mib") if args.matrix else args.output
            case_output.mkdir(exist_ok=True)
            for i in range(args.repeat):
                output = case_output / ("run-" + str(i + 1))
                output.mkdir()
                with tempfile.TemporaryDirectory(prefix="sencentra-baseline-profile-") as profile:
                    result = scenario(pathlib.Path(profile), output, classpath, case)
                (output / "metrics.json").write_text(json.dumps(result, indent=2) + "\n")
                print("Recorded", output, flush=True)


if __name__ == "__main__":
    main()
