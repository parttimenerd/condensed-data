"""Unit tests for release.py; run with `python3 -m unittest discover tests` from the repo root.
All file rewriting happens on scratch copies in a temp dir, never on the real repo files."""
import re
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
import release  # noqa: E402

POM = """<project>
    <modelVersion>4.0.0</modelVersion>

    <groupId>me.bechberger</groupId>
    <artifactId>condensed-data</artifactId>
    <version>{v}</version>
    <dependencies><dependency><artifactId>x</artifactId><version>1.0</version></dependency></dependencies>
</project>
"""
SNIPPET = "<dependency>\n    <groupId>me.bechberger</groupId>\n    <artifactId>{a}</artifactId>\n    <version>{v}</version>\n</dependency>\n"
CHANGELOG = """# Changelog

## [Unreleased]

### Added
- something new

### Fixed

## [0.1.1] - 2026-07-26

### Added
- old
"""


class Scratch(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.dir = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        (self.dir / "docs").mkdir()
        (self.dir / "pom.xml").write_text(POM.format(v="0.1.4"))
        (self.dir / "README.md").write_text(SNIPPET.format(a="condensed-data-reader", v="0.1.1"))
        (self.dir / "docs" / "a.md").write_text(
            SNIPPET.format(a="condensed-data-reader", v="0.X.Y") + SNIPPET.format(a="condensed-data-jmc", v="0.0.9"))
        (self.dir / "CHANGELOG.md").write_text(CHANGELOG)


class VersionTest(unittest.TestCase):
    def test_bump(self):
        self.assertEqual(release.release_version("0.1.4", "minor"), "0.2.0")
        self.assertEqual(release.release_version("0.1.4", "patch"), "0.1.5")
        self.assertEqual(release.release_version("0.1.4", "major"), "1.0.0")
        self.assertEqual(release.release_version("0.1.4", None), "0.1.4")
        self.assertEqual(release.release_version("0.2.0-SNAPSHOT", None), "0.2.0")

    def test_bad_version(self):
        with self.assertRaises(ValueError):
            release.bump("1.2", "minor")

    def test_flags_exclusive(self):
        with self.assertRaises(SystemExit):
            release.build_parser().parse_args(["--major", "--patch"])
        with self.assertRaises(SystemExit):
            release.build_parser().parse_args(["--minor", "--no-bump"])


class PomTest(Scratch):
    def test_update_pom_only_project_version(self):
        pom = self.dir / "pom.xml"
        self.assertEqual(release.get_pom_version(pom), "0.1.4")
        self.assertTrue(release.update_pom(pom, "0.2.0"))
        text = pom.read_text()
        self.assertEqual(release.get_pom_version(pom), "0.2.0")
        self.assertIn("<version>1.0</version>", text)
        self.assertFalse(release.update_pom(pom, "0.2.0"))


class SnippetTest(Scratch):
    def test_stale_and_placeholder(self):
        readme, doc = self.dir / "README.md", self.dir / "docs" / "a.md"
        self.assertTrue(release.update_snippets(readme, "0.2.0"))
        self.assertEqual(release.snippet_versions(readme), ["0.2.0"])
        self.assertTrue(release.update_snippets(doc, "0.2.0"))
        text = doc.read_text()
        self.assertIn("<version>0.X.Y</version>", text)  # placeholder stays
        self.assertEqual(release.snippet_versions(doc), ["0.2.0"])  # stale jmc snippet updated
        self.assertFalse(release.update_snippets(readme, "0.2.0"))

    def test_other_artifacts_untouched(self):
        f = self.dir / "b.md"
        f.write_text(SNIPPET.format(a="junit", v="5.1.0"))
        self.assertFalse(release.update_snippets(f, "9.9.9"))


class ChangelogTest(Scratch):
    def test_content_validation(self):
        self.assertTrue(release.unreleased_has_content(CHANGELOG))
        empty = "## [Unreleased]\n\n### Added\n\n### Fixed\n\n## [0.1.1] - x\n- old\n"
        self.assertFalse(release.unreleased_has_content(empty))
        self.assertFalse(release.unreleased_has_content("# nothing"))

    def test_rename_with_fresh_block(self):
        cl = self.dir / "CHANGELOG.md"
        release.update_changelog(cl, "0.1.4", "0.2.0", today="2030-01-02")
        text = cl.read_text()
        self.assertIn("## [0.2.0] - 2030-01-02\n\n### Added\n- something new", text)
        self.assertFalse(release.unreleased_has_content(text))
        for s in release.CHANGELOG_SECTIONS:
            self.assertIn(f"### {s}", text.split("## [0.2.0]")[0])
        self.assertEqual(release.changelog_entry(cl, "0.2.0"), "### Added\n- something new")

    def test_compare_links(self):
        cl = self.dir / "CHANGELOG.md"
        cl.write_text(CHANGELOG + "\n[Unreleased]: https://github.com/o/r/compare/v0.1.1...HEAD\n")
        release.update_changelog(cl, "0.1.1", "0.2.0", today="2030-01-02")
        text = cl.read_text()
        self.assertIn("[Unreleased]: https://github.com/o/r/compare/v0.2.0...HEAD", text)
        self.assertIn("[0.2.0]: https://github.com/o/r/compare/v0.1.1...v0.2.0", text)


class BackupTest(Scratch):
    def test_rollback(self):
        before = {p: p.read_text() for p in [self.dir / "pom.xml", self.dir / "README.md", self.dir / "CHANGELOG.md",
                                              self.dir / "docs" / "a.md"]}
        b = release.Backups()
        changed = release.apply_file_updates(self.dir, "0.1.4", "0.2.0", b, today="2030-01-02")
        self.assertEqual(len(changed), 4)
        self.assertNotEqual(self.dir.joinpath("pom.xml").read_text(), before[self.dir / "pom.xml"])
        b.restore()
        for p, t in before.items():
            self.assertEqual(p.read_text(), t)
        b.discard()


class SizeTest(Scratch):
    def test_limits(self):
        small, big = self.dir / "s.jar", self.dir / "b.jar"
        small.write_bytes(b"x" * 10)
        big.write_bytes(b"x" * (release.SIZE_LIMITS["reader"] + 1))
        self.assertEqual(release.check_sizes({"reader": small}), [])
        self.assertEqual(len(release.check_sizes({"reader": big})), 1)
        self.assertEqual(len(release.check_sizes({"jmc": self.dir / "missing.jar"})), 1)


class ReaderVersionTest(Scratch):
    def test_reader_is_released_with_the_same_version(self):
        (self.dir / "publish-reader").mkdir()
        (self.dir / "publish-reader" / "pom.xml").write_text(
            "<project><properties><reader.version>0.1.4</reader.version></properties></project>")
        backups = release.Backups()
        try:
            changed = release.apply_file_updates(self.dir, "0.1.4", "0.2.0", backups, "2030-01-01")
        finally:
            backups.discard()
        self.assertIn(self.dir / "publish-reader" / "pom.xml", changed)
        self.assertIn("<reader.version>0.2.0</reader.version>", (self.dir / "publish-reader" / "pom.xml").read_text())
        self.assertEqual(release.get_pom_version(self.dir / "pom.xml"), "0.2.0")


class RealRepoTest(unittest.TestCase):
    """The checked-in docs must show the version in the pom (without -SNAPSHOT)."""

    def test_docs_snippet_matches_pom(self):
        pom_version = release.strip_snapshot(release.get_pom_version(ROOT / "pom.xml"))
        versions = release.snippet_versions(ROOT / "docs" / "reader-library.md")
        self.assertTrue(versions, "no dependency snippet in docs/reader-library.md")
        self.assertEqual(set(versions), {pom_version})

    def test_all_snippets_match_pom(self):
        pom_version = release.strip_snapshot(release.get_pom_version(ROOT / "pom.xml"))
        for f in release.find_snippet_files(ROOT):
            for v in release.snippet_versions(f):
                self.assertEqual(v, pom_version, f"{f.relative_to(ROOT)} shows {v}")

    def test_reader_pom_publishes_with_the_central_plugin(self):
        text = (ROOT / release.READER_POM).read_text()
        for needed in ("central-publishing-maven-plugin", "maven-gpg-plugin", "maven-source-plugin",
                       "maven-javadoc-plugin", "flatten-maven-plugin", "<publishingServerId>ossrh", "<licenses>", "<developers>", "<scm>"):
            self.assertIn(needed, text)
        self.assertNotIn("deploy-file", (ROOT / "pom.xml").read_text())
        self.assertNotIn("central.sonatype.com/api/v1/publisher/upload", (ROOT / "pom.xml").read_text())

    def test_reader_pom_default_version_matches_main_pom(self):
        self.assertEqual(release.get_pom_version(ROOT / "pom.xml"),
                         re.search(r"<reader\.version>([^<]*)<", (ROOT / release.READER_POM).read_text()).group(1))

    def test_deploy_passes_the_new_version_to_the_reader_build(self):
        # dry run: nothing is executed, the commands are only recorded
        st = release.State(dry_run=True, root=ROOT)
        commands = []
        st.run = lambda cmd, **kw: commands.append([str(c) for c in cmd])
        release.deploy(st, "0.2.0")
        reader = [c for c in commands if release.READER_POM in c]
        self.assertEqual(len(reader), 1)
        self.assertIn("-Dreader.version=0.2.0", reader[0])
        main = [c for c in commands if release.READER_POM not in c]
        self.assertEqual(len(main), 1)
        self.assertFalse(any("reader.version" in a for a in main[0]))

    def test_publication_profiles(self):
        problems = release.check_pom_publication((ROOT / "pom.xml").read_text(), "1.0.0")
        self.assertEqual(problems, [])



class SettingsGpgTest(unittest.TestCase):
    def test_gpg_properties_are_read_from_settings_xml(self):
        import tempfile
        with tempfile.TemporaryDirectory() as home:
            (Path(home) / ".m2").mkdir()
            (Path(home) / ".m2" / "settings.xml").write_text(
                "<settings><profiles><profile><properties>"
                "<gpg.executable>gpg2</gpg.executable><gpg.keyname>ABCD1234</gpg.keyname>"
                "<gpg.passphrase>secret pass</gpg.passphrase>"
                "</properties></profile></profiles></settings>")
            old = Path.home
            Path.home = classmethod(lambda cls: Path(home))
            try:
                cfg = release.settings_gpg()
            finally:
                Path.home = old
        self.assertEqual({"executable": "gpg2", "keyname": "ABCD1234", "passphrase": "secret pass"}, cfg)

if __name__ == "__main__":
    unittest.main()
