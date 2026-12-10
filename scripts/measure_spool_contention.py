import argparse
import json
import os
import pathlib
import platform
import shutil
import subprocess
import sys
import tempfile

sys.dont_write_bytecode = True
from benchmark_nodes import JAVA, ROOT


def command(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, stderr=subprocess.STDOUT).strip()


def main():
    parser = argparse.ArgumentParser(description="Measure contention between independent FileSpool operations")
    parser.add_argument("--output", type=pathlib.Path, required=True)
    parser.add_argument("--file-mib", type=int, default=16)
    parser.add_argument("--repeat", type=int, default=3)
    args = parser.parse_args()
    if not 1 <= args.file_mib <= 64 or not 1 <= args.repeat <= 10:
        parser.error("Expected file size 1-64 MiB and repeats 1-10")
    for tool in ("git", "mvn", "java"):
        if shutil.which(tool) is None:
            parser.error("Missing " + tool)
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    metadata = {
        "revision": command("git", "rev-parse", "HEAD"),
        "git_status": command("git", "status", "--porcelain"),
        "java": command("java", "-version"),
        "maven": command("mvn", "-version"),
        "platform": platform.platform(),
        "cpu_count": os.cpu_count(),
        "file_mib": args.file_mib,
        "natural_repeats_per_pair": args.repeat,
        "controlled_hold_ms": 400,
        "notes": "Fresh SQLite fixture per sample; storage-level append, not accepted network offer. "
                 "Controlled gate is artificial and must not be pooled with natural samples. "
                 "ThreadMXBean blocked time includes all Java intrinsic monitors, not only FileSpool. "
                 "Absolute nanoTime values are only comparable within the same JVM."
    }
    (output / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    with tempfile.TemporaryDirectory(prefix="sencentra-spool-measure-") as directory:
        root = pathlib.Path(directory)
        build = root / "build"
        deps = build / "classpath.txt"
        subprocess.run(["mvn", "-B", "-Dsencentra.build.directory=" + str(build),
                        "test-compile", "dependency:build-classpath",
                        "-Dmdep.outputFile=" + str(deps)], cwd=ROOT, check=True)
        classpath = os.pathsep.join((str(build / "classes"), str(build / "test-classes"),
                                    deps.read_text(encoding="utf-8").strip()))
        profiles = root / "profiles"
        profiles.mkdir()
        subprocess.run([*JAVA, "-cp", classpath, "io.github.q7nm.sencentra.FileSpoolContentionMeasure",
                        str(profiles), str(output / "metrics.json"), str(args.file_mib), str(args.repeat)],
                       cwd=ROOT, check=True, timeout=1800)
    print("Recorded", output, flush=True)


if __name__ == "__main__":
    main()
