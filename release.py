#!/usr/bin/env python3
"""
Release condensed-data (cjfr) to Maven Central and as a GitHub release.

Steps (the version is NOT an argument; it is computed from pom.xml):
  1. Validate: clean working tree on branch main, real content under `## [Unreleased]`
     in CHANGELOG.md, tools (mvn, gh, gpg unless --no-deploy), `gh auth status --hostname github.com`,
     Maven Central credentials, a non-interactive GPG signature.
  2. Compute the version (pom version without -SNAPSHOT, bumped unless --no-bump) and
     rewrite pom.xml and the default <reader.version> of publish-reader/pom.xml (the reader is
     always released with the same version as condensed-data), the dependency snippets in README.md / docs/**/*.md and CHANGELOG.md
     (backups are kept and restored on failure).
  3. mvn clean test                                       (--skip-tests skips it)
  4. Build everything that is published: mvn package (universal, -reader, -jmc jars),
     reduce-jar.py femtojar (compressed jars and the ProGuard "minimal" jar; --no-minimal
     skips ProGuard), then check the jar sizes against SIZE_LIMITS in this script.
  5. mvn clean deploy -P publication, then mvn -f publish-reader/pom.xml clean deploy -P release (Maven Central;
     --no-deploy skips it). The pom has no profile called `release`.
  6. git commit "Bump version to x.y.z" and tag vX.Y.Z
  7. git push origin main, git push origin vX.Y.Z   (only these two, never --tags; --no-push skips)
  8. gh release create vX.Y.Z (notes = CHANGELOG entry, assets = all jars)
  9. trigger the GitHub Pages deploy (gh workflow run pages.yml)
There is no next-SNAPSHOT step: pom.xml keeps the released version until the next release.

Usage:
  python3 release.py                  # bump minor (default), e.g. 0.1.4 -> 0.2.0
  python3 release.py --patch          # 0.1.4 -> 0.1.5
  python3 release.py --major          # 0.1.4 -> 1.0.0
  python3 release.py --no-bump        # release the version already in pom.xml
  python3 release.py --dry-run        # print every step and command, change nothing
  python3 release.py --no-push        # stop after commit + tag (no push, no GitHub release)
  python3 release.py --no-deploy      # skip Maven Central
  python3 release.py --skip-tests     # skip mvn clean test
  python3 release.py --no-minimal     # skip the ProGuard minimal jar
  python3 release.py --github-release-only
                                      # only the GitHub release (+ Pages) for the pom version,
                                      # for a version that is already tagged and deployed

Prerequisites:
  * a clean working tree on branch main, CHANGELOG.md with entries under `## [Unreleased]`
  * Maven Central credentials for the server id the pom uses (`ossrh`, see
    <publishingServerId> in pom.xml) in ~/.m2/settings.xml (a Central Portal user token)
  * a GPG key whose passphrase works non-interactively: the pom signs with
    `--pinentry-mode loopback`, so either gpg-agent has the passphrase cached (sign something
    once before) or export MAVEN_GPG_PASSPHRASE; the script test-signs before it starts
  * `gh auth login` (repo + workflow scope), JDK 21+, Python 3.9+, network access

Published to Maven Central (group me.bechberger, one version):
  condensed-data:<v>         the universal jar (target/condensed-data.jar), pom, -sources, -javadoc
  condensed-data:<v>:reader  reader classifier jar attached to it, and the artifact
                             condensed-data-reader:<v> (own pom, -sources, -javadoc)
  condensed-data:<v>:jmc     jmc classifier jar attached to it, and the artifact
                             condensed-data-jmc:<v> (own pom, -sources, -javadoc)
  every file is signed (.asc).
GitHub release assets: condensed-data.jar (universal), condensed-data-<v>-reader.jar,
  condensed-data-<v>-jmc.jar, condensed-data-minimal.jar.
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from dataclasses import dataclass, field
from datetime import date
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent
REPO_SLUG = "parttimenerd/condensed-data"

# Maximum jar sizes in bytes. Measured on 0.1.4 (JDK 25, offline build): universal 1 692 300,
# reader 539 032, jmc 1 142 946, femtojar zopfli 1 038 310. The ProGuard minimal jar could not be
# measured offline (it needs the femtocli minimal jar); its limit is below the plain zopfli jar.
SIZE_LIMITS = {
    "universal": 2_400_000,
    "reader": 750_000,
    "jmc": 1_600_000,
    "compressed": 1_450_000,
    "minimal": 700_000,
}

# Maven profiles of the publication (there is no profile called `release`).
PUBLISH_PROFILES = ["publication"]
READER_POM = "publish-reader/pom.xml"  # condensed-data-reader, its own standalone project (profile `release`)
DISABLED_PROFILES = ["!jmc-test"]  # as in .github/workflows/release.yml
CHANGELOG_SECTIONS = ["Added", "Changed", "Deprecated", "Removed", "Fixed", "Security"]
SNIPPET_ARTIFACTS = ["condensed-data", "condensed-data-reader", "condensed-data-jmc"]

_PROJECT_VERSION_RE = re.compile(
    r"(</modelVersion>\s*<groupId>[^<]*</groupId>\s*<artifactId>[^<]*</artifactId>\s*<version>)([^<]+)(</version>)")


# ── Versions ───────────────────────────────────────────────────────────────────

def get_pom_version(pom: Path) -> str:
    m = _PROJECT_VERSION_RE.search(pom.read_text())
    if not m:
        raise ValueError(f"project version not found in {pom}")
    return m.group(2)


def strip_snapshot(v: str) -> str:
    return v[: -len("-SNAPSHOT")] if v.endswith("-SNAPSHOT") else v


def bump(version: str, kind: str) -> str:
    parts = strip_snapshot(version).split(".")
    if len(parts) != 3 or not all(p.isdigit() for p in parts):
        raise ValueError(f"version must be X.Y.Z, got {version!r}")
    major, minor, patch = map(int, parts)
    if kind == "major":
        return f"{major + 1}.0.0"
    if kind == "minor":
        return f"{major}.{minor + 1}.0"
    if kind == "patch":
        return f"{major}.{minor}.{patch + 1}"
    raise ValueError(kind)


def release_version(current: str, kind: str | None) -> str:
    """kind None means --no-bump."""
    base = strip_snapshot(current)
    return base if kind is None else bump(base, kind)


# ── File rewriting (all take paths) ────────────────────────────────────────────

def update_pom(pom: Path, new: str) -> bool:
    """Set the project version; returns whether the file changed."""
    text = pom.read_text()
    m = _PROJECT_VERSION_RE.search(text)
    if not m:
        raise ValueError(f"project version not found in {pom}")
    pom.write_text(text[: m.start(2)] + new + text[m.end(2):])
    return m.group(2) != new


_READER_VERSION_RE = re.compile(r"(<reader\.version>)([^<]*)(</reader\.version>)")


def update_reader_pom(pom: Path, new: str) -> bool:
    """Set the default version of the standalone condensed-data-reader project: it is always
    released with the same version as condensed-data. Returns whether the file changed."""
    text = pom.read_text()
    new_text, n = _READER_VERSION_RE.subn(lambda m: m.group(1) + new + m.group(3), text)
    if n != 1:
        raise ValueError(f"<reader.version> not found exactly once in {pom}")
    pom.write_text(new_text)
    return new_text != text


_SNIPPET_RE = re.compile(
    r"(<artifactId>(?:" + "|".join(re.escape(a) for a in SNIPPET_ARTIFACTS) + r")</artifactId>\s*<version>)"
    r"(\d+\.\d+(?:\.\d+)?(?:-SNAPSHOT)?)(</version>)")


def update_snippets(path: Path, new: str) -> bool:
    """Rewrite every dependency snippet of our artifacts, whatever numeric version it shows;
    placeholders such as 0.X.Y do not match and stay. Returns whether the file changed."""
    text = path.read_text()
    new_text = _SNIPPET_RE.sub(lambda m: m.group(1) + new + m.group(3), text)
    if new_text != text:
        path.write_text(new_text)
        return True
    return False


def find_snippet_files(root: Path) -> list[Path]:
    files = [root / "README.md"] if (root / "README.md").exists() else []
    if (root / "docs").is_dir():
        files += sorted((root / "docs").rglob("*.md"))
    return files


def snippet_versions(path: Path) -> list[str]:
    return [m.group(2) for m in _SNIPPET_RE.finditer(path.read_text())]


_SECTION_END = r"(?=^## \[|^\[[^\]]+\]: |\Z)"
_UNRELEASED_RE = re.compile(r"^## \[Unreleased\][^\n]*\n(.*?)" + _SECTION_END, re.S | re.M)


def unreleased_body(text: str) -> str | None:
    m = _UNRELEASED_RE.search(text)
    return m.group(1) if m else None


def unreleased_has_content(text: str) -> bool:
    """True if there is anything under [Unreleased] besides blank lines and ### headings."""
    body = unreleased_body(text)
    if body is None:
        return False
    return any(l.strip() and not l.lstrip().startswith("#") for l in body.splitlines())


def update_changelog(path: Path, old: str, new: str, today: str | None = None) -> None:
    """Rename [Unreleased] to [new] - date, with a fresh empty Unreleased block above it;
    moves the compare links too if the file has them."""
    text = path.read_text()
    if unreleased_body(text) is None:
        raise ValueError("CHANGELOG.md has no '## [Unreleased]' section")
    today = today or date.today().isoformat()
    fresh = "## [Unreleased]\n\n" + "\n\n".join(f"### {s}" for s in CHANGELOG_SECTIONS) + "\n\n"
    text = text.replace("## [Unreleased]", fresh + f"## [{new}] - {today}", 1)
    m = re.search(r"^\[Unreleased\]: (\S+?)/compare/\S+$", text, re.M)
    if m:
        base = m.group(1)
        links = f"[Unreleased]: {base}/compare/v{new}...HEAD\n[{new}]: {base}/compare/v{old}...v{new}"
        text = text[: m.start()] + links + text[m.end():]
    path.write_text(text)


def changelog_entry(path: Path, version: str) -> str:
    """The released section for `version` without empty ### headings."""
    if not path.exists():
        return ""
    m = re.search(rf"^## \[{re.escape(version)}\][^\n]*\n(.*?)" + _SECTION_END, path.read_text(), re.S | re.M)
    if not m:
        return ""
    lines: list[str] = []
    header = None
    for line in m.group(1).strip().splitlines():
        if line.startswith("###"):
            header = line
        elif line.strip():
            if header:
                lines.append(header)
                header = None
            lines.append(line)
        elif lines:
            lines.append(line)
    return "\n".join(lines).strip()


# ── Backups ────────────────────────────────────────────────────────────────────

class Backups:
    """A copy of every file before it is touched; restore() puts them all back."""

    def __init__(self) -> None:
        self.dir = Path(tempfile.mkdtemp(prefix="release-backup-"))
        self.files: dict[Path, Path] = {}

    def add(self, path: Path) -> None:
        if path not in self.files and path.exists():
            dst = self.dir / f"{len(self.files)}-{path.name}"
            shutil.copy2(path, dst)
            self.files[path] = dst

    def restore(self) -> None:
        for path, copy in self.files.items():
            shutil.copy2(copy, path)

    def discard(self) -> None:
        shutil.rmtree(self.dir, ignore_errors=True)


def apply_file_updates(root: Path, old: str, new: str, backups: Backups, today: str | None = None) -> list[Path]:
    """Back up and rewrite pom.xml, the snippets and CHANGELOG.md under root; returns the changed files."""
    changed: list[Path] = []
    pom = root / "pom.xml"
    backups.add(pom)
    if update_pom(pom, new):
        changed.append(pom)
    reader_pom = root / READER_POM
    if reader_pom.exists():
        backups.add(reader_pom)
        if update_reader_pom(reader_pom, new):
            changed.append(reader_pom)
    for f in find_snippet_files(root):
        backups.add(f)
        if update_snippets(f, new):
            changed.append(f)
    cl = root / "CHANGELOG.md"
    backups.add(cl)
    update_changelog(cl, old, new, today)
    changed.append(cl)
    return changed


# ── Size limits ────────────────────────────────────────────────────────────────

def check_sizes(jars: dict[str, Path], limits: dict[str, int] = SIZE_LIMITS) -> list[str]:
    """jars: kind -> path. One message per jar that is missing or too big."""
    problems = []
    for kind, path in jars.items():
        if not path.exists():
            problems.append(f"{kind}: {path} was not built")
            continue
        size, limit = path.stat().st_size, limits[kind]
        if size > limit:
            problems.append(f"{kind} jar {path.name} is {size} bytes, limit {limit} "
                            f"(raise SIZE_LIMITS in release.py if the growth is intended)")
    return problems


# ── pom checks ─────────────────────────────────────────────────────────────────

def check_pom_publication(pom_text: str, version: str) -> list[str]:
    """Static checks of the publication profiles; returns the problems."""
    problems = []
    if version.endswith("-SNAPSHOT"):
        problems.append(f"version {version} is a SNAPSHOT")
    for pid in PUBLISH_PROFILES:
        m = re.search(rf"<profile>\s*(?:<!--.*?-->\s*)?<id>{re.escape(pid)}</id>(.*?)</profile>", pom_text, re.S)
        if not m:
            problems.append(f"pom.xml has no profile '{pid}'")
            continue
        body = m.group(1)
        for what in ("maven-gpg-plugin", "pinentry-mode"):
            if what not in body:
                problems.append(f"profile {pid} has no {what}")
        if pid == "publication":
            for what in ("maven-source-plugin", "maven-javadoc-plugin", "central-publishing-maven-plugin"):
                if what not in body:
                    problems.append(f"profile {pid} has no {what}")
        elif "-sources" not in body or "-javadoc" not in body:
            problems.append(f"profile {pid} does not attach sources and javadoc jars")
    return problems


def central_server_id(pom_text: str) -> str:
    m = re.search(r"<publishingServerId>([^<]+)</publishingServerId>", pom_text)
    return m.group(1) if m else "central"


def settings_has_server(settings: Path, server_id: str) -> bool:
    return settings.exists() and re.search(rf"<id>\s*{re.escape(server_id)}\s*</id>", settings.read_text()) is not None


# ── Shell helpers ──────────────────────────────────────────────────────────────

class ReleaseError(Exception):
    pass


@dataclass
class State:
    dry_run: bool = False
    root: Path = REPO_ROOT
    done: dict = field(default_factory=lambda: {
        "files rewritten": False, "tests passed": False, "jars built": False, "deployed to Central": False,
        "committed": False, "tag created locally": False, "pushed main": False, "tag pushed": False,
        "GitHub release created": False, "Pages triggered": False})

    def run(self, cmd: list, *, check: bool = True) -> subprocess.CompletedProcess:
        print("   $", " ".join(str(c) for c in cmd))
        if self.dry_run:
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")
        r = subprocess.run([str(c) for c in cmd], cwd=self.root, text=True)
        if check and r.returncode != 0:
            raise ReleaseError(f"command failed (exit {r.returncode}): {' '.join(str(c) for c in cmd)}")
        return r


def capture(cmd: list, root: Path) -> subprocess.CompletedProcess:
    return subprocess.run([str(c) for c in cmd], cwd=root, text=True, capture_output=True)


def settings_gpg() -> dict:
    """gpg.* properties from ~/.m2/settings.xml: the same ones maven-gpg-plugin reads."""
    found = {}
    path = Path.home() / ".m2" / "settings.xml"
    if path.exists():
        text = path.read_text()
        for key in ("passphrase", "keyname", "executable"):
            m = re.search(rf"<gpg\.{key}>([^<]*)</gpg\.{key}>", text)
            if m and m.group(1).strip():
                found[key] = m.group(1).strip()
    return found


def gpg_sign_check() -> tuple[bool, str]:
    """Sign a dummy text the way maven-gpg-plugin does (loopback pinentry, no tty, passphrase from
    MAVEN_GPG_PASSPHRASE or the gpg.passphrase property of settings.xml, key from gpg.keyname)."""
    cfg = settings_gpg()
    exe = cfg.get("executable", "gpg")
    cmd = [exe, "--batch", "--yes", "--pinentry-mode", "loopback", "--clearsign", "-o", os.devnull]
    if "keyname" in cfg:
        cmd[1:1] = ["--local-user", cfg["keyname"]]
    pw = os.environ.get("MAVEN_GPG_PASSPHRASE", cfg.get("passphrase"))
    stdin = "release-check\n"
    if pw is not None:
        cmd[1:1] = ["--passphrase-fd", "3"]
    try:
        if pw is None:
            r = subprocess.run(cmd, input=stdin, text=True, capture_output=True, timeout=60)
        else:
            rfd, wfd = os.pipe()
            os.write(wfd, (pw + "\n").encode())
            os.close(wfd)
            r = subprocess.run(cmd, input=stdin, text=True, capture_output=True, timeout=60,
                               pass_fds=(rfd,), preexec_fn=lambda: os.dup2(rfd, 3))
            os.close(rfd)
    except subprocess.TimeoutExpired:
        return False, "gpg timed out (waiting for a passphrase?)"
    return r.returncode == 0, r.stderr.strip()[-200:]


# ── Steps ──────────────────────────────────────────────────────────────────────

def validate(st: State, args) -> None:
    root = st.root
    print("Step 1: validate")

    def need(ok: bool, msg: str, would: str) -> None:
        if ok:
            print(f"   ok: {would}")
        elif st.dry_run:
            print(f"   would check: {would} (not satisfied here: {msg})")
        else:
            raise ReleaseError(msg)

    branch = capture(["git", "rev-parse", "--abbrev-ref", "HEAD"], root).stdout.strip()
    need(branch == "main", f"branch is '{branch}', releases are made from main", "branch is main")
    dirty = capture(["git", "status", "--porcelain"], root).stdout.strip()
    need(not dirty, "working tree has uncommitted changes:\n" + dirty, "working tree is clean")
    if not args.github_release_only:
        cl = root / "CHANGELOG.md"
        need(cl.exists() and unreleased_has_content(cl.read_text()),
             "CHANGELOG.md has no real content under '## [Unreleased]' (empty ### headings do not count)",
             "CHANGELOG.md has content under [Unreleased]")
    tools = ["git", "gh"] if args.github_release_only else \
        ["git", "mvn", "gh"] + ([] if args.no_deploy else ["gpg"])
    for tool in tools:
        need(shutil.which(tool) is not None, f"'{tool}' not found on PATH", f"{tool} is installed")
    if shutil.which("gh") and not st.dry_run:
        need(capture(["gh", "auth", "status", "--hostname", "github.com"], root).returncode == 0,
             "`gh` is not authenticated, run `gh auth login`", "gh auth status succeeds")
    else:
        print("   would check: gh auth status succeeds")
    if not args.github_release_only and not args.no_deploy:
        sid = central_server_id((root / "pom.xml").read_text())
        settings = Path.home() / ".m2" / "settings.xml"
        need(settings_has_server(settings, sid), f"no <server> with <id>{sid}</id> in {settings} (Maven Central token)",
             f"~/.m2/settings.xml has the Central server '{sid}'")
        if st.dry_run:
            print("   would check: gpg signs non-interactively (--batch --pinentry-mode loopback)")
        else:
            ok, err = gpg_sign_check()
            need(ok, "GPG cannot sign non-interactively (cache the passphrase in gpg-agent or set "
                     "MAVEN_GPG_PASSPHRASE): " + err, "gpg signs non-interactively")


def asset_paths(root: Path, version: str, with_minimal: bool) -> dict[str, Path]:
    d = root / ".release-assets"  # outside target/ because `mvn clean deploy` wipes target/
    jars = {"universal": d / "condensed-data.jar",
            "reader": d / f"condensed-data-{version}-reader.jar",
            "jmc": d / f"condensed-data-{version}-jmc.jar"}
    if with_minimal:
        jars["minimal"] = d / "condensed-data-minimal.jar"
    return jars


def build_jars(st: State, version: str, with_minimal: bool) -> dict[str, Path]:
    print("Step 4: build the published jars and check their sizes")
    root = st.root
    target = root / "target"
    st.run(["mvn", "-B", "-ntp", "clean", "package", "-Dmaven.test.skip=true", "-P" + ",".join(DISABLED_PROFILES)])
    fj_dir = target / "femtojar-jars"
    cmd = [sys.executable, root / "reduce-jar.py", "femtojar", target / "condensed-data.jar", fj_dir]
    if not with_minimal:
        cmd.append("--skip-proguard")
    st.run(cmd)
    jars = asset_paths(root, version, with_minimal)
    if st.dry_run:
        print("   would check sizes against", SIZE_LIMITS)
    else:
        (root / ".release-assets").mkdir(exist_ok=True)
        shutil.copy2(target / "condensed-data.jar", jars["universal"])
        shutil.copy2(target / f"condensed-data-{version}-reader.jar", jars["reader"])
        shutil.copy2(target / f"condensed-data-{version}-jmc.jar", jars["jmc"])
        if with_minimal:
            shutil.copy2(fj_dir / "condensed-data-zopfli-proguard.jar", jars["minimal"])
        problems = check_sizes(jars) + check_sizes({"compressed": fj_dir / "condensed-data-zopfli.jar"})
        for k, p in jars.items():
            print(f"   {k:10} {p.name:42} {p.stat().st_size:>10} bytes (limit {SIZE_LIMITS[k]})")
        if problems:
            raise ReleaseError("jar size limits exceeded:\n   " + "\n   ".join(problems))
    st.done["jars built"] = True
    return jars


def deploy(st: State, version: str | None = None) -> None:
    print("Step 5: deploy to Maven Central")
    pom = st.root / "pom.xml"
    problems = check_pom_publication(pom.read_text(), get_pom_version(pom))
    if st.dry_run:
        # in a dry run the pom still has the old version, which is fine; only report profile problems
        problems = [p for p in problems if "SNAPSHOT" not in p]
    for p in problems:
        print("   problem:", p)
    if problems and not st.dry_run:
        raise ReleaseError("publication profiles not usable:\n   " + "\n   ".join(problems))
    reader_pom = st.root / READER_POM
    if not reader_pom.exists() or "central-publishing-maven-plugin" not in reader_pom.read_text():
        raise ReleaseError(f"{READER_POM} is missing or does not use central-publishing-maven-plugin")
    # the reader is released with the same version as the main artifact, never on its own
    version = version or get_pom_version(pom)
    # condensed-data with its `reader` and `jmc` classifiers, sources, javadoc and signatures
    st.run(["mvn", "-B", "-ntp", "clean", "deploy", "-Dmaven.test.skip=true",
            "-P" + ",".join(PUBLISH_PROFILES + DISABLED_PROFILES)])
    st.done["deployed to Central"] = True  # point of no return: Central versions are immutable
    # condensed-data-reader as its own artifact
    st.run(["mvn", "-B", "-ntp", "-f", READER_POM, "clean", "deploy", "-P", "release",
            f"-Dreader.version={version}"])
    st.done["deployed to Central (reader too)"] = True


def release_notes(root: Path, version: str) -> str:
    entry = changelog_entry(root / "CHANGELOG.md", version)
    notes = entry + "\n\n" if entry else ""
    return notes + (
        "### Jars\n\n"
        "| File | Description |\n|---|---|\n"
        "| `condensed-data.jar` | Universal jar (CLI, agent, reader, writer) |\n"
        f"| `condensed-data-{version}-reader.jar` | Standalone reader library (no JMC, CLI or agent) |\n"
        f"| `condensed-data-{version}-jmc.jar` | OSGi bundle for JMC |\n"
        "| `condensed-data-minimal.jar` | Smallest CLI/agent jar (femtojar, ZopFli, ProGuard) |\n\n"
        "Also on Maven Central as `me.bechberger:condensed-data` (with the classifiers `reader` and `jmc`) "
        "and `me.bechberger:condensed-data-reader`. See the [jar guide](https://parttimenerd.github.io/condensed-data/jar-releases/).\n")


def github_release(st: State, version: str, assets: list[Path]) -> None:
    print(f"Step 8: GitHub release v{version}")
    tag = f"v{version}"
    notes = st.root / ".release-notes.md"
    try:
        if not st.dry_run:
            notes.write_text(release_notes(st.root, version))
        if not st.dry_run and capture(["gh", "release", "view", tag], st.root).returncode == 0:
            # e.g. made by the manual release.yml workflow: edit it instead of failing
            print(f"   release {tag} exists already, updating notes and assets")
            st.run(["gh", "release", "edit", tag, "--title", tag, "--notes-file", notes])
            st.run(["gh", "release", "upload", tag, "--clobber", *assets])
        else:
            st.run(["gh", "release", "create", tag, "--title", tag, "--notes-file", notes, *assets])
    finally:
        if notes.exists():
            notes.unlink()
    st.done["GitHub release created"] = True


def trigger_pages(st: State) -> None:
    print("Step 9: trigger the Pages deploy")
    st.run(["gh", "workflow", "run", "pages.yml", "--ref", "main"])
    st.done["Pages triggered"] = True


def report(st: State, version: str, ok: bool) -> None:
    if st.dry_run:
        print("\nDry run finished: nothing was executed or changed.")
        return
    print("\nStatus:", "done" if ok else "FAILED")
    for k, v in st.done.items():
        print(f"   {k}: {'yes' if v else 'no'}")
    d = st.done
    if ok:
        if not st.dry_run and d["GitHub release created"]:
            print(f"   https://github.com/{REPO_SLUG}/releases/tag/v{version}")
        return
    print("\nHow to continue:")
    if d["deployed to Central"] and not d["tag pushed"]:
        print("   Central has this version already: do NOT deploy again (versions are immutable).")
        print(f"   Files were not rolled back. Commit them (git commit -am 'Bump version to {version}'), "
              f"tag v{version}, git push origin main, git push origin v{version}, then run\n"
              "   python3 release.py --github-release-only")
    elif d["tag pushed"]:
        print("   python3 release.py --github-release-only")
    else:
        print("   fix the problem and run the same command again (files were restored)")


def release(args, root: Path = REPO_ROOT) -> int:
    st = State(dry_run=args.dry_run, root=root)
    pom = root / "pom.xml"
    current = get_pom_version(pom)
    if args.github_release_only or args.no_bump:
        kind = None
    else:
        kind = "major" if args.major else "patch" if args.patch else "minor"
    version = release_version(current, kind)
    tag = f"v{version}"
    if st.dry_run:
        print("=== DRY RUN, nothing is changed ===\n")
    print(f"pom.xml version: {current}\nrelease version: {version} "
          f"({'no bump' if kind is None else kind + ' bump'})\n")
    backups = Backups()
    try:
        validate(st, args)

        if args.github_release_only:
            assets = [p for p in asset_paths(root, version, not args.no_minimal).values() if p.exists()]
            if not assets and (root / "target").is_dir():  # fall back to a plain build output
                assets = [p for p in (root / "target").glob(f"condensed-data-{version}*.jar")
                          if not p.name.endswith(("sources.jar", "javadoc.jar"))]
            if not assets and not st.dry_run:
                raise ReleaseError("no jars in .release-assets/ or target/: build them first")
            print("assets:", [p.name for p in assets] or "(none found; a real run needs them)")
            github_release(st, version, assets)
            trigger_pages(st)
            report(st, version, True)
            return 0

        print(f"Step 2: rewrite files for {version}")
        if st.dry_run:
            snippets = [str(f.relative_to(root)) for f in find_snippet_files(root) if snippet_versions(f)]
            print(f"   would set the pom.xml version {current} -> {version}")
            print(f"   would set the dependency snippet versions in {snippets}")
            print(f"   would rename '## [Unreleased]' to '## [{version}] - {date.today().isoformat()}' "
                  "with a fresh Unreleased block")
        else:
            changed = apply_file_updates(root, current, version, backups)
            print("   changed:", [str(c.relative_to(root)) for c in changed])
            st.done["files rewritten"] = True

        print("Step 3: tests")
        if args.skip_tests:
            print("   skipped (--skip-tests)")
        else:
            st.run(["mvn", "-B", "-ntp", "clean", "test"])
            st.done["tests passed"] = True

        assets = list(build_jars(st, version, not args.no_minimal).values())

        if args.no_deploy:
            print("Step 5: Maven Central skipped (--no-deploy)")
        else:
            deploy(st, version)

        print(f"Step 6: commit and tag {tag}")
        paths = [pom, root / READER_POM, root / "CHANGELOG.md"] + [f for f in find_snippet_files(root) if snippet_versions(f)]
        st.run(["git", "add", "--", *[str(p.relative_to(root)) for p in paths]])
        st.run(["git", "commit", "--no-verify", "-m", f"Bump version to {version}"])
        st.done["committed"] = True
        st.run(["git", "tag", "-a", tag, "-m", f"Release {tag}"])
        st.done["tag created locally"] = True

        if args.no_push:
            print("Steps 7-9 skipped (--no-push). To finish: git push origin main && "
                  f"git push origin {tag} && python3 release.py --github-release-only")
        else:
            print("Step 7: push main and the tag (only these two)")
            st.run(["git", "push", "origin", "main"])
            st.done["pushed main"] = True
            st.run(["git", "push", "origin", tag])
            st.done["tag pushed"] = True
            github_release(st, version, assets)
            trigger_pages(st)
            if not st.dry_run:
                shutil.rmtree(root / ".release-assets", ignore_errors=True)
        report(st, version, True)
        return 0
    except (ReleaseError, ValueError, OSError, subprocess.SubprocessError) as e:
        print(f"\nERROR: {e}", file=sys.stderr)
        d = st.done
        if not st.dry_run:
            if d["tag created locally"] and not d["tag pushed"]:
                st.run(["git", "tag", "-d", tag], check=False)
                d["tag created locally"] = False
            if d["committed"] and not d["pushed main"] and not d["deployed to Central"]:
                st.run(["git", "reset", "--mixed", "HEAD~1"], check=False)
                d["committed"] = False
            if not d["deployed to Central"] and not d["pushed main"]:
                backups.restore()
                d["files rewritten"] = False
                print("   files restored from the backups")
        report(st, version, False)
        return 1
    finally:
        backups.discard()


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    g = p.add_mutually_exclusive_group()
    g.add_argument("--major", action="store_true", help="bump the major version")
    g.add_argument("--minor", action="store_true", help="bump the minor version (default)")
    g.add_argument("--patch", action="store_true", help="bump the patch version")
    g.add_argument("--no-bump", action="store_true", help="release the version in pom.xml as is")
    p.add_argument("--dry-run", action="store_true", help="print every step and command, change nothing")
    p.add_argument("--no-push", action="store_true", help="stop after commit and tag")
    p.add_argument("--no-deploy", action="store_true", help="skip Maven Central")
    p.add_argument("--skip-tests", action="store_true", help="skip mvn clean test")
    p.add_argument("--no-minimal", action="store_true", help="skip the ProGuard minimal jar")
    p.add_argument("--github-release-only", action="store_true",
                   help="only the GitHub release (+ Pages) for the pom version (already tagged and deployed)")
    return p


def main() -> None:
    sys.exit(release(build_parser().parse_args()))


if __name__ == "__main__":
    main()
