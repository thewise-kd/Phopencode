"""P12.11: every GitHub Actions workflow starts only by hand.

Actions costs money, so no workflow may run on its own. Each workflow keeps its jobs and only
`workflow_dispatch` in its `on:` block, and a comment beside `on:` says how to start it and which
triggers bring the automatic runs back.

The trigger checks read the workflows with PyYAML when it is installed (GitHub's Ubuntu runners
ship it). Without it they skip with the reason; the plain-text checks still run.
"""
import base64
import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover - depends on the machine
    yaml = None

REPO_ROOT = Path(__file__).resolve().parents[2]
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
WORKFLOWS = ("ci.yml", "emulator.yml", "release.yml")
NEEDS_YAML = "PyYAML is not installed; the parsed trigger checks need it"

# The triggers each workflow had before P12.11; the comment names them so they can be restored.
RESTORE = {
    "ci.yml": ("push", "pull_request"),
    "emulator.yml": ("push", "pull_request"),
    "release.yml": ("push", "tags", "v*"),
}


def load(name):
    data = yaml.safe_load((WORKFLOWS_DIR / name).read_text(encoding="utf-8"))
    # YAML 1.1 reads the bare key `on` as the boolean True.
    if True in data:
        data["on"] = data.pop(True)
    return data


def on_comment(name):
    """The comment lines right above `on:` and on the `on:` line itself, joined."""
    lines = (WORKFLOWS_DIR / name).read_text(encoding="utf-8").splitlines()
    index = next((i for i, line in enumerate(lines) if re.match(r"on\s*:", line)), None)
    if index is None:
        return ""
    comment = []
    for line in reversed(lines[:index]):
        if not line.lstrip().startswith("#"):
            break
        comment.insert(0, line.lstrip()[1:].strip())
    inline = lines[index].partition("#")[2]
    if inline:
        comment.append(inline.strip())
    return " ".join(comment)


class Files(unittest.TestCase):
    def test_the_workflow_files_still_exist(self):
        for name in WORKFLOWS:
            with self.subTest(workflow=name):
                self.assertTrue((WORKFLOWS_DIR / name).is_file(), f"{name} is missing")

    def test_no_other_workflow_can_run_on_its_own(self):
        found = sorted(p.name for p in WORKFLOWS_DIR.iterdir() if p.suffix in (".yml", ".yaml"))
        self.assertEqual(found, sorted(WORKFLOWS))


@unittest.skipIf(yaml is None, NEEDS_YAML)
class Triggers(unittest.TestCase):
    def test_only_workflow_dispatch_starts_each_workflow(self):
        for name in WORKFLOWS:
            with self.subTest(workflow=name):
                triggers = load(name)["on"]
                self.assertIsInstance(triggers, dict)
                self.assertEqual(list(triggers), ["workflow_dispatch"])
                # No inputs: the ref chosen when starting the run is all a workflow gets.
                self.assertIn(triggers["workflow_dispatch"], (None, {}))

    def test_the_jobs_are_still_there(self):
        for name in WORKFLOWS:
            with self.subTest(workflow=name):
                self.assertTrue(load(name).get("jobs"))

    def test_ci_checks_full_history_and_fixtures_and_requires_helper_tests(self):
        jobs = load("ci.yml")["jobs"]
        checks = jobs["checks"]["steps"]
        checkout = next(s for s in checks if s.get("uses", "").startswith("actions/checkout@"))
        self.assertEqual(checkout["with"]["fetch-depth"], 0)
        commands = [s.get("run") for s in checks if not s.get("continue-on-error")]
        self.assertIn("python3 scripts/audit_release.py", commands)
        self.assertIn("python3 scripts/capture_fixtures.py --check --self-test", commands)
        helper = "\n".join(s.get("run", "") for s in jobs["helper"]["steps"])
        self.assertIn("python3 -m unittest discover -s helper/tests", helper)
        self.assertNotIn("exit 0", helper)

    def test_emulator_masks_credentials_before_use_and_only_uploads_after_a_clean_scan(self):
        steps = load("emulator.yml")["jobs"]["connected"]["steps"]
        scripts = "\n".join(s.get("run", "") for s in steps)
        self.assertIn('::add-mask::$(base64 -w 0 "$dir/user_ed25519")', scripts.split("$arg.sshKey")[0])
        self.assertIn("::add-mask::$basic", scripts.split("setsid sh")[0])
        self.assertNotIn('cat "$oc/serve.log"', scripts)
        upload = next(s for s in steps if s.get("uses", "").startswith("actions/upload-artifact@"))
        self.assertIn("steps.scan.outcome == 'success'", upload["if"])
        self.assertTrue(any(s.get("id") == "scan" for s in steps[:steps.index(upload)]))

    def test_emulator_scan_detects_each_credential_without_printing_it(self):
        steps = load("emulator.yml")["jobs"]["connected"]["steps"]
        scan = next(s["run"] for s in steps if "credential" in s.get("name", ""))
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            key = base64.b64encode(os.urandom(32)) + b"\n"
            raw = os.urandom(24).hex().encode()
            basic = base64.b64encode(b"opencode:" + raw)
            for name, content in (("test-sshd/user_ed25519", key), ("opencode/password", raw + b"\n")):
                path = root / name
                path.parent.mkdir()
                path.write_bytes(content)
            for folder in ("build/emulator-logs", "app/build/reports/androidTests",
                           "app/build/outputs/androidTest-results"):
                report = root / folder / "report.log"
                report.parent.mkdir(parents=True)
                for value in (key.strip(), base64.b64encode(key), raw, basic, b"clean"):
                    with self.subTest(folder=folder, size=len(value)):
                        report.write_bytes(b"\x00log: " + value + b"\n")
                        result = subprocess.run(["bash", "-c", scan], cwd=root, capture_output=True,
                                                env=dict(PATH=os.defpath, RUNNER_TEMP=directory))
                        self.assertEqual(result.returncode == 0, value == b"clean")
                        if value != b"clean":
                            self.assertNotIn(value, result.stdout + result.stderr)
                        self.assertFalse((root / "credential-patterns").exists())


class Wrapper(unittest.TestCase):
    def test_only_online_is_accepted_and_both_downloads_are_bounded_https(self):
        script = REPO_ROOT / "gradle" / "verify-wrapper.sh"
        with tempfile.TemporaryDirectory() as directory:
            curl = Path(directory, "curl")
            curl.write_text('''#!/bin/sh
echo "$@" >> "$CALLS"
case "$*" in
  *-bin.zip.sha256) sed -n 's/^distributionSha256Sum=//p' gradle/wrapper/gradle-wrapper.properties ;;
  *-wrapper.jar.sha256) cat gradle/wrapper/gradle-wrapper.jar.sha256 ;;
  *) exit 1 ;;
esac
''')
            curl.chmod(0o700)
            calls = Path(directory, "calls")
            for args in ((), ("--offine",), ("",), ("--online", "extra"), ("--online",)):
                with self.subTest(args=args):
                    result = subprocess.run([script, *args], cwd=REPO_ROOT, capture_output=True,
                                            env=dict(PATH=directory + os.pathsep + os.defpath, CALLS=str(calls)))
                    self.assertEqual(result.returncode == 0, args in ((), ("--online",)), result.stderr)
                    if args != ("--online",):
                        self.assertFalse(calls.exists())
            lines = calls.read_text().splitlines()
            self.assertEqual(len(lines), 2)
            for line in lines:
                self.assertIn("--proto =https --proto-redir =https --max-time 30", line)


class Comment(unittest.TestCase):
    def test_a_comment_beside_on_explains_the_manual_start(self):
        for name in WORKFLOWS:
            comment = on_comment(name)
            with self.subTest(workflow=name):
                self.assertTrue(comment, "no comment beside on:")
                lowered = comment.lower()
                self.assertIn("money", lowered)
                self.assertRegex(lowered, r"by hand|manual")
                self.assertIn("Actions page", comment)
                self.assertIn(f"gh workflow run {name} --ref", comment)

    def test_the_comment_names_the_triggers_to_restore(self):
        for name, words in RESTORE.items():
            comment = on_comment(name)
            with self.subTest(workflow=name):
                self.assertRegex(comment.lower(), r"restore|turn .* back on|re-?enable")
                for word in words:
                    self.assertIn(word, comment)


if __name__ == "__main__":
    unittest.main()
