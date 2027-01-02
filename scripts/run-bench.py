#!/usr/bin/env -S nix shell nixpkgs#python311 --command python3
"""
Builds and runs benchmarks as configured in bench.toml.

    scripts/run-bench.py [-f FILE] [-p PROFILE] [-v]

    -f FILE     configuration (default: bench.toml next to this script)
    -p PROFILE  profile to run (default: "default")
    -v          print the plan, one line per simulation, then run it

Run it inside the Chipyard nix shell: make, cmake and Verilator come from there, Python 3.11
from the nix shell in the first line.

Steps: configures and builds the benchmark binaries, builds the simulator of every setup used
(the first alone, because it may rebuild Chipyard's Scala jar, then the others in parallel),
then runs every simulation, as many at once as machine.threads allows. Exit code 0 only if
everything passed.

Output in <machine.results>/<date>-<time>:
    <bench>.<setup>.log      the run's output: printf, [BENCH] records, errors
    <bench>.<setup>.out      verbose setups only: everything the RTL prints (instruction trace, [TLX])
    <bench>.<setup>.tlx.out  verbose TLLog setups only: the [TLX] records without the prefix
    results.jsonl            the [BENCH] records of all runs, each with the setup's name and config
    build-*.log              build output
"""

import argparse
import datetime
import json
import os
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import tomllib
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SIMDIR = ROOT / "sims" / "verilator"
TESTDIR = ROOT / "tests"
BUILDDIR = TESTDIR / "build"
TB_PER_CHIP_CYCLE = 2

ERROR_LINE = re.compile(r'\*\*\* FAILED|assert|%Error|error|"result":"fail"|not found|No rule|timeout', re.I)

running = []
SPINNER = "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏"


class Live:
    """Finished lines, and below them, on a terminal, one line per running job, redrawn in place."""

    def __init__(self):
        self.tty = sys.stdout.isatty()
        self.shown = 0

    def clear(self):
        if self.shown:
            sys.stdout.write(f"\x1b[{self.shown}A\r\x1b[J")
            self.shown = 0

    def print(self, line):
        self.clear()
        print(line, flush=True)

    def show(self, lines):
        if not self.tty:
            return
        self.clear()
        width = shutil.get_terminal_size().columns - 1
        sys.stdout.write("".join(line[:width] + "\n" for line in lines))
        sys.stdout.flush()
        self.shown = len(lines)


live = Live()


def running_line(name, t0):
    spin = SPINNER[int(time.time() * 10) % len(SPINNER)]
    return f"{spin}      {name} {fmt_time(time.time() - t0)}"


def wait(p, name):
    t0 = time.time()
    while p.poll() is None:
        live.show([running_line(name, t0)])
        time.sleep(0.1)


def fmt_time(seconds):
    return f"{int(seconds) // 60}m{int(seconds) % 60:02d}s"


def show_error(log):
    lines = log.read_text(errors="replace").splitlines() if log.exists() else []
    for line in [l for l in lines if ERROR_LINE.search(l)][-15:] or lines[-20:]:
        print("    " + line)
    print(f"    full log: {log}")


def start(cmd, log):
    with open(log, "a") as f:
        p = subprocess.Popen(cmd, stdout=f, stderr=subprocess.STDOUT, start_new_session=True)
    running.append(p)
    return p


def finish(p):
    running.remove(p)
    return p.returncode == 0


class Run:
    def __init__(self, bench, family, setup, conf):
        s = conf["setup"][setup]
        self.bench, self.setup = bench, setup
        self.config, self.binary, self.threads = s["config"], s["binary"], s["threads"]
        self.verbose = s.get("verbose", False)
        self.max_cycles = setting(conf, "max_cycles", family)
        self.sim_flags = setting(conf, "sim_flags", family)
        self.elf = BUILDDIR / f"{bench}.{self.binary}.riscv"
        self.log = OUT / f"{bench}.{setup}.log"


def setting(conf, key, family):
    """The chosen profile, then the benchmark's table, then profile.default."""
    profile, default = conf["chosen"], conf["profile"]["default"]
    if profile is not default and key in profile:
        return profile[key]
    return conf.get("bench", {}).get(family, {}).get(key, default[key])


def plan(conf):
    """Profile benchmarks -> runs; a benchmark built in parts becomes its parts."""
    listed = [line.split() for line in (BUILDDIR / "numa-benches.txt").read_text().splitlines()]
    runs = []
    for name in setting(conf, "benchmarks", None):
        targets = [(f, t) for f, t in listed if f == name] or [(f, t) for f, t in listed if t == name]
        if not targets:
            sys.exit(f"unknown benchmark '{name}': not in tests/CMakeLists.txt")
        for family, target in targets:
            for setup in setting(conf, "setups", family):
                if setup not in conf["setup"]:
                    sys.exit(f"unknown setup '{setup}'")
                runs.append(Run(target, family, setup, conf))
    return runs


def build_binaries(runs, jobs):
    log = OUT / "build-binaries.log"
    targets = sorted({f"{r.bench}.{r.binary}" for r in runs})
    p = start(["cmake", "--build", str(BUILDDIR), "-j", str(jobs), "--target", *targets], log)
    wait(p, "building binaries")
    if not finish(p):
        live.print("FAIL   building binaries")
        show_error(log)
        sys.exit(1)
    live.print("built  binaries: " + " ".join(targets))


def build_simulators(runs, jobs):
    threads = {}
    for r in runs:
        threads.setdefault(r.config, r.threads)

    def begin(config):
        stamp = SIMDIR / f".verilator-threads-{config}"
        flags = f"--threads {threads[config]} --threads-dpi none"
        if (stamp.read_text().strip() if stamp.exists() else "") != flags:
            long = f"chipyard.harness.TestHarness.{config}"
            shutil.rmtree(SIMDIR / "generated-src" / long / long, ignore_errors=True)
            (SIMDIR / f"simulator-chipyard.harness-{config}").unlink(missing_ok=True)
        log = OUT / f"build-{config}.log"
        cmd = ["make", "-C", str(SIMDIR), "--no-print-directory", f"CONFIG={config}",
               f"RUNTIME_THREADS={flags}", f"-j{jobs}"]
        return start(cmd, log), stamp, log, time.time()

    def end(config, p, stamp, log, t0):
        if not finish(p):
            live.print(f"FAIL   building {config}")
            show_error(log)
            return False
        stamp.write_text(f"--threads {threads[config]} --threads-dpi none\n")
        live.print(f"built  {config}, {threads[config]} thread(s) ({fmt_time(time.time() - t0)})")
        return True

    configs = list(threads)
    first = begin(configs[0])
    wait(first[0], f"building {configs[0]}")
    ok = end(configs[0], *first)
    builds = {c: begin(c) for c in configs[1:]} if ok else {}
    while builds:
        live.show([running_line(f"building {c}", b[3]) for c, b in builds.items()])
        time.sleep(0.1)
        for c, b in list(builds.items()):
            if b[0].poll() is not None:
                ok = end(c, *builds.pop(c)) and ok
    if not ok:
        sys.exit(1)


def wait_closed(path, timeout=60):
    """run-binary leaves spike-dasm writing the .out after make returns."""
    path = str(path.resolve())
    for _ in range(int(timeout / 0.5)):
        busy = False
        for pid in filter(str.isdigit, os.listdir("/proc")):
            try:
                fds = os.listdir(f"/proc/{pid}/fd")
                busy = any(os.readlink(f"/proc/{pid}/fd/{fd}") == path for fd in fds)
            except OSError:
                continue
            if busy:
                break
        if not busy:
            return
        time.sleep(0.5)


def start_run(r):
    target = "run-binary" if r.verbose else "run-binary-fast"
    r.cwd = Path(tempfile.mkdtemp(prefix=f".{r.bench}.{r.setup}.", dir=OUT))
    cmd = ["make", "-C", str(SIMDIR), "--no-print-directory", f"CONFIG={r.config}",
           f"NUMA_PREFIX=env -C {r.cwd}",
           "BREAK_SIM_PREREQ=1", "LOADMEM=1", f"TIMEOUT_CYCLES={r.max_cycles * TB_PER_CHIP_CYCLE}",
           "EXTRA_SIM_FLAGS=" + " ".join(r.sim_flags), f"BINARY={r.elf}", target]
    r.t0 = time.time()
    r.proc = start(cmd, r.log)


def end_run(r):
    shutil.rmtree(r.cwd, ignore_errors=True)
    text = r.log.read_text(errors="replace")
    r.ok = finish(r.proc) and '"result":"pass"' in text
    if r.verbose:
        rtl = SIMDIR / "output" / f"chipyard.harness.TestHarness.{r.config}" / f"{r.elf.stem}.out"
        if rtl.exists():
            out = OUT / f"{r.bench}.{r.setup}.out"
            shutil.move(rtl, out)
            wait_closed(out)
            tlx = OUT / f"{r.bench}.{r.setup}.tlx.out"
            with open(out, errors="replace") as src, open(tlx, "w") as dst:
                for line in src:
                    if line.startswith("[TLX] "):
                        dst.write(line[6:])
            if tlx.stat().st_size == 0:
                tlx.unlink()
    secs = time.time() - r.t0
    cycles = re.findall(r'"total_cycles":(\d+)', text)
    speed = f"{int(cycles[-1]) / 1e6:.1f}M cycles at {int(cycles[-1]) / secs / 1e3:.2f} kHz" if cycles else ""
    live.print(f"{'PASS' if r.ok else 'FAIL'}   {r.bench:<28} {r.setup:<8} {fmt_time(secs):<9} {speed}".rstrip())


def run_all(runs, budget):
    pending = sorted(runs, key=lambda r: -r.threads)
    active, free = [], budget
    while pending or active:
        for r in list(pending):
            if r.threads <= free or not active:
                pending.remove(r)
                start_run(r)
                active.append(r)
                free -= r.threads
        lines = [running_line(f"{r.bench:<28} {r.setup:<8}", r.t0) for r in active]
        if pending:
            lines.append(f"       {len(pending)} waiting")
        live.show(lines)
        time.sleep(0.1)
        for r in [r for r in active if r.proc.poll() is not None]:
            active.remove(r)
            free += r.threads
            end_run(r)
    live.clear()


def write_results(runs):
    path = OUT / "results.jsonl"
    with open(path, "w") as f:
        for r in runs:
            for m in re.finditer(r"\[BENCH\] (\{.*\})", r.log.read_text(errors="replace")):
                try:
                    rec = json.loads(m.group(1))
                except json.JSONDecodeError:
                    continue
                out = {}
                for k, v in rec.items():
                    out[k] = r.setup if k == "setup" else v
                    if k == "setup":
                        out["config"] = r.config
                f.write(json.dumps(out, separators=(",", ":")) + "\n")
    return path


def main():
    global OUT
    ap = argparse.ArgumentParser(usage="%(prog)s [-f FILE] [-p PROFILE] [-v]")
    ap.add_argument("-f", default=Path(__file__).resolve().parent / "bench.toml", type=Path)
    ap.add_argument("-p", default="default")
    ap.add_argument("-v", action="store_true")
    args = ap.parse_args()

    with open(args.f, "rb") as f:
        conf = tomllib.load(f)
    if args.p not in conf["profile"]:
        sys.exit(f"no profile '{args.p}' in {args.f}")
    conf["chosen"] = conf["profile"][args.p]
    machine = conf["machine"]
    OUT = ROOT / machine["results"] / datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    OUT.mkdir(parents=True)

    log = OUT / "build-binaries.log"
    p = start(["cmake", "-S", str(TESTDIR), "-B", str(BUILDDIR)], log)
    wait(p, "configuring tests/build")
    if not finish(p):
        live.print("FAIL   configuring tests/build")
        show_error(log)
        sys.exit(1)
    runs = plan(conf)
    live.clear()
    if args.v:
        for r in runs:
            flags = " " + " ".join(r.sim_flags) if r.sim_flags else ""
            print(f"{r.bench:<28} {r.setup:<10} {r.config:<28} {r.threads:>2} threads  "
                  f"{r.max_cycles / 1e6:.1f}M cycles{flags}")

    build_binaries(runs, machine["build_threads"])
    build_simulators(runs, machine["build_threads"])
    live.print(f"running {len(runs)} simulations, logs in {OUT}")
    run_all(runs, machine["threads"])

    results = write_results(runs)
    failed = [r for r in runs if not r.ok]
    if not failed:
        print(f"all {len(runs)} runs passed; results: {results}")
        return 0
    print(f"\n{len(failed)} of {len(runs)} runs failed:")
    for r in failed:
        print(f"== {r.bench} on {r.setup} ({r.config})")
        show_error(r.log)
    return 1


def stop(*_):
    raise KeyboardInterrupt


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, stop)
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        live.clear()
        print("interrupted")
        sys.exit(130)
    finally:
        for p in running:
            try:
                os.killpg(p.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass