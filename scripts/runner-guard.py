#!/usr/bin/env python3
"""Fail if any workflow names a runner other than a GitHub-hosted one or RUNS_ON.

The release export copies these workflows into the public BridgeLink repo. Jobs pick their
runner through the RUNS_ON repo variable with a GitHub-hosted fallback; the public repo has no
such variable, so its copies stay hosted. This guard keeps a committer from breaking that by
mistake. It is not what keeps public repos off the runners: a fork's pull request runs the
fork's own copy of the workflow, which this check never sees. That boundary is the runners'
repo allowlist and the org runner group setting, owned by infra/ci-runners in
bridgelink-workspace.

This is an allowlist, not a search for bad labels. A job lands on a self-hosted runner when it
asks for any subset of that runner's labels (`spot` alone is enough), or for its runner group,
so a list of forbidden words always has a hole. Instead, every `runs-on` must be one of:

  - a GitHub-hosted label such as `ubuntu-latest`, `ubuntu-24.04-arm` or `windows-latest`
  - `${{ fromJSON(vars.RUNS_ON || '"<a GitHub-hosted label>"') }}`

Anything else fails, including forms that might be fine (a matrix value, a list, a runner
group): extend the allowlist here, with a self-test case, rather than writing around it. A job
that calls another repo's reusable workflow fails too, because the callee's runs-on is drawn
from this repo's runners and this check cannot read it.

Two limits. "Hosted" means the label starts with ubuntu-, windows- or macos-, which holds only
while no self-hosted runner is given a label like that. And the check reads lines, it does not
parse YAML, so a deliberately disguised key (a quoted key with an escape in it) gets past it;
it catches mistakes, not an adversary, which is the job the boundary above does.

Usage:
  runner-guard.py <workflows dir>   exit 0 clean, 1 a job could reach the runners, 2 no files
  runner-guard.py --self-test       prove the check rejects what it must and accepts the rest
"""

import re
import sys
import tempfile
from pathlib import Path

HOSTED = r"(?:ubuntu|windows|macos)-[A-Za-z0-9._-]+"
ALLOWED = [
    re.compile(r"""(['"]?)""" + HOSTED + r"\1"),
    re.compile(
        r"""\$\{\{\s*fromJSON\(\s*vars\.RUNS_ON\s*\|\|\s*'"""
        + r'"' + HOSTED + r'"'
        + r"""'\s*\)\s*\}\}"""
    ),
]
RUNS_ON_LINE = re.compile(r"^\s*runs-on\s*:(.*)$")
# A job-level call to a reusable workflow in another repo; ./ callees sit beside this one.
REMOTE_CALL = re.compile(r"^\s*uses\s*:\s*['\"]?(?!\./)[^\s'\"#]*/\.github/workflows/")


def violations(path):
    """Every line in the file that mentions runs-on and is not an allowed runs-on line."""
    found = []
    for number, line in enumerate(path.read_text(encoding="utf-8").splitlines(), start=1):
        if line.lstrip().startswith("#"):
            continue
        if REMOTE_CALL.match(line):
            found.append(f"{path}:{number}: {line.strip()}")
            continue
        if "runs-on" not in line:
            continue
        match = RUNS_ON_LINE.match(line)
        # A trailing comment needs a space before the #; the allowed values contain none.
        value = re.sub(r"\s+#.*$", "", match.group(1)).strip() if match else None
        if value is None or not any(p.fullmatch(value) for p in ALLOWED):
            found.append(f"{path}:{number}: {line.strip()}")
    return found


def check(directory):
    files = sorted(Path(directory).glob("*.yml")) + sorted(Path(directory).glob("*.yaml"))
    if not files:
        print(f"::error::no workflow files found in {directory}, so nothing was checked")
        return 2
    found = [v for f in files for v in violations(f)]
    for v in found:
        print(v)
    if found:
        print(
            "::error::A job's runs-on must be a GitHub-hosted label or "
            """${{ fromJSON(vars.RUNS_ON || '"<hosted label>"') }}, and a job may not call """
            "another repo's reusable workflow. See scripts/runner-guard.py for why."
        )
        return 1
    print(f"ok: all {len(files)} workflows choose a hosted runner or RUNS_ON with a hosted fallback")
    return 0


JOB = "jobs:\n  build:\n{runs_on}\n    steps:\n      - run: echo hi\n"

MUST_FAIL = {
    "the runner's full label list": "    runs-on: [self-hosted, linux, x64, spot]",
    "self-hosted alone": "    runs-on: self-hosted",
    "self-hosted quoted": '    runs-on: "self-hosted"',
    "spot alone": "    runs-on: spot",
    "a subset of the labels": "    runs-on: [linux, spot]",
    "the YAML list form": "    runs-on:\n      - self-hosted\n      - spot",
    "a runner group": "    runs-on:\n      group: default",
    "a fromJSON literal": """    runs-on: ${{ fromJSON('["self-hosted","linux","x64","spot"]') }}""",
    "RUNS_ON with a self-hosted fallback": """    runs-on: ${{ fromJSON(vars.RUNS_ON || '["self-hosted","spot"]') }}""",
    "a matrix value": "    runs-on: ${{ matrix.os }}",
    "a flow mapping": "    build2: { runs-on: spot, steps: [] }",
    "another repo's reusable workflow": "    uses: Innovar-Healthcare/other/.github/workflows/ci.yml@main",
}

MUST_PASS = {
    "ubuntu-latest": "    runs-on: ubuntu-latest",
    "a pinned Ubuntu": "    runs-on: ubuntu-24.04",
    "hosted arm": "    runs-on: ubuntu-24.04-arm",
    "Windows": "    runs-on: windows-latest",
    "a quoted macOS label": '    runs-on: "macos-14"',
    "RUNS_ON with a hosted fallback": """    runs-on: ${{ fromJSON(vars.RUNS_ON || '"ubuntu-latest"') }}""",
    "a trailing comment": "    runs-on: ubuntu-latest  # hosted on purpose",
    "a commented-out label": "    runs-on: ubuntu-latest\n    # runs-on: self-hosted",
    "a local reusable workflow": "    uses: ./.github/workflows/build.yml",
    "an action in a step": "    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4",
}


def self_test():
    failures = []
    with tempfile.TemporaryDirectory() as tmp:
        empty = Path(tmp, "empty")
        empty.mkdir()
        if check(empty) != 2:
            failures.append("a directory with no workflows did not exit 2")
        cases = [(1, c) for c in MUST_FAIL.items()] + [(0, c) for c in MUST_PASS.items()]
        for index, (expected, (name, runs_on)) in enumerate(cases):
            for suffix in (".yml", ".yaml"):
                case = Path(tmp, f"case-{index}{suffix}")
                case.mkdir()
                (case / f"planted{suffix}").write_text(JOB.format(runs_on=runs_on))
                print(f"--- {name} ({suffix}), expect exit {expected}")
                if check(case) != expected:
                    failures.append(f"{name} ({suffix}) did not exit {expected}")
    print()
    if failures:
        for f in failures:
            print(f"::error::self-test: {f}")
        return 1
    print(f"self-test ok: {len(MUST_FAIL)} rejected, {len(MUST_PASS)} accepted, empty dir refused")
    return 0


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        sys.exit(self_test())
    if len(sys.argv) != 2:
        print(__doc__)
        sys.exit(2)
    sys.exit(check(sys.argv[1]))
