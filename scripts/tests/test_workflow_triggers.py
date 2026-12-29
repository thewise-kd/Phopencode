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
        for job in (jobs["helper"], jobs["checks"]):
            self.assertFalse(job.get("continue-on-error"))
            self.assertNotIn("if", job)
        checks = jobs["checks"]["steps"]
        checkout = next(s for s in checks if s.get("uses", "").startswith("actions/checkout@"))
        self.assertEqual(checkout["with"]["fetch-depth"], 0)
        commands = [s.get("run") for s in checks if not s.get("continue-on-error") and "if" not in s]
        self.assertIn("python3 scripts/audit_release.py", commands)
        self.assertIn("python3 scripts/capture_fixtures.py --check --self-test", commands)
        helper = next(s for s in jobs["helper"]["steps"]
                      if s.get("run", "").strip() == "python3 -m unittest discover -s helper/tests")
        self.assertFalse(helper.get("continue-on-error"))
        self.assertNotIn("if", helper)
        with tempfile.TemporaryDirectory() as directory:
            # A missing suite and a failing test must both propagate to the job.
            for present in (False, True):
                with self.subTest(present=present):
                    if present:
                        tests = Path(directory, "helper/tests")
                        tests.mkdir(parents=True)
                        (tests / "test_failure.py").write_text('raise AssertionError("fixture")\n')
                    result = subprocess.run(["bash", "-eo", "pipefail", "-c", helper["run"]], cwd=directory,
                                            capture_output=True, env=dict(PATH=os.defpath, **helper.get("env", {})))
                    self.assertNotEqual(result.returncode, 0)
                    if present:
                        self.assertIn(b"AssertionError: fixture", result.stderr)

    def test_emulator_masks_credentials_before_use(self):
        steps = load("emulator.yml")["jobs"]["connected"]["steps"]
        scripts = "\n".join(s.get("run", "") for s in steps)
        self.assertNotIn('cat "$oc/serve.log"', scripts)
        # Run only the mask commands and their assignments, never the servers.
        with tempfile.TemporaryDirectory() as directory:
            key = os.urandom(64)
            raw = os.urandom(24).hex().encode()
            Path(directory, "user_ed25519").write_bytes(key)
            Path(directory, "password").write_bytes(raw + b"\n")
            basic = base64.b64encode(b"opencode:" + raw)
            for use, expected in (("$arg.sshKey", [base64.b64encode(key)]), ("setsid sh", [raw, basic])):
                prefix, marker, _ = scripts.partition(use)
                self.assertTrue(marker)
                commands = "\n".join(line for line in prefix.splitlines()
                                     if "::add-mask::" in line or line.startswith("basic="))
                result = subprocess.run(["bash", "-eu", "-c", commands], check=True, capture_output=True,
                                        env=dict(PATH=os.defpath, dir=directory, oc=directory))
                for value in expected:
                    self.assertIn(b"::add-mask::" + value, result.stdout.splitlines())

    def guarded_scan_script(self, report_paths):
        def condition(step):
            return re.sub(r"\s+", "", step.get("if", "")).removeprefix("${{").removesuffix("}}")

        steps = load("emulator.yml")["jobs"]["connected"]["steps"]
        uploads = [s for s in steps if s.get("uses", "").startswith("actions/upload-artifact@")]
        self.assertTrue(uploads)
        uploaded = set()
        for upload in uploads:
            self.assertEqual(condition(upload), "!cancelled()&&steps.scan.outcome=='success'")
            uploaded.update(upload["with"]["path"].splitlines())
        self.assertEqual(uploaded, set(report_paths), "Exercise every uploaded report path")
        # Exercise the actual step whose outcome authorizes the upload, even on failed runs.
        scans = [s for s in steps if s.get("id") == "scan"]
        self.assertEqual(len(scans), 1)
        self.assertEqual(condition(scans[0]), "!cancelled()", "Scan even after emulator tests fail")
        self.assertLess(steps.index(scans[0]), steps.index(uploads[0]))
        return scans[0]["run"]

    def test_emulator_scan_detects_each_credential_without_printing_it(self):
        reports = ("build/emulator-logs/**", "**/build/reports/androidTests/**",
                   "**/build/outputs/androidTest-results/**")
        scan = self.guarded_scan_script(reports)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            body = [base64.b64encode(os.urandom(size)) for size in (48, 48, 15)]
            key = b"\n".join([b"-----BEGIN TEST KEY-----", *body, b"-----END TEST KEY-----", b""])
            raw = os.urandom(24).hex().encode()
            basic = base64.b64encode(b"opencode:" + raw)
            for name, content in (("test-sshd/user_ed25519", key), ("opencode/password", raw + b"\n")):
                path = root / name
                path.parent.mkdir()
                path.write_bytes(content)
            credentials = (*body, base64.b64encode(key), raw, basic)

            def run_scan(path=os.defpath):
                result = subprocess.run(["bash", "-c", scan], cwd=root, capture_output=True,
                                        env=dict(PATH=path, RUNNER_TEMP=directory))
                for credential in credentials:
                    self.assertNotIn(credential, result.stdout + result.stderr)
                self.assertFalse((root / "credential-patterns").exists())
                return result.returncode

            for pattern in reports:
                folder = pattern.removesuffix("/**").replace("**/", "app/")
                report = root / folder / "report.log"
                report.parent.mkdir(parents=True)
                for value in (*credentials, b"clean"):
                    with self.subTest(folder=folder, size=len(value)):
                        report.write_bytes(b"\x00log: " + value + b"\n")
                        self.assertEqual(run_scan() == 0, value == b"clean")

            # A read error is not a clean scan. All three reports are now clean.
            grep = root / "grep"
            grep.write_text("#!/bin/sh\nexit 2\n")
            grep.chmod(0o700)
            self.assertNotEqual(run_scan(directory + os.pathsep + os.defpath), 0)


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
