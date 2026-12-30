#!/usr/bin/env python3
"""Turn benchmark result files (JSON Lines) into one self-contained HTML report.

    python3 bench_report.py results.jsonl [more.jsonl ...]
                            [-o DIR/FILE.html] [--baseline single] [--title TEXT]

All benchmarks in all input files go into the same report. A benchmark can be
split into parts that ran as separate simulations (field "part"); it still gets
one section and one chart. Without -o the report is written to report.html next
to the first input file.

The input can also be a raw simulation log: text after "[BENCH] " is used, and
lines that are not records are ignored.

Exit code: 0 = report written (also with warnings or without any records),
2 = usage error, unreadable input file or unwritable output file.

Needs Python 3.8 or newer, standard library only.
"""

import argparse
import html
import json
import math
import os
import re
import sys
from datetime import datetime

# ---------------------------------------------------------------------------
# Benchmark table: the only place that knows benchmark names.
#
# To add a benchmark, add one entry. Keys:
#   match     names this entry applies to. "abc" is an exact name, "abc_*" is a
#             prefix. An exact match wins over a prefix, a longer prefix over a
#             shorter one.
#   kind      PER_OP    cycles / ops, lower is better
#             BANDWIDTH ops / cycles with ops in bytes, higher is better
#   unit      unit label, or a dict {phase: unit label}. Per-op labels have the
#             form "cycles per X"; the "ns per X" label is derived from them.
#   aliases   optional: older names that are reported as match[0]
#   phases    optional: fixed phase order. Other phases follow in order of
#             first appearance. Parts named like phases use the same order.
#   variants  optional: suffixes that split a phase "<phase>_<variant>". The
#             x axis then has one group per <phase>, and the variants are
#             told apart by the fill pattern (first solid, second hatched).
# ---------------------------------------------------------------------------

PER_OP = "per op"
BANDWIDTH = "bandwidth"

BENCHMARKS = [
    {
        "match": ["numa_rt_test"],
        "aliases": ["rt_test"],
        "kind": PER_OP,
        "unit": {
            "barrier": "cycles per barrier",
            "atomic_inc": "cycles per increment",
        },
        "phases": ["barrier", "atomic_inc"],
    },
    {
        "match": ["handoff"],
        "kind": PER_OP,
        "unit": "cycles per handoff",
        "phases": ["near", "far"],
    },
    {
        "match": ["stream", "stream_*"],
        "kind": BANDWIDTH,
        "unit": "bytes per cycle",
        "phases": ["copy", "scale", "add", "triad"],
        "variants": ["shared", "private"],
    },
]

# Used for every benchmark that is not in the table.
OTHER_BENCHMARK = {"match": [], "kind": PER_OP, "unit": "cycles per op"}

# ---------------------------------------------------------------------------
# Other settings
# ---------------------------------------------------------------------------

CLOCK_MHZ = 500
NS_PER_CYCLE = 1000 / CLOCK_MHZ  # 2 ns
GBPS_PER_BYTE_PER_CYCLE = CLOCK_MHZ / 1000  # 0.5 GB/s

# These setups come first and always get the first colors, so a setup has the
# same color in every report. Others follow in order of first appearance.
KNOWN_SETUPS = ["single", "numa", "cxl"]

# Checked for color-vision deficiency: the first three in every pairing, all
# eight between neighbors. With more than eight setups the colors repeat with
# an outline.
COLORS = ["#257de0", "#f47230", "#00b894", "#f2a600",
          "#ee7fac", "#008a17", "#6a4ce2", "#ec4647"]

INK = "#191919"
GRID = "#e4e4e4"
AXIS = "#a8a8a8"

PROG = "bench_report.py"
TAG = "[BENCH]"
MAX_COUNT = 2 ** 64  # counters are at most 64 bits wide
NONE = "\u2013"  # shown for a value that does not exist
STATUS_MARKS = {"pass": "\u2713", "fail": "\u2717", "missing": "\u26a0"}


def find_benchmark(name):
    """Return the BENCHMARKS entry for a benchmark name."""
    best, best_rank = OTHER_BENCHMARK, (0, 0)
    for entry in BENCHMARKS:
        for pattern in entry["match"]:
            if pattern == name:
                rank = (2, 0)
            elif pattern.endswith("*") and name.startswith(pattern[:-1]):
                rank = (1, len(pattern))
            else:
                continue
            if rank > best_rank:
                best, best_rank = entry, rank
    return best


def canonical_name(name):
    """Map an older benchmark name to the current one."""
    for entry in BENCHMARKS:
        if name in entry.get("aliases", ()):
            return entry["match"][0]
    return name


def split_phase(entry, phase):
    """Split a phase into (group, variant); variant is "" if there is none."""
    variants = entry.get("variants")
    if variants:
        for group in entry.get("phases", ()):
            if phase.startswith(group + "_") and len(phase) > len(group) + 1:
                return group, phase[len(group) + 1:]
        for variant in variants:
            if phase.endswith("_" + variant) and len(phase) > len(variant) + 1:
                return phase[:-len(variant) - 1], variant
    return phase, ""


def table_order(entry, names):
    """Sort phase names: those in the table first, the others in the given order."""
    split = [split_phase(entry, name) for name in names]
    groups = entry.get("phases", []) + [group for group, _ in split]
    variants = entry.get("variants", []) + [variant for _, variant in split]

    def key(name):
        group, variant = split_phase(entry, name)
        return groups.index(group), variants.index(variant)

    return sorted(names, key=key)


def unit_of(entry, phase):
    unit = entry["unit"]
    if isinstance(unit, dict):
        return unit.get(phase, OTHER_BENCHMARK["unit"])
    return unit


def ns_unit(unit):
    """"cycles per handoff" -> "ns per handoff"."""
    return re.sub(r"^cycles\b", "ns", unit) if unit.startswith("cycles") else "ns per op"


# ---------------------------------------------------------------------------
# Reading
# ---------------------------------------------------------------------------

class Phase:
    """One used phase record."""

    def __init__(self, name, setup, part, chips, cores, cycles, ops, source, seq):
        self.name = name
        self.setup = setup
        self.part = part  # None = no part
        self.chips = chips  # int or None
        self.cores = cores  # int or None
        self.cycles = cycles
        self.ops = ops  # 0 = not given
        self.source = source  # file:line
        self.seq = seq  # position among all records

    def summary(self):
        return "{:,} cycles, {}".format(
            self.cycles, "{:,} ops".format(self.ops) if self.ops else "ops not given")


class Result:
    """One used result record."""

    def __init__(self, passed, total_cycles, why, source, seq):
        self.passed = passed
        self.total_cycles = total_cycles  # int or None
        self.why = why  # text or ""
        self.source = source
        self.seq = seq

    def summary(self):
        text = "pass" if self.passed else "fail"
        if self.why:
            text += " ({})".format(self.why)
        if self.total_cycles is not None:
            text += ", {:,} total cycles".format(self.total_cycles)
        return text


class Run:
    """One benchmark on one setup, with all its parts."""

    def __init__(self):
        self.phases = {}  # phase name -> Phase
        self.results = {}  # part -> Result, or None if there is no result record.
        #                    The part is None for a benchmark that is not split.

    def is_split(self):
        return any(part is not None for part in self.results)

    def phases_of(self, part):
        return [phase for phase in self.phases.values() if phase.part == part]

    def result_is_stale(self, part):
        """True if phase records of the part follow its last result record."""
        result = self.results[part]
        return result is not None and any(
            phase.seq > result.seq for phase in self.phases_of(part))


class Benchmark:
    def __init__(self, name):
        self.name = name
        self.entry = find_benchmark(name)
        self.runs = {}  # setup -> Run
        self.first_seen = []  # phase names in order of first appearance

    def phase_order(self):
        """Phase names in display order."""
        return table_order(self.entry, self.first_seen)

    def part_order(self, setup):
        """Part names of a run in display order, None (no part) first."""
        parts = self.runs[setup].results
        named = table_order(self.entry, sorted(part for part in parts if part is not None))
        return ([None] if None in parts else []) + named

    def variant_order(self):
        order = list(self.entry.get("variants", []))
        for phase in self.first_seen:
            variant = split_phase(self.entry, phase)[1]
            if variant not in order:
                order.append(variant)
        return order


class Data:
    """Everything read from the input files."""

    def __init__(self):
        self.benchmarks = {}  # name -> Benchmark
        self.setups = []  # in order of first appearance
        self.used_count = 0  # valid records, including replaced ones
        self.skipped = []  # (source, reason, line text)
        self.replaced = []  # (bench, setup, old record, dict and key of the used record)
        self.remarks = []  # other notes

    def run(self, bench, setup):
        """Get or create the run of a benchmark on a setup."""
        if bench not in self.benchmarks:
            self.benchmarks[bench] = Benchmark(bench)
        if setup not in self.setups:
            self.setups.append(setup)
        return self.benchmarks[bench].runs.setdefault(setup, Run())

    def sorted_benchmarks(self):
        """By name, with variants (name_*) directly after their base name."""
        return [self.benchmarks[n] for n in
                sorted(self.benchmarks, key=lambda name: name.split("_"))]

    def sorted_setups(self):
        known = [s for s in KNOWN_SETUPS if s in self.setups]
        return known + [s for s in self.setups if s not in KNOWN_SETUPS]


def clean(text):
    """Replace characters that may not appear in HTML or would garble a terminal."""
    return re.sub("[\x00-\x08\x0b\x0c\x0e-\x1f\x7f-\x9f\ud800-\udfff\ufffe\uffff]",
                  "\ufffd", str(text))


def one_line(text, limit=160):
    text = " ".join(clean(text).split())
    return text if len(text) <= limit else text[:limit - 1] + "\u2026"


def warn(message):
    print("{}: warning: {}".format(PROG, one_line(message, 1000)), file=sys.stderr)


def as_count(value):
    """Return value if it is an integer a counter can hold, else None."""
    if type(value) is int and 0 <= value < MAX_COUNT:
        return value
    return None


def as_name(value):
    """Return value if it is a usable name, else None."""
    return clean(value) if isinstance(value, str) and value.strip() else None


def read_file(path, data):
    """Read one input file into data. Raises OSError if it can't be read."""
    # Binary mode: only "\n" ends a line, so the line numbers match an editor
    # even if a raw log has stray carriage returns or broken characters.
    with open(path, "rb") as stream:
        for number, raw in enumerate(stream, 1):
            if number == 1 and raw.startswith(b"\xef\xbb\xbf"):
                raw = raw[3:]
            line = raw.decode("utf-8", "replace").strip()
            if not (line.startswith("{") or TAG in line):
                continue  # empty, or not a record
            source = "{}:{}".format(path, number)
            reason = read_line(line, source, data)
            if reason:
                data.skipped.append((source, reason, one_line(line)))
                warn("{}: skipped: {}".format(source, reason))


def read_line(line, source, data):
    """Add the record in line to data. Return the reason if it is skipped."""
    if TAG + " " in line:
        line = line.split(TAG + " ", 1)[1]
    try:
        record = json.loads(line)
    except json.JSONDecodeError as error:
        return "not valid JSON ({} at character {})".format(error.msg, error.pos + 1)
    except (ValueError, RecursionError):
        return "not valid JSON"
    if not isinstance(record, dict):
        return "not a JSON object"

    bench = as_name(record.get("bench"))
    setup = as_name(record.get("setup"))
    if bench is None or setup is None:
        missing = [key for key, value in (("bench", bench), ("setup", setup))
                   if value is None]
        return "no valid " + " and no valid ".join('"{}"'.format(key) for key in missing)

    def optional(key, convert, kind):
        value = convert(record.get(key))
        if key in record and value is None:
            remark = '{}: "{}" is not a valid {} and was ignored'.format(source, key, kind)
            data.remarks.append(remark)
            warn(remark)
        return value

    # From here on the run is known, so it is listed even if this record is bad.
    bench = canonical_name(bench)
    run = data.run(bench, setup)
    part = optional("part", as_name, "name")
    run.results.setdefault(part, None)

    if "phase" in record:
        phase = as_name(record["phase"])
        if phase is None:
            return 'no valid "phase"'
        cycles = as_count(record.get("cycles"))
        if cycles is None:
            return '"cycles" is {}'.format(
                "not a valid count" if "cycles" in record else "missing")
        ops = optional("ops", as_count, "count") or 0
        data.used_count += 1
        first_seen = data.benchmarks[bench].first_seen
        if phase not in first_seen:
            first_seen.append(phase)
        if phase in run.phases:
            data.replaced.append((bench, setup, run.phases[phase], run.phases, phase))
        run.phases[phase] = Phase(phase, setup, part, as_count(record.get("chips")),
                                  as_count(record.get("cores")), cycles, ops,
                                  source, data.used_count)
    elif "result" in record:
        if record["result"] not in ("pass", "fail"):
            return '"result" is neither "pass" nor "fail"'
        total_cycles = optional("total_cycles", as_count, "count")
        why = record.get("why")
        why = "" if why is None else one_line(why, 500)
        data.used_count += 1
        if run.results[part] is not None:
            data.replaced.append((bench, setup, run.results[part], run.results, part))
        run.results[part] = Result(record["result"] == "pass", total_cycles, why,
                                   source, data.used_count)
    else:
        return 'neither a "phase" nor a "result"'
    return None


def finish_reading(data, baseline):
    """Warnings that need all input to be known."""
    for bench, setup, old, records, key in data.replaced:
        names = [bench, setup, key] + (["result"] if isinstance(old, Result) else [])
        warn("{}: {} replaced by {}".format(
            old.source, " / ".join(filter(None, names)), records[key].source))
    for benchmark in data.sorted_benchmarks():
        for setup in data.sorted_setups():
            run = benchmark.runs.get(setup)
            for part in benchmark.part_order(setup) if run else []:
                if run.result_is_stale(part):
                    remark = ("{}: phase records follow the last result record ({}), so its "
                              "status may belong to an earlier run".format(
                                  " / ".join(filter(None, [benchmark.name, setup, part])),
                                  run.results[part].source))
                    data.remarks.append(remark)
                    warn(remark)
    if not data.used_count:
        warn("no benchmark records found")
    elif baseline not in data.setups:
        warn('no records for the baseline setup "{}", so there are no slowdowns'.format(baseline))


# ---------------------------------------------------------------------------
# Metrics
# ---------------------------------------------------------------------------

class Metric:
    """The displayed values of one phase record."""

    def __init__(self, entry, phase):
        # value is in unit, second in second_unit; None = can't be computed
        self.value = self.second = None
        self.value_text = self.second_text = NONE
        if entry["kind"] == BANDWIDTH:
            self.unit, self.second_unit = entry["unit"], "GB/s"
            if phase.ops and phase.cycles:
                self.value = phase.ops / phase.cycles
                self.second = self.value * GBPS_PER_BYTE_PER_CYCLE
                self.value_text = "{:,.2f}".format(self.value)
                self.second_text = "{:,.2f}".format(self.second)
            return
        if phase.ops:
            self.unit = unit_of(entry, phase.name)
            self.second_unit = ns_unit(self.unit)
            self.value = phase.cycles / phase.ops
            self.value_text = "{:,.1f}".format(self.value)
        else:
            self.unit, self.second_unit = "cycles", "ns"
            self.value = phase.cycles
            self.value_text = "{:,}".format(self.value)
        self.second = self.value * NS_PER_CYCLE
        self.second_text = "{:,.1f}".format(self.second)

    def sentence(self):
        if self.value is None:
            return self.unit + ": can't be computed"
        return "{} {} = {} {}".format(
            self.value_text, self.unit, self.second_text, self.second_unit)


def slowdown(phase, base):
    """Cost of phase relative to base, or None if they can't be compared.

    Cost is cycles per op. If ops is not given on both sides, it is cycles. If
    it is given on one side only, the two are different quantities.
    """
    if base is None or bool(phase.ops) != bool(base.ops) or not base.cycles:
        return None
    if phase.ops:
        return (phase.cycles / phase.ops) / (base.cycles / base.ops)
    return phase.cycles / base.cycles


def ratio_text(value):
    return NONE if value is None else "{:,.2f}\u00d7".format(value)


def tooltip(benchmark, phase, extra=()):
    lines = ["{} / {} / {}".format(benchmark.name, phase.name, phase.setup),
             "cycles: {:,}".format(phase.cycles),
             "ops: {:,}".format(phase.ops) if phase.ops else "ops: not given",
             Metric(benchmark.entry, phase).sentence()]
    return "\n".join(lines + list(extra))


# ---------------------------------------------------------------------------
# SVG charts
# ---------------------------------------------------------------------------

def esc(text):
    return html.escape(clean(text), quote=True)


def num(value):
    """A coordinate with at most two decimals."""
    return "{:.2f}".format(value).rstrip("0").rstrip(".")


def text_width(text, size):
    """Estimated width of text in px, on the wide side for common UI fonts."""
    return size * sum(1.0 if ord(c) > 0x2E7F else
                      0.33 if c in " .,:;|!'il" else
                      0.9 if c in "mwMW@%\u2026" else 0.62 for c in text)


def shorten(text, width, size):
    """Cut text to an estimated width in px."""
    if text_width(text, size) <= width:
        return text
    while text and text_width(text + "\u2026", size) > width:
        text = text[:-1]
    return text + "\u2026"


def nice_ticks(highest):
    """Return (tick values from 0 to at least highest, decimals to print)."""
    if highest <= 0:
        return [0, 1], 0
    raw = highest / 5
    exponent = math.floor(math.log10(raw))
    for factor in (1, 2, 2.5, 5, 10):
        step = factor * 10.0 ** exponent
        if step >= raw * (1 - 1e-9):
            break
    if factor == 10:
        factor, exponent = 1, exponent + 1
    decimals = max(0, -exponent + (1 if factor == 2.5 else 0))
    count = max(1, math.ceil(highest / step - 1e-9))
    return [round(i * step, decimals) for i in range(count + 1)], decimals


def tint(color, amount):
    """Mix a #rrggbb color with white; amount 1 is the color itself."""
    parts = [int(color[i:i + 2], 16) for i in (1, 3, 5)]
    return "#" + "".join("{:02x}".format(round(255 - (255 - p) * amount)) for p in parts)


class Style:
    """Fixed colors of all setups on the page."""

    def __init__(self, setups):
        others = [s for s in setups if s not in KNOWN_SETUPS]
        self.slots = {s: i for i, s in enumerate(KNOWN_SETUPS + others)}

    def color(self, setup):
        return COLORS[self.slots[setup] % len(COLORS)]

    def outline(self, setup):
        """Extra attributes that tell apart setups that share a color."""
        if self.slots[setup] < len(COLORS):
            return ""
        return ' stroke="{}" stroke-width="2"'.format(INK)

    def swatch(self, setup):
        """A small colored square for tables and text."""
        return ('<svg class="swatch" width="12" height="12" aria-hidden="true">'
                '<rect x="1" y="1" width="10" height="10" fill="{}"{}/></svg>'.format(
                    self.color(setup), self.outline(setup)))


class Svg:
    """Collects the elements of one chart."""

    def __init__(self, chart_id, style):
        self.chart_id = chart_id
        self.style = style
        self.elements = []
        self.patterns = {}  # pattern id -> definition

    def add(self, template, *args):
        self.elements.append(template.format(*args))

    def text(self, x, y, text, css="", anchor="start", extra=""):
        self.add('<text x="{}" y="{}"{}{}{}>{}</text>', num(x), num(y),
                 ' class="{}"'.format(css) if css else "",
                 "" if anchor == "start" else ' text-anchor="{}"'.format(anchor),
                 extra, esc(text))

    def line(self, x1, y1, x2, y2, color, extra=""):
        self.add('<line x1="{}" y1="{}" x2="{}" y2="{}" stroke="{}"{}/>',
                 num(x1), num(y1), num(x2), num(y2), color, extra)

    def fill(self, setup, variant):
        """Fill and stroke attributes. variant 0 is solid, others have a pattern."""
        color, outline = self.style.color(setup), self.style.outline(setup)
        if not variant:
            return 'fill="{}"{}'.format(color, outline)
        kind = (variant - 1) % 3
        pattern = "{}-{}-{}".format(self.chart_id, self.style.slots[setup], kind)
        marks = ['<path d="M0 0V7" stroke="{}" stroke-width="5"/>',  # hatched /
                 '<circle cx="3.5" cy="3.5" r="1.7" fill="{}"/>',  # dotted
                 '<path d="M0 0V7M0 0H7" stroke="{}" stroke-width="2.4"/>'][kind]  # crossed
        self.patterns[pattern] = (
            '<pattern id="{}" width="7" height="7" patternUnits="userSpaceOnUse" '
            'patternTransform="rotate(45)"><rect width="7" height="7" fill="{}"/>{}'
            '</pattern>'.format(pattern, tint(color, 0.22), marks.format(color)))
        return 'fill="url(#{})"{}'.format(
            pattern, outline or ' stroke="{}" stroke-width="1"'.format(color))

    def bar(self, x, y, width, height, bar):
        self.add('<rect class="bar" x="{}" y="{}" width="{}" height="{}" {}>'
                 '<title>{}</title></rect>', num(x), num(y), num(width), num(height),
                 self.fill(bar.setup, bar.variant), esc(bar.title))

    def legend(self, items, x, y, right):
        """Draw (label, setup, variant) items in rows; return the y below them.

        An item with setup None is the key of the baseline line.
        """
        start = x
        for label, setup, variant in items:
            width = 18 + text_width(label, 12) + 18
            if x > start and x + width - 18 > right:
                x, y = start, y + 20
            if setup is None:
                self.line(x + 6, y, x + 6, y + 13, INK,
                          ' stroke-width="1.5" stroke-dasharray="4 3"')
            else:
                self.add('<rect x="{}" y="{}" width="12" height="12" {}/>',
                         num(x), num(y), self.fill(setup, variant))
            self.text(x + 18, y + 10.5, label)
            x += width
        return y + 20

    def render(self, width, height, label, extra=""):
        defs = "<defs>{}</defs>\n".format("".join(self.patterns.values())) if self.patterns else ""
        return ('<svg class="chart" role="img" aria-label="{}" width="{w}" height="{h}" '
                'viewBox="0 0 {w} {h}"{}>\n{}{}\n</svg>'.format(
                    esc(label), extra, defs, "\n".join(self.elements),
                    w=math.ceil(width), h=math.ceil(height)))


class Bar:
    def __init__(self, setup, variant, value, label, title):
        self.setup = setup
        self.variant = variant  # index of the fill pattern
        self.value = value
        self.label = label
        self.title = title


class Group:
    """One x axis position: a label and clusters of bars."""

    def __init__(self, label, sublabel=""):
        self.label = label
        self.sublabel = sublabel
        self.clusters = []


BAR_WIDTH = 26
CLUSTER_GAP = 8
GROUP_GAP = 26
PLOT_HEIGHT = 230
MIN_CHART_WIDTH = 460
MAX_CHART_WIDTH = 900
MAX_GROUP_LABEL = 220
MAX_ONE_PAGE_HEIGHT = 1500  # a taller chart is unreadable on one printed page


def grouped_bar_chart(chart_id, style, groups, legend, axis_title, label):
    """Vertical grouped bars. Groups that don't fit in one row continue below."""
    bars = [bar for group in groups for cluster in group.clusters for bar in cluster]
    ticks, decimals = nice_ticks(max(bar.value for bar in bars))
    tick_texts = ["{:,.{}f}".format(tick, decimals) for tick in ticks]
    left = 30 + max(text_width(t, 11) for t in tick_texts)
    right = 10
    slot = max(BAR_WIDTH + 2, max(text_width(bar.label, 11) for bar in bars) + 5)

    def bars_width(group):
        return (slot * sum(len(c) for c in group.clusters)
                + CLUSTER_GAP * (len(group.clusters) - 1))

    def group_width(group):
        return max(bars_width(group),
                   min(MAX_GROUP_LABEL, max(text_width(group.label, 12),
                                            text_width(group.sublabel, 11))))

    # Distribute the groups over rows.
    rows, used = [[]], 0
    for group in groups:
        width = group_width(group) + GROUP_GAP
        if rows[-1] and left + used + width + right > MAX_CHART_WIDTH:
            rows.append([])
            used = 0
        rows[-1].append(group)
        used += width
    content = max(sum(group_width(g) + GROUP_GAP for g in row) for row in rows)
    chart_width = max(MIN_CHART_WIDTH, left + content + right)
    # With a single row, spread the groups over the minimum width.
    gap = GROUP_GAP
    if len(rows) == 1:
        gap += (chart_width - right - left - content) / len(groups)

    svg = Svg(chart_id, style)
    y = svg.legend(legend, left, 4, chart_width - right) + 4
    has_sublabels = any(group.sublabel for group in groups)
    for row in rows:
        top = y + 18  # room for the value label of the highest bar
        bottom = top + PLOT_HEIGHT
        scale = PLOT_HEIGHT / ticks[-1]
        for tick, tick_text in zip(ticks, tick_texts):
            tick_y = bottom - tick * scale
            if tick:
                svg.line(left, tick_y, chart_width - right, tick_y, GRID)
            svg.text(left - 7, tick_y + 4, tick_text, "tick", "end")
        middle = (top + bottom) / 2
        svg.text(13, middle, axis_title, "axis", "middle",
                 ' transform="rotate(-90 13 {})"'.format(num(middle)))
        x = left
        for group in row:
            width = group_width(group) + gap
            center = x + width / 2
            bar_x = center - bars_width(group) / 2
            for cluster in group.clusters:
                for bar in cluster:
                    height = bar.value * scale
                    svg.bar(bar_x + (slot - BAR_WIDTH) / 2, bottom - height, BAR_WIDTH, height, bar)
                    svg.text(bar_x + slot / 2, bottom - height - 5, bar.label, "value", "middle")
                    bar_x += slot
                bar_x += CLUSTER_GAP
            svg.text(center, bottom + 17, shorten(group.label, MAX_GROUP_LABEL, 12),
                     anchor="middle")
            if group.sublabel:
                svg.text(center, bottom + 31, shorten(group.sublabel, MAX_GROUP_LABEL, 11),
                         "tick", "middle")
            x += width
        svg.line(left, bottom, chart_width - right, bottom, AXIS)
        y = bottom + (38 if has_sublabels else 24)
    return svg.render(chart_width, y, label)


def slowdown_chart(style, rows, setups, baseline):
    """Horizontal bars. rows: (benchmark name, [(phase name, [Bar, ...]), ...]).

    Return the chart and whether it is printed on one page.
    """
    bar_height, bar_gap, phase_gap, bench_gap = 12, 2, 7, 10
    bars = [bar for _, phases in rows for _, phase_bars in phases for bar in phase_bars]
    label_width = min(300, max(
        [text_width(phase, 12) + 12 for _, phases in rows for phase, _ in phases]
        + [text_width(name, 12.5) * 1.06 for name, _ in rows]))
    left = 8 + label_width + 10
    right = 14 + max(text_width(bar.label, 11) for bar in bars)
    width = max(760, left + right + 300)
    ticks, decimals = nice_ticks(max([1.0] + [bar.value for bar in bars]) * 1.0001)
    scale = (width - left - right) / ticks[-1]

    svg = Svg("slowdown", style)
    legend = [(setup, setup, 0) for setup in setups]
    legend.append(("1.0\u00d7 = as fast as {}".format(baseline), None, 0))
    top = svg.legend(legend, left, 4, width - right) + 6
    height = sum(bench_gap + 18 + sum(phase_gap + len(b) * (bar_height + bar_gap)
                                      for _, b in phases) for _, phases in rows)
    tall = height > 500
    if tall:  # repeat the tick labels at the top
        top += 14
    bottom = top + height + 4

    for tick in ticks:
        x = left + tick * scale
        tick_text = "{:,.{}f}\u00d7".format(tick, decimals)
        svg.line(x, top, x, bottom, GRID if tick else AXIS)
        svg.text(x, bottom + 15, tick_text, "tick", "middle")
        if tall:
            svg.text(x, top - 5, tick_text, "tick", "middle")
    svg.text(left + (width - left - right) / 2, bottom + 33,
             "slowdown against {} (\u00d7, above 1 = slower)".format(baseline), "axis", "middle")

    y = top
    one = left + scale
    labels = []
    for name, phases in rows:
        y += bench_gap
        svg.text(8, y + 13, shorten(name, label_width, 12.5), "bench")
        y += 18
        for phase, phase_bars in phases:
            block = len(phase_bars) * (bar_height + bar_gap)
            y += phase_gap / 2
            svg.text(left - 10, y + block / 2 + 2.5, shorten(phase, label_width, 12),
                     anchor="end")
            for bar in phase_bars:
                length = bar.value * scale
                svg.bar(left, y, length, bar_height, bar)
                label_x = left + length + 6
                if label_x < one + 6 and label_x + text_width(bar.label, 11) > one:
                    label_x = one + 6  # keep the value clear of the 1.0 line
                labels.append((label_x, y + bar_height / 2 + 4, bar.label))
                y += bar_height + bar_gap
            y += phase_gap / 2
    # The 1.0 line goes over the bars but under the values.
    svg.line(one, top, one, bottom, INK,
             ' stroke-width="1.5" stroke-dasharray="6 4" pointer-events="none"')
    for x, label_y, label in labels:
        svg.text(x, label_y, label, "value")
    one_page = bottom + 42 <= MAX_ONE_PAGE_HEIGHT
    chart = svg.render(width, bottom + 42, "Slowdown against " + baseline,
                       ' id="slowdown-chart" preserveAspectRatio="xMinYMin"' if one_page else "")
    return chart, one_page


# ---------------------------------------------------------------------------
# HTML
# ---------------------------------------------------------------------------

CSS = """
:root { color-scheme: light; }
* { box-sizing: border-box; }
body { margin: 0; background: #fff; color: #191919;
  font: 15px/1.5 system-ui, -apple-system, "Segoe UI", Roboto, "DejaVu Sans", sans-serif;
  overflow-wrap: anywhere;
  -webkit-print-color-adjust: exact; print-color-adjust: exact; }
main { max-width: 1020px; margin: 0 auto; padding: 32px 28px 64px; }
h1 { font-size: 27px; line-height: 1.2; margin: 0 0 14px; }
h2 { font-size: 20px; line-height: 1.3; margin: 44px 0 6px; padding-top: 14px;
  border-top: 1px solid #d4d4d4; }
h3 { font-size: 15px; margin: 22px 0 6px; }
p { margin: 6px 0 12px; }
a { color: #1757ac; }
.muted { color: #5c5c5c; }
dl { display: grid; grid-template-columns: max-content 1fr; gap: 2px 16px; margin: 0; }
dt { color: #5c5c5c; }
dd { margin: 0; }
.scroll { overflow-x: auto; }
table { border-collapse: collapse; font-size: 14px; margin: 10px 0; overflow-wrap: normal; }
th { text-align: left; vertical-align: bottom; font-weight: 600; border-bottom: 1.5px solid #8a8a8a; }
th, td { padding: 4px 10px 4px 8px; }
td { border-bottom: 1px solid #ebebeb; vertical-align: top; }
.num { text-align: right; font-variant-numeric: tabular-nums; }
td.num { white-space: nowrap; }
td.num.joined { padding-right: 0; }
td.unit { padding-left: 5px; color: #5c5c5c; white-space: nowrap; }
table.phases td { border-bottom: 0; }
table.phases tr.next td { border-top: 1px solid #d0d0d0; }
table.phases tr:last-child td { border-bottom: 1px solid #d0d0d0; }
td.name { white-space: nowrap; }
td.long { overflow-wrap: anywhere; min-width: 12em; }
.status { font-weight: 600; white-space: nowrap; }
.pass { color: #006c10; }
.fail { color: #a81414; }
.missing { color: #7a4a00; }
tr.fail-row td { background: #fdeaea; color: #191919; }
tr.missing-row td { background: #fff4dc; color: #191919; }
tr.fail-row td:first-child { box-shadow: inset 4px 0 #dc3c3d; }
tr.missing-row td:first-child { box-shadow: inset 4px 0 #f2a600; }
tr.part td:first-child { padding-left: 26px; }
ul.parts { list-style: none; padding: 0; margin: 8px 0 14px; }
ul.notes { padding-left: 20px; }
code { font: 12.5px/1.45 ui-monospace, "DejaVu Sans Mono", Consolas, monospace; }
.swatch { vertical-align: -1px; margin-right: 6px; }
figure { margin: 14px 0; }
svg.chart { display: block; max-width: 100%; height: auto; font-family: inherit; }
svg.chart text { fill: #191919; font-size: 12px; }
svg.chart .tick { fill: #5c5c5c; font-size: 11px; font-variant-numeric: tabular-nums; }
svg.chart .axis { fill: #5c5c5c; }
svg.chart .bench { font-size: 12.5px; font-weight: 600; }
svg.chart .value { font-size: 11px; stroke: #fff; stroke-width: 3px; paint-order: stroke;
  stroke-linejoin: round; }
svg.chart .bar:hover { opacity: .8; }
@page { margin: 12mm; }
@media print {
  body { font-size: 10pt; }
  main { max-width: none; padding: 0; }
  table { font-size: 9pt; }
  .scroll { overflow: visible; }
  h2, h3 { break-after: avoid; }
  .together, figure, tr { break-inside: avoid; }
  figure.long { break-inside: auto; }
  #slowdown-chart { max-height: 235mm; }
  a { color: inherit; text-decoration: none; }
}
""".strip()


def section_id(benchmarks, benchmark):
    return "bench-{}".format(benchmarks.index(benchmark) + 1)


def shape_text(phase):
    if phase.chips is None or phase.cores is None:
        return NONE
    return "{} \u00d7 {}".format(phase.chips, phase.cores)


def header_html(args, data, generated):
    skipped = "{:,} skipped".format(len(data.skipped))
    if data.skipped:
        skipped = '<a href="#notes">{}</a>'.format(skipped)
    records = "{:,} read, {}".format(data.used_count, skipped)
    if data.replaced:
        records += ', <a href="#notes">{:,} replaced by a later duplicate</a>'.format(
            len(data.replaced))
    return "\n".join([
        "<header>",
        "<h1>{}</h1>".format(esc(args.title)),
        "<dl>",
        "<dt>Generated</dt><dd>",
        generated,
        "</dd>",
        "<dt>Records</dt><dd>{}</dd>".format(records),
        "<dt>Time base</dt><dd>cycles at {} MHz, 1 cycle = {:g} ns</dd>".format(
            CLOCK_MHZ, NS_PER_CYCLE),
        "</dl>",
        "</header>",
    ])


def result_status(result):
    """Return (kind, text) for one result record or None."""
    if result is None:
        return "missing", "no result record"
    return ("pass", "pass") if result.passed else ("fail", "fail")


def parts_status(run):
    """Return (kind, text) that sums up all parts of a run."""
    results = run.results.values()
    failed = sum(result is not None and not result.passed for result in results)
    missing = sum(result is None for result in results)
    if not failed and not missing:
        return "pass", "{0} of {0} parts pass".format(len(results))
    no_result = "{} no result record".format("has" if missing == 1 else "have")
    if not failed:
        return "missing", "{} of {} parts {}".format(missing, len(results), no_result)
    text = "{} of {} parts failed".format(failed, len(results))
    return "fail", text + (", {} {}".format(missing, no_result) if missing else "")


def status_table_html(benchmarks, setups, style):
    rows = []

    def add_row(name, setup, status, note, total, phase_count, css=""):
        kind, text = status
        rows.append(
            '<tr class="{}-row{}"><td class="name">{}</td><td class="name">{}{}</td>'
            '<td class="long"><span class="status {}">{} {}</span>{}</td>'
            '<td class="num">{}</td><td class="num">{:,}</td></tr>'.format(
                kind, css, name, style.swatch(setup), esc(setup),
                kind, STATUS_MARKS[kind], text, note, total, phase_count))

    for benchmark in benchmarks:
        link = '<a href="#{}">{}</a>'.format(
            section_id(benchmarks, benchmark), esc(benchmark.name))
        for setup in setups:
            run = benchmark.runs.get(setup)
            if run is None:
                continue
            if run.is_split():
                add_row(link, setup, parts_status(run), "", "", len(run.phases))
            for part in benchmark.part_order(setup):
                result = run.results[part]
                name, css = link, ""
                if run.is_split():
                    name, css = esc(part or "(no part)"), " part"
                note = " " + esc(result.why) if result and result.why else ""
                if run.result_is_stale(part):
                    note += (' <span class="muted">(older than the newest phase records, '
                             'see <a href="#notes">Notes</a>)</span>')
                total = '<span class="muted">not recorded</span>'
                if result and result.total_cycles is not None:
                    total = "{:,.1f}M".format(result.total_cycles / 1e6)
                add_row(name, setup, result_status(result), note, total,
                        len(run.phases_of(part)), css)
    return "\n".join([
        '<section id="status">',
        "<h2>Run status</h2>",
        '<div class="scroll"><table>',
        '<thead><tr><th>Benchmark</th><th>Setup</th><th>Status</th>'
        '<th class="num">Total cycles</th><th class="num">Phase records</th></tr></thead>',
        "<tbody>",
    ] + rows + ["</tbody></table></div>", "</section>"])


def listing(names):
    """["a", "b", "c"] -> "a, b and c"."""
    return " and ".join(filter(None, [", ".join(names[:-1]), names[-1]]))


def comparison_html(benchmarks, setups, baseline, style):
    others = [s for s in setups if s != baseline]
    if not others:
        return ""
    rows, shown = [], set()
    one_page = True
    for benchmark in benchmarks:
        base_run = benchmark.runs.get(baseline)
        if base_run is None:
            continue
        phases = []
        for name in benchmark.phase_order():
            base = base_run.phases.get(name)
            bars = []
            for setup in others:
                run = benchmark.runs.get(setup)
                phase = run.phases.get(name) if run else None
                value = slowdown(phase, base) if phase else None
                if value is None:
                    continue
                extra = ["slowdown: {} against {}".format(ratio_text(value), baseline),
                         "{}: {}, {}".format(baseline, base.summary(),
                                             Metric(benchmark.entry, base).sentence())]
                bars.append(Bar(setup, 0, value, ratio_text(value),
                                tooltip(benchmark, phase, extra)))
                shown.add(setup)
            if bars:
                phases.append((name, bars))
        if phases:
            rows.append((benchmark.name, phases))
    if rows:
        others = [s for s in others if s in shown]
        chart, one_page = slowdown_chart(style, rows, others, baseline)
        body = ["<p>How many times slower each phase is on {} vs {}.</p>".format(
                    esc(listing(others)), esc(baseline)),
                '<figure class="{}">'.format("together" if one_page else "long"),
                chart,
                "</figure>"]
    else:
        body = ["<p>Nothing to compare: no phase was measured on both {} and {}.</p>".format(
            esc(baseline), esc(listing(others) if len(others) == 1 else "another setup"))]
    heading = "{} vs {}".format(baseline[:1].upper() + baseline[1:],
                                listing([s[:1].upper() + s[1:] for s in others]))
    return "\n".join(['<section id="comparison"{}>'.format(' class="together"' if one_page else ""),
                      "<h2>{}</h2>".format(esc(heading))] + body + ["</section>"])


def benchmark_charts(benchmark, setups, chart_id, style):
    """Return the figures of one benchmark, and the phases that can't be charted."""
    entry = benchmark.entry
    variants = benchmark.variant_order()
    order = benchmark.phase_order()
    if entry["kind"] == BANDWIDTH:
        charts = [("GB/s", lambda phase: True)]
    else:
        # Cycles per op and plain cycles are different quantities: one chart each.
        units = []
        for name in order:
            if unit_of(entry, name) not in units:
                units.append(unit_of(entry, name))
        charts = [(units[0] if len(units) == 1 else OTHER_BENCHMARK["unit"],
                   lambda phase: phase.ops > 0),
                  ("cycles", lambda phase: phase.ops == 0)]

    figures, left_out = [], []
    for number, (axis_title, belongs) in enumerate(charts, 1):
        groups, series = {}, []
        for name in order:
            group_name, variant = split_phase(entry, name)
            cluster = []
            for setup in setups:
                run = benchmark.runs.get(setup)
                phase = run.phases.get(name) if run else None
                if phase is None or not belongs(phase):
                    continue
                metric = Metric(entry, phase)
                if metric.value is None:
                    left_out.append("{} on {}".format(name, setup))
                    continue
                value, label = metric.value, metric.value_text
                if entry["kind"] == BANDWIDTH:
                    value, label = metric.second, metric.second_text
                cluster.append(Bar(setup, variants.index(variant), value, label,
                                   tooltip(benchmark, phase)))
                if (variant, setup) not in series:
                    series.append((variant, setup))
            if cluster:
                if group_name not in groups:
                    unit = unit_of(entry, name)
                    sublabel = "" if axis_title in (unit, "GB/s", "cycles") else unit
                    groups[group_name] = Group(group_name, sublabel)
                groups[group_name].clusters.append(cluster)
        if not groups:
            continue
        series.sort(key=lambda s: (variants.index(s[0]), setups.index(s[1])))
        has_variants = any(variant for variant, _ in series)
        legend = [("{}, {}".format(setup, variant or "other") if has_variants else setup,
                   setup, variants.index(variant)) for variant, setup in series]
        figures.append("<figure>\n{}\n</figure>".format(grouped_bar_chart(
            "{}-{}".format(chart_id, number), style, list(groups.values()), legend, axis_title,
            "{}: {} by phase and setup".format(benchmark.name, axis_title))))
    return figures, left_out


def benchmark_table(benchmark, setups, baseline, style):
    entry = benchmark.entry
    base_run = benchmark.runs.get(baseline)
    lines = []  # (phase record, Metric, slowdown, first line of its phase)
    for name in benchmark.phase_order():
        first = True
        for setup in setups:
            run = benchmark.runs.get(setup)
            phase = run.phases.get(name) if run else None
            if phase is not None:
                base = base_run.phases.get(name) if base_run else None
                lines.append((phase, Metric(entry, phase), slowdown(phase, base), first))
                first = False

    # One unit for all rows goes into the heading, otherwise next to each value.
    def unit_column(units, general):
        if len(set(units)) == 1:
            return False, '<th class="num">{}</th>'.format(esc(units[0]))
        return True, '<th colspan="2">{}</th>'.format(general)

    compared = any(ratio is not None for _, _, ratio, _ in lines)
    split1, head1 = unit_column([m.unit for _, m, _, _ in lines], "metric")
    split2, head2 = unit_column([m.second_unit for _, m, _, _ in lines], "time")

    def cells(text, unit, split):
        if split:
            return '<td class="num joined">{}</td><td class="unit">{}</td>'.format(text, esc(unit))
        return '<td class="num">{}</td>'.format(text)

    rows = []
    for phase, metric, ratio, first in lines:
        rows.append(
            '<tr{}><td class="name">{}</td><td class="name">{}{}</td><td class="num">{}</td>'
            '<td class="num">{:,}</td><td class="num">{}</td>{}{}{}</tr>'.format(
                ' class="next"' if first and rows else "",
                esc(phase.name), style.swatch(phase.setup), esc(phase.setup),
                shape_text(phase), phase.cycles,
                "{:,}".format(phase.ops) if phase.ops else NONE,
                cells(metric.value_text, metric.unit, split1),
                cells(metric.second_text, metric.second_unit, split2),
                cells(ratio_text(ratio), "", False) if compared else ""))
    table = "\n".join([
        '<div class="scroll"><table class="phases">',
        '<thead><tr><th>phase</th><th>setup</th><th class="num">chips\u00a0\u00d7\u00a0cores</th>'
        '<th class="num">cycles</th><th class="num">{}</th>{}{}{}</tr></thead>'.format(
            "ops (bytes)" if entry["kind"] == BANDWIDTH else "ops", head1, head2,
            '<th class="num">slowdown vs {}</th>'.format(esc(baseline)) if compared else ""),
        "<tbody>",
    ] + rows + ["</tbody></table></div>"])
    if any(NONE in row for row in rows):
        table += ('\n<p class="muted">{} = not in the input, or can\'t be computed from it.'
                  '</p>'.format(NONE))
    return table


def benchmark_html(benchmark, benchmarks, setups, baseline, style):
    chart_id = section_id(benchmarks, benchmark)
    # The heading and the first chart stay on one printed page.
    out = ['<section id="{}">'.format(chart_id), '<div class="together">',
           "<h2>{}</h2>".format(esc(benchmark.name))]
    split = [setup for setup in setups
             if setup in benchmark.runs and benchmark.runs[setup].is_split()]
    if split:
        out.append('<ul class="parts">')
        for setup in split:
            kind, text = parts_status(benchmark.runs[setup])
            out.append('<li>{}{}: <span class="status {}">{}</span></li>'.format(
                style.swatch(setup), esc(setup), kind, text))
        out.append("</ul>")
    if benchmark.first_seen:
        figures, left_out = benchmark_charts(benchmark, setups, chart_id, style)
        out += figures[:1] + ["</div>"] + figures[1:]
        if left_out:
            out.append('<p class="muted">Not in the chart because the bandwidth can\'t be '
                       'computed: {}.</p>'.format(esc(", ".join(left_out))))
        out.append(benchmark_table(benchmark, setups, baseline, style))
    else:
        out += ["<p>No phase records, so there is nothing to chart.</p>", "</div>"]
    out.append("</section>")
    return "\n".join(out)


def notes_html(data):
    if not (data.replaced or data.skipped or data.remarks):
        return ""
    out = ['<section id="notes">', "<h2>Notes</h2>"]
    if data.replaced:
        out += ["<h3>Replaced duplicates</h3>",
                "<p>These records were replaced by a later one for the same benchmark, setup "
                "and phase.</p>",
                '<div class="scroll"><table>',
                "<thead><tr><th>Benchmark</th><th>Setup</th><th>Phase</th><th>Replaced</th>"
                "<th>Used</th></tr></thead>", "<tbody>"]
        for bench, setup, old, records, key in data.replaced:
            used = records[key]
            what = esc(key or "")
            if isinstance(old, Result):
                what = (what + " <i>result</i>").strip()
            out.append(
                '<tr><td class="name">{}</td><td class="name">{}</td><td class="name">{}</td>'
                '<td class="long">{}<br><code>{}</code></td>'
                '<td class="long">{}<br><code>{}</code></td></tr>'.format(
                    esc(bench), esc(setup), what,
                    esc(old.summary()), esc(old.source), esc(used.summary()), esc(used.source)))
        out.append("</tbody></table></div>")
    if data.skipped:
        out += ["<h3>Skipped lines</h3>", '<ul class="notes">']
        for source, reason, line in data.skipped:
            out.append("<li><code>{}</code>: {}<br><code class=\"muted\">{}</code></li>".format(
                esc(source), esc(reason), esc(line)))
        out.append("</ul>")
    if data.remarks:
        out += ["<h3>Other remarks</h3>", '<ul class="notes">']
        out += ["<li>{}</li>".format(esc(remark)) for remark in data.remarks]
        out.append("</ul>")
    out.append("</section>")
    return "\n".join(out)


def page_html(args, data, generated):
    benchmarks = data.sorted_benchmarks()
    setups = data.sorted_setups()
    style = Style(setups)
    body = [header_html(args, data, generated)]
    if not data.used_count:
        body.append("<p><b>No benchmark records were found in the input.</b></p>")
    if benchmarks:
        body.append(status_table_html(benchmarks, setups, style))
        body.append(comparison_html(benchmarks, setups, args.baseline, style))
        body += [benchmark_html(b, benchmarks, setups, args.baseline, style) for b in benchmarks]
    notes = notes_html(data)
    if notes:
        body.append(notes)
    return "\n".join([
        "<!DOCTYPE html>",
        '<html lang="en">',
        "<head>",
        '<meta charset="utf-8">',
        '<meta name="viewport" content="width=device-width, initial-scale=1">',
        "<title>{}</title>".format(esc(args.title)),
        "<style>",
        CSS,
        "</style>",
        "</head>",
        "<body>",
        "<main>",
    ] + body + ["</main>", "</body>", "</html>", ""])


# ---------------------------------------------------------------------------
# Command line
# ---------------------------------------------------------------------------

def same_file(a, b):
    try:
        return os.path.samefile(a, b)
    except OSError:  # one of them doesn't exist
        return False


def main():
    parser = argparse.ArgumentParser(
        prog=PROG, description="Write an HTML report from benchmark results (JSON Lines).")
    parser.add_argument("inputs", nargs="+", metavar="results.jsonl",
                        help="result file or raw simulation log")
    parser.add_argument("-o", "--output", metavar="DIR/FILE.html",
                        help="output directory and file name; a missing directory is created, and "
                             "a directory alone gets a report.html "
                             "(default: report.html next to the first input file)")
    parser.add_argument("--baseline", default="single", metavar="SETUP",
                        help="setup that slowdowns are computed against (default: %(default)s)")
    parser.add_argument("--title", default="Benchmark report", metavar="TEXT",
                        help='page title (default: "%(default)s")')
    args = parser.parse_intermixed_args()
    output = args.output or os.path.dirname(args.inputs[0])
    if not args.output or output.endswith(("/", os.sep)) or os.path.isdir(output):
        output = os.path.join(output, "report.html")
    # File names may contain characters the terminal's encoding doesn't have.
    sys.stdout.reconfigure(errors="backslashreplace")

    for path in args.inputs:
        if same_file(path, output):
            parser.error("the output file would overwrite the input file {}".format(path))

    data = Data()
    for path in args.inputs:
        try:
            read_file(path, data)
        except OSError as error:
            parser.exit(2, "{}: error: can't read {}: {}\n".format(
                PROG, path, error.strerror or error))
    finish_reading(data, args.baseline)

    generated = datetime.now().astimezone().strftime("%Y-%m-%d %H:%M:%S %z")
    page = page_html(args, data, generated)
    try:
        os.makedirs(os.path.dirname(output) or ".", exist_ok=True)
        with open(output, "w", encoding="utf-8", newline="\n") as stream:
            stream.write(page)
    except OSError as error:
        parser.exit(2, "{}: error: can't write {}: {}\n".format(
            PROG, output, error.strerror or error))
    print(output)


if __name__ == "__main__":
    main()