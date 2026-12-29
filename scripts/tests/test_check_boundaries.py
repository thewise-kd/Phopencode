"""Fake secrets are assembled at runtime and written only to temporary directories.

No sample here may appear as one literal: this file is itself in the public
repository and in the scan.
"""
import importlib.util
import re
import unittest

from repo_fixture import REPO_ROOT, SCRIPTS, GitRepoCase, TempRepoCase

SOURCE = "core/model/src/main/kotlin/io/example/Model.kt"

MIXED = "aB3dE6gH9jK2mN5pQ8sT1vW4yZ7cF0hJ"  # 32 characters, no meaning


def join(*parts):
    return "".join(parts)


def key_block(kind="OPENSSH "):
    dashes = "-" * 5
    body = "\n".join([MIXED + MIXED] * 3)
    return (
        f"{dashes}{join('BEG', 'IN')} {kind}{join('PRIV', 'ATE')} KEY{dashes}\n"
        f"{body}\n"
        f"{dashes}END {kind}{join('PRIV', 'ATE')} KEY{dashes}\n"
    )


def key_header(kind="OPENSSH "):
    dashes = "-" * 5
    return f"{dashes}{join('BEG', 'IN')} {kind}{join('PRIV', 'ATE')} KEY{dashes}"


TOKENS = {
    "GitHub personal": join("gh", "p_", MIXED, "abcd"),
    "GitHub fine-grained": join("github", "_pat_", MIXED),
    "GitHub actions": join("gh", "s_", MIXED, "abcd"),
    "AWS": join("AK", "IA", "ABCDEFGH", "23456789"),
    "Anthropic": join("sk-", "ant-", "api03-", MIXED),
    "OpenAI": join("sk-", "proj-", MIXED),
    "OpenAI legacy": join("sk-", MIXED),
    "Slack": join("xo", "xb-", "123456789012-", MIXED),
    "Google": join("AI", "za", MIXED, "abc"),
    "Stripe": join("sk", "_live_", MIXED),
    "npm": join("np", "m_", MIXED, "abcd"),
    "GitLab": join("gl", "pat-", MIXED[:20]),
    "ntfy access": join("t", "k_", "abcdefghij", "0123456789", "abcdefghij"),
    "Z.AI": join("0123456789abcdef", "0123456789abcdef", ".", "AbCdEfGh", "IjKlMnOp"),
    "JWT": join("ey", "JhbGciOiJIUzI1NiJ9.", "ey", "JzdWIiOiIxMjM0In0.", MIXED),
}


def word(*parts):
    return join(*parts)


PASSWORD = word("pass", "word")
REAL_VALUE = join("Tr0ub4dor", "-x9!")


class CliContract(TempRepoCase):
    script = "check_boundaries.py"

    def test_outside_a_git_checkout_is_a_clear_error(self):
        result = self.check()
        self.assertEqual(result.returncode, 2, result.stdout + result.stderr)
        self.assertIn("git", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_a_missing_root_is_a_clear_error(self):
        result = self.run_script("--root", str(self.base / "nowhere"))
        self.assertEqual(result.returncode, 2)
        self.assertNotIn("Traceback", result.stderr)

    def test_the_real_repository_passes_with_no_arguments(self):
        self.assert_clean(self.run_script(cwd=REPO_ROOT))

    def test_the_default_root_does_not_depend_on_the_working_directory(self):
        self.assert_clean(self.run_script(cwd=self.base))


class AndroidImports(GitRepoCase):
    script = "check_boundaries.py"

    def test_extra_closing_quotes_do_not_hide_the_next_import(self):
        for count in (4, 5, 6, 7):
            with self.subTest(count=count):
                self.track(SOURCE, 'val x = """import android.os.Hidden' + '"' * count + '; import android.os.Bundle\n')
                result = self.check()
                self.assert_problem(f'{SOURCE}:1', 'android.os.Bundle', result)
                self.assertNotIn('Hidden', result.stdout)

    def test_an_empty_repository_passes(self):
        self.assert_clean()

    def test_android_imports_are_reported_in_every_jvm_module(self):
        modules = (
            "core/model", "core/api", "core/api-http", "core/session", "core/ssh",
            "core/remote", "core/files", "core/git", "core/storage-api",
            "core/navigation", "core/testing", "feature/chat/logic", "feature/git/logic",
        )
        for module in modules:
            with self.subTest(module=module):
                path = f"{module}/src/main/kotlin/Model.kt"
                self.track(path, "package x\n\nimport android.os.Bundle\n")
                self.assert_problem(f"{path}:3", "android.os.Bundle")
                self.track(path, "package x\n")

    def test_every_import_form_is_reported(self):
        forms = {
            "android": "import android.os.Bundle",
            "androidx": "import androidx.compose.runtime.Composable",
            "star": "import android.os.*",
            "alias": "import android.util.Log as AndroidLog",
            "backticks": "import `android`.os.Bundle",
            "indented": "    import android.os.Bundle",
            "after a semicolon": "package x; import android.os.Bundle",
            "java": "import android.os.Bundle;",
            "java static": "import static android.os.Build.VERSION.SDK_INT;",
        }
        for name, line in forms.items():
            with self.subTest(name):
                self.track(SOURCE, f"// header\n{line}\n")
                self.assert_problem(f"{SOURCE}:2", "android")

    def test_a_comment_separates_tokens_of_an_import(self):
        for line in (
            "import/*c*/android.os.Bundle;",
            "import android/*c*/.os.Bundle",
            "import android./*c*/os.Bundle",
            "import android.os/*c*/.Bundle",
            "import androidx/*c*/.compose.runtime.Composable",
            "import/*c*/static/*c*/android.os.Build.VERSION;",
            "/*c*/import android.os.Bundle",
            'package x/*c*/; import android.os.Bundle',
        ):
            with self.subTest(line):
                self.track(SOURCE, f"// header\n{line}\n")
                self.assert_problem(f"{SOURCE}:2", "android")

    def test_an_import_may_span_whitespace_and_lines(self):
        for text in (
            "import android . os . Bundle",
            "import\nandroid.os.Bundle",
            "import android\n    .os.Bundle",
            "import /*a\nb*/ android.os.Bundle",
            "import // c\nandroid.os.Bundle",
        ):
            with self.subTest(text):
                self.track(SOURCE, f"// header\n{text}\n")
                self.assert_problem(f"{SOURCE}:2", "android.os.Bundle")

    def test_a_comment_never_joins_tokens_into_a_forbidden_name(self):
        for line in (
            "import androidxfoo.Bar",
            "import/*c*/androidxfoo.Bar",
            "import android/*c*/x.Bar",
            "import android/*c*/Foo.Bar",
            "import android_extras/*c*/.Foo",
            "import foo/*android.os*/.Bar",
            "import foo.android/*c*/.Bar",
        ):
            with self.subTest(line):
                self.track(SOURCE, f"{line}\n")
                self.assert_clean()

    def test_java_block_comments_do_not_nest(self):
        path = "core/model/src/main/java/A.java"
        self.track(path, "/* /* */ import android.os.Bundle;\n")
        self.assert_problem(f"{path}:1", "android")

    def test_test_sources_of_a_jvm_module_are_checked(self):
        path = "core/model/src/test/kotlin/ModelTest.kt"
        self.track(path, "import android.os.Bundle\n")
        self.assert_problem(f"{path}:1", "android")

    def test_java_and_script_sources_are_checked(self):
        for path in ("core/model/src/main/java/A.java", "core/model/build.gradle.kts"):
            with self.subTest(path):
                self.track(path, "import android.os.Bundle;\n")
                self.assert_problem(f"{path}:1", "android")

    def test_android_modules_may_import_android(self):
        for path in (
            "app/src/main/kotlin/Main.kt",
            "core/ui/src/main/kotlin/Theme.kt",
            "core/storage/src/main/kotlin/Store.kt",
            "core/markdown/src/main/kotlin/Markdown.kt",
            "core/codeview/src/main/kotlin/Code.kt",
            "feature/chat/ui/src/main/kotlin/Chat.kt",
        ):
            self.track(path, "import android.os.Bundle\n")
        self.assert_clean()

    def test_lookalike_imports_pass(self):
        self.track(
            SOURCE,
            "import android_extras.Foo\n"
            "import com.android.tools.Foo\n"
            "import io.example.android.Foo\n"
            "import androidxish.Foo\n",
        )
        self.assert_clean()

    def test_text_that_only_mentions_an_import_passes(self):
        self.track(
            SOURCE,
            "// import android.os.Bundle\n"
            "/*\n"
            "import android.os.Bundle\n"
            "/* nested */\n"
            "import android.os.Bundle\n"
            "*/\n"
            'val sample = """\n'
            "import android.os.Bundle\n"
            '"""\n'
            'val quote = \'"\'\n'
            "val text = \"import android.os.Bundle\"\n",
        )
        self.assert_clean()

    def test_an_import_after_a_multiline_file_annotation_is_reported(self):
        self.track(
            SOURCE,
            '@file:Suppress(\n    "x",\n)\n\npackage y\n\nimport android.os.Bundle\n',
        )
        self.assert_problem(f"{SOURCE}:7", "android")

    def test_a_non_utf8_source_does_not_hide_an_import(self):
        self.track(SOURCE, b"// caf\xe9\nimport android.os.Bundle\n")
        self.assert_problem(f"{SOURCE}:2", "android")


class ModuleMapDrift(unittest.TestCase):
    def test_every_jvm_module_in_settings_is_recognised(self):
        spec = importlib.util.spec_from_file_location(
            "check_boundaries", SCRIPTS / "check_boundaries.py"
        )
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)

        settings = (REPO_ROOT / "settings.gradle.kts").read_text(encoding="utf-8")
        jvm_block = re.search(r"^\s+jvm\((.*?)^\s+\)", settings, re.S | re.M).group(1)
        android_block = re.search(r"^\s+android\((.*?)^\s+\)", settings, re.S | re.M).group(1)
        jvm = re.findall(r'":([^"]+)"', jvm_block)
        android = re.findall(r'":([^"]+)"', android_block)
        self.assertEqual(len(jvm) + len(android), 34)
        for name in jvm:
            path = name.replace(":", "/") + "/src/main/kotlin/A.kt"
            self.assertTrue(module.is_jvm_module(path), path)
        for name in android:
            path = name.replace(":", "/") + "/src/main/kotlin/A.kt"
            self.assertFalse(module.is_jvm_module(path), path)


class PrivateKeys(GitRepoCase):
    script = "check_boundaries.py"

    def test_key_blocks_are_reported(self):
        for kind in ("", "RSA ", "EC ", "OPENSSH ", "ENCRYPTED "):
            with self.subTest(kind=kind):
                self.track("notes.txt", "first\n" + key_block(kind))
                self.assert_problem("notes.txt:2", "private key")

    def test_a_key_wrapped_into_short_lines_is_reported(self):
        body = "\n".join(MIXED[i:i + 16] for i in range(0, 32, 16)) * 3
        self.track("notes.txt", f"{key_header()}\n{body}\n")
        self.assert_problem("notes.txt:1", "private key")

    def test_a_header_alone_is_a_format_constant(self):
        self.track(SOURCE, f'const val HEADER = "{key_header()}"\nval next = 1\n')
        self.assert_clean()

    def test_a_placeholder_body_passes(self):
        self.track("docs/keys.md", f"{key_header()}\n<your key here>\n")
        self.assert_clean()


class TokenFormats(GitRepoCase):
    script = "check_boundaries.py"

    def test_token_formats_are_reported_without_echoing_the_value(self):
        for name, token in TOKENS.items():
            with self.subTest(name):
                self.track("notes.txt", f"first\nvalue {token} here\n")
                result = self.check()
                self.assert_problem("notes.txt:2", "token", result)
                self.assertNotIn(token, result.stdout)
                self.assertNotIn(token, result.stderr)

    def test_an_authorization_header_is_reported(self):
        value = join("dXNlcjpwYXNz", "d29yZDEyMzQ1Ng==")
        for scheme in ("Basic", "Bearer"):
            with self.subTest(scheme):
                self.track("notes.txt", f'"Authorization": "{scheme} {value}"\n')
                self.assert_problem("notes.txt:1", "Authorization")

    def test_a_computed_authorization_header_passes(self):
        self.track(SOURCE, 'header("Authorization", "Basic $encoded")\n')
        self.track("a.txt", "Authorization: Bearer <token>\n")
        self.assert_clean()

    def test_lookalike_words_pass(self):
        self.track(
            "notes.txt",
            "task-sk-is-a-kebab-case-name-without-digits\n"
            "sk-some-long-kebab-case-identifier-here\n"
            "ghp_short\n"
            "AKIAlowercase\n"
            "risk-0123456789012345678901234\n",
        )
        self.assert_clean()

    def test_gibberish_in_binary_files_passes(self):
        self.track("gradle/wrapper/gradle-wrapper.jar", bytes(range(256)) * 200)
        self.assert_clean()

    def test_a_token_in_a_binary_file_is_still_reported(self):
        token = TOKENS["GitHub personal"]
        self.track("blob.bin", b"\x00\x01\xff\n\n" + token.encode() + b"\n")
        self.assert_problem("blob.bin:3", "token")

    def test_a_key_block_in_a_binary_file_is_still_reported(self):
        self.track("blob.bin", b"\x00\xff\n" + key_block().encode())
        self.assert_problem("blob.bin:2", "private key")

    def test_a_token_in_a_non_utf8_text_file_is_reported(self):
        token = TOKENS["GitHub personal"]
        self.track("latin1.txt", b"caf\xe9\n" + token.encode() + b"\n")
        self.assert_problem("latin1.txt:2", "token")


class UrlCredentials(GitRepoCase):
    script = "check_boundaries.py"

    def test_real_credentials_are_reported_without_echoing_them(self):
        for url in (
            f"https://admin:{REAL_VALUE}@server.io/path",
            f"http://admin:{REAL_VALUE}@127.0.0.1:4096",
            f"ssh://root:{REAL_VALUE}@server.io",
            f"https://admin:{join('p@', 'ss9w')}@server.io",
        ):
            with self.subTest(url):
                self.track("notes.txt", f"see {url} now\n")
                result = self.check()
                self.assert_problem("notes.txt:1", "URL", result)
                self.assertNotIn(REAL_VALUE, result.stdout)

    def test_placeholders_pass(self):
        for url in (
            f"https://user:{PASSWORD}@server.io",
            "https://user:pass@server.io",
            "https://user:<password>@server.io",
            "https://user:$PASSWORD@server.io",
            "https://user:${PASSWORD}@server.io",
            'https://$user:${profile.secret}@$host',
            "https://user:%s@server.io",
            "https://user:***@server.io",
            "https://user:xxxx@server.io",
            f"https://user:{REAL_VALUE}@example.com/x",
            f"https://user:{REAL_VALUE}@api.example.org",
            f"https://user:{REAL_VALUE}@host.example",
        ):
            with self.subTest(url):
                self.track("notes.txt", f"see {url} now\n")
                self.assert_clean()

    def test_a_placeholder_shape_is_not_a_loophole(self):
        for value in (f"${REAL_VALUE}", f"<{REAL_VALUE}", f"xxx{REAL_VALUE}"):
            with self.subTest(value):
                self.track("notes.txt", f"https://u:{value}@server.io\n")
                self.assert_problem("notes.txt:1", "URL")

    def test_urls_without_credentials_pass(self):
        self.track(
            "notes.txt",
            "https://server.io:8080/a@b\n"
            "git@github.com:thewise-kd/phopencode.git\n"
            "ssh://git@github.com:22/x.git\n",
        )
        self.assert_clean()

    def test_an_example_host_lookalike_is_reported(self):
        self.track("notes.txt", f"https://u:{REAL_VALUE}@example.com.evil.io\n")
        self.assert_problem("notes.txt:1", "URL")


class NtfyTopics(GitRepoCase):
    script = "check_boundaries.py"

    def test_subscription_links_on_other_servers_are_redacted(self):
        host = 'push.example.org:8443'
        self.track('notes.txt', f'ntfy://{host}/<topic>\nNTFY://{host}/{MIXED}\n')
        result = self.check()
        self.assert_problem('notes.txt:2', 'ntfy', result)
        self.assertNotIn('notes.txt:1:', result.stdout)
        self.assertNotIn(MIXED, result.stdout + result.stderr)
        self.assertNotIn(host, result.stdout + result.stderr)

    def host(self):
        return join("ntfy", ".sh")

    def test_real_topics_are_reported_without_echoing_them(self):
        topic = join("phop-", "a8f3c1d97b2e")
        for form in (
            f"{self.host()}/{topic}",
            f"https://{self.host()}/{topic}",
            f"ntfy://{self.host()}/{topic}",
            f"curl -d hi {self.host()}/{topic}/publish",
        ):
            with self.subTest(form):
                self.track("notes.txt", f"{form}\n")
                result = self.check()
                self.assert_problem("notes.txt:1", "ntfy", result)
                self.assertNotIn(topic, result.stdout)

    def test_a_short_real_looking_topic_is_reported(self):
        self.track("notes.txt", f"{self.host()}/alerts\n")
        self.assert_problem("notes.txt:1", "ntfy")

    def test_a_topic_assignment_is_reported(self):
        topic = join("phop-", "a8f3c1d97b2e")
        self.track("config.py", f'NTFY_TOPIC = "{topic}"\n')
        self.assert_problem("config.py:1", "ntfy")

    def test_placeholders_and_site_paths_pass(self):
        for text in (
            f"{self.host()}/<topic>",
            f"{self.host()}/<random-topic>",
            f"ntfy://{self.host()}/<topic>",
            f"https://{self.host()}/$topic",
            f"https://{self.host()}/${{topic}}",
            f"https://{self.host()}/topic",
            f"https://{self.host()}/your-topic",
            f"https://{self.host()}/example-topic",
            f"https://{self.host()}/",
            f"https://{self.host()}",
            f"https://{self.host()}/docs/publish",
            f"https://{self.host()}/app",
            f"https://docs.{self.host()}/subscribe/api",
            'NTFY_TOPIC = "<topic>"',
        ):
            with self.subTest(text):
                self.track("notes.txt", f"{text}\n")
                self.assert_clean()


class PasswordAssignments(GitRepoCase):
    script = "check_boundaries.py"

    def test_empty_values_do_not_consume_the_next_key(self):
        self.track('.env.example', f'DB_{PASSWORD.upper()}=\nDB_HOST=localhost\n')
        self.track('app.yml', f'{PASSWORD}:\nhost: localhost\n')
        self.assert_clean()

    def test_nested_yaml_and_indented_references_are_not_credentials(self):
        self.track('app.yml', 'secret:\n  id: ${SECRET_ID}\n'
                   'clientSecret:\n  - ${VALUE}\n'
                   f'{PASSWORD}:\n  "${{DB_PASSWORD}}"\n'
                   'apiKey:\n  ${API_KEY} # runtime\n')
        self.track('client.ini', f'[auth]\n  {PASSWORD} =\n  host = localhost\n')
        self.assert_clean()

    def test_comment_only_ini_continuations_and_runtime_workflow_options(self):
        self.track('client.cfg', f'[auth]\n{PASSWORD} =\n  # supplied at runtime\n  ; comment\nhost = localhost\n')
        self.track('app.yaml', 'clientSecret:\n  - ${VALUE}\n  - "${ALT}"\n')
        self.track('ci.yml', f"- run: 'db_{PASSWORD}=${{DB_PASSWORD}}'\n"
                   f'- run: "db_{PASSWORD}=${{DB_PASSWORD}}"\n'
                   f'- run: |\n    client --{PASSWORD}=$(openssl rand -hex 32)\n    client --{PASSWORD}=${{1}}\n')
        self.track('start.sh', f'db_{PASSWORD}=${{PASSWORD}}"${{OTP}}"\n')
        self.assert_clean()

    def test_quoted_run_comment_cannot_borrow_a_value_from_the_next_key(self):
        self.track('ci.yml', f"- run: 'echo ok' # no {PASSWORD}:\n  name: \"Check deployment\"\n")
        self.assert_clean()

    def test_workflow_escaped_quotes_around_runtime_references(self):
        self.track('ci.yml', f'- run: "echo \\" # heading\\"; db_{PASSWORD}=\\"${{PREFIX}}\\" deploy"\n'
                   f'- run: "db_{PASSWORD}=\\"${{PREFIX}}\\"${{OTP}} deploy"\n')
        self.assert_clean()

    def test_prose_does_not_set_shell_quote_state_for_documentation_examples(self):
        for path in ('guide.md', 'README'):
            self.track(path, "Here's how:\n```sh\n"
                       f'export DB_{PASSWORD.upper()}=$(seed)\nexport db_{PASSWORD}=$(seed)\n```\n'
                       f"# What's wrong with DB_{PASSWORD.upper()}=$(seed) ?\n")
        self.assert_clean()

    def test_multiline_source_templates_keep_literal_command_text(self):
        self.track('settings.py', f"settings = '''[db]\nDB_{PASSWORD.upper()}=$({REAL_VALUE})\n'''\n")
        result = self.check()
        self.assert_problem('settings.py:2', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_whole_quoted_workflow_options_require_a_complete_actions_reference(self):
        ref = '${{ secrets.DB_PASSWORD }}'
        option = f'--{PASSWORD}='
        self.track('ci.yml', f'run: |\n  client "{option}{ref}"\n  client \'{option}{ref}\'>out\n'
                   f'  client "{option}{ref}{REAL_VALUE}"\n  client "{option}{ref}"{REAL_VALUE}\n'
                   f'  client "{option}{ref}>{REAL_VALUE}"\n')
        result = self.check()
        for line in (2, 3):
            self.assertNotIn(f'ci.yml:{line}:', result.stdout)
        for line in (4, 5, 6):
            self.assert_problem(f'ci.yml:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_shell_escapes_do_not_end_short_password_prefixes(self):
        script = ''.join(f'  db_{PASSWORD}=ab\\{operator}{REAL_VALUE}\n' for operator in '&|; ')
        self.track('start.sh', script)
        self.track('ci.yml', 'run: |\n' + script)
        result = self.check()
        for line in range(1, 5):
            self.assert_problem(f'start.sh:{line}', 'hard-coded', result)
            self.assert_problem(f'ci.yml:{line + 1}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_shell_escaped_spaces_in_placeholder_words(self):
        self.track('start.sh', f'db_{PASSWORD}=my\\ {PASSWORD}\ndb_{PASSWORD}="my {PASSWORD}"\n'
                   f'db_{PASSWORD}=my\\ {PASSWORD}{REAL_VALUE}\ndb_{PASSWORD}=\\$VALUE\n'
                   f'db_{PASSWORD}=abc\\ \ndb_{PASSWORD}=$1\\ \n')
        result = self.check()
        for line in (1, 2):
            self.assertNotIn(f'start.sh:{line}:', result.stdout)
        for line in (3, 4, 5, 6):
            self.assert_problem(f'start.sh:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_unbraced_shell_positionals_are_one_digit(self):
        option = f'client --{PASSWORD}='
        self.track('start.sh', f'{option}$1>result.txt\n{option}$9<input.txt\n'
                   f'{option}$12>result.txt\n{option}$1{REAL_VALUE}>result.txt\n'
                   f'{option}$12\n{option}"$12"\n{option}"$1"\n')
        result = self.check()
        for line in (1, 2, 7):
            self.assertNotIn(f'start.sh:{line}:', result.stdout)
        for line in (3, 4, 5, 6):
            self.assert_problem(f'start.sh:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_redirection_ends_a_shell_reference_word(self):
        self.track('start.sh', f'client --{PASSWORD}="${{DB_PASSWORD}}">result.txt\n'
                   f'db_{PASSWORD}="${{PREFIX}}"${{OTP}}<input.txt\n'
                   f'db_{PASSWORD}=${{DB_PASSWORD}}>result.txt\n'
                   f'db_{PASSWORD}=$VALUE>>result.txt\n'
                   f'export "DB_{PASSWORD.upper()}=${{PREFIX}}">result.txt\n'
                   f'export "DB_{PASSWORD.upper()}=$(seed)"<input.txt\n')
        self.track('ci.yml', f'run: |\n  db_{PASSWORD}=${{1}}<input.txt\n'
                   f'  client --{PASSWORD}=$(seed)>result.txt\n'
                   f'  db_{PASSWORD}="$(seed)">result.txt\n')
        self.assert_clean()

    def test_an_embedded_script_can_have_a_reference_on_its_own_line(self):
        self.track('ci.yml', "run: |\n  sh -c 'set -e\n"
                   f'    db_{PASSWORD}="$VALUE"\n'
                   f"    db_{PASSWORD}=$VALUE\n    exec client'\n")
        self.assert_clean()

    def test_crlf_ends_shell_words_but_a_lone_carriage_return_does_not(self):
        script = (f'  db_{PASSWORD}="${{DB_PASSWORD}}"\r\n'
                  f'  db_{PASSWORD}="${{PREFIX}}"${{OTP}}\r\n'
                  f'  db_{PASSWORD}=$(seed)\r\n'
                  f'  db_{PASSWORD}=${{1}}\r\n'
                  f'  db_{PASSWORD}="$VALUE"\r{REAL_VALUE}\r\n'
                  f'  db_{PASSWORD}=${{PREFIX}}\r{REAL_VALUE}\r\n'
                  f'  db_{PASSWORD}=$(seed)\r{REAL_VALUE}\r\n')
        self.track('ci.yml', ('run: |\r\n' + script).encode())
        self.track('start.sh', script.encode())
        result = self.check()
        self.assertEqual([line.split(': ', 1)[0] for line in result.stdout.splitlines()],
                         ['ci.yml:6', 'ci.yml:7', 'ci.yml:8', 'start.sh:5', 'start.sh:6', 'start.sh:7'])
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_redirection_inside_a_quoted_shell_word_is_literal(self):
        self.track('start.sh', f'export "DB_{PASSWORD.upper()}=${{PREFIX}}>{REAL_VALUE}"\n'
                   f'export "db_{PASSWORD}=$(seed)<{REAL_VALUE}"\n'
                   f"export 'db_{PASSWORD}=$(seed)>{REAL_VALUE}'\n"
                   f'db_{PASSWORD}=${{PREFIX}}\\>{REAL_VALUE}\n'
                   f'db_{PASSWORD}=${{PREFIX}}>(cat){REAL_VALUE}\n'
                   f'db_{PASSWORD}=${{PREFIX}}>out&&db_{PASSWORD}={REAL_VALUE}\n'
                   f'client "--{PASSWORD}=$VALUE >{REAL_VALUE}"\n'
                   f'export "DB_{PASSWORD.upper()}=$VALUE"{REAL_VALUE}>out\n')
        self.track('ci.yml', f'run: |\n  client "--{PASSWORD}=${{PREFIX}}>{REAL_VALUE}"\n'
                   f'  client "--{PASSWORD}=$(seed)>{REAL_VALUE}"\n')
        self.track('guide.md', f'export "DB_{PASSWORD.upper()}=$(seed)>{REAL_VALUE}"\n')
        result = self.check()
        self.assert_problem('guide.md:1', 'hard-coded', result)
        for path, lines in (('start.sh', range(1, 9)), ('ci.yml', (2, 3))):
            for line in lines:
                self.assert_problem(f'{path}:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_yaml_environment_entries_do_not_get_shell_exemptions(self):
        key = f'DB_{PASSWORD.upper()}'
        self.track('ci.yaml', f'run: {key}=$(seed)>result.txt\nenvironment:\n'
                   f'  - {key}=$(seed)>{REAL_VALUE}\n'
                   f'  - {key}=${{PREFIX}}<{REAL_VALUE}\n'
                   f'  - {key}=$(seed)\n'
                   f'  - {key}="$(seed)"\n'
                   f'  - {key}="$VALUE">{REAL_VALUE}\n'
                   f'  - {key}=${{PREFIX}} >{REAL_VALUE}\n'
                   f'  - {key}="$VALUE" <{REAL_VALUE}\n')
        result = self.check()
        self.assertNotIn('ci.yaml:1:', result.stdout)
        for line in range(3, 10):
            self.assert_problem(f'ci.yaml:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_config_shebang_does_not_hide_multiline_or_redirected_literals(self):
        self.track('.env', f'#!/bin/sh\ndb_{PASSWORD}="\n{REAL_VALUE}"\n'
                   f'db_{PASSWORD}=${{PREFIX}}"{REAL_VALUE}"\n'
                   f'DB_{PASSWORD.upper()}="$PREFIX"/{REAL_VALUE}\n'
                   f'DB_{PASSWORD.upper()}="$VALUE">{REAL_VALUE}\n'
                   f'DB_{PASSWORD.upper()}="$(seed)"\n')
        self.track('data.yml', f'#!/bin/sh\n- DB_{PASSWORD.upper()}=$(seed)>{REAL_VALUE}\n')
        result = self.check()
        for line in (2, 4, 5, 6, 7):
            self.assert_problem(f'.env:{line}', 'hard-coded', result)
        self.assert_problem('data.yml:2', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_yaml_shebang_does_not_change_scalar_boundaries(self):
        key = f'DB_{PASSWORD.upper()}'
        entries = (f'- "{key}=${{DB_PASSWORD}}"\n'
                   f"- '{key}=${{DB_PASSWORD}}'\n"
                   f'- {key}="$VALUE"({REAL_VALUE})\n'
                   f'- {key}=${{PREFIX}}"{REAL_VALUE}"\n'
                   f'- {key}=${{PREFIX}}" {REAL_VALUE}"\n')
        self.track('data.yml', '#!/bin/sh\n' + entries)
        self.track('data.yaml', '# config\n' + entries)
        result = self.check()
        for path in ('data.yml', 'data.yaml'):
            for line in (2, 3):
                self.assertNotIn(f'{path}:{line}:', result.stdout)
            for line in (4, 5, 6):
                self.assert_problem(f'{path}:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_env_comment_requires_space_before_the_hash(self):
        key = f'DB_{PASSWORD.upper()}'
        self.track('.env.example', f'{key}= #optional\ndb_{PASSWORD} =\t#optional\n'
                   f'db_{PASSWORD}=#{REAL_VALUE}\ndb_{PASSWORD} = "$VALUE",{REAL_VALUE}\n')
        result = self.check()
        for line in (1, 2):
            self.assertNotIn(f'.env.example:{line}:', result.stdout)
        for line in (3, 4):
            self.assert_problem(f'.env.example:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_dotenv_comments_and_connection_strings_still_scan_nested_assignments(self):
        self.track('.env.example', f'DB_{PASSWORD.upper()}= #old_{PASSWORD}={REAL_VALUE}\n'
                   f'ConnectionStrings__Default="User Id=app;{PASSWORD.title()}= #{REAL_VALUE};"\n'
                   f'  export db_{PASSWORD} = #optional\n')
        self.track('.env.properties', f'db.{PASSWORD} = #{REAL_VALUE}\n')
        result = self.check()
        for location in ('.env.example:1', '.env.example:2', '.env.properties:1'):
            self.assert_problem(location, 'hard-coded', result)
        self.assertNotIn('.env.example:3:', result.stdout)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_quoted_arguments_in_toml_and_commented_yaml(self):
        option = f'--{PASSWORD}=${{DB_PASSWORD}}'
        key = f'db_{PASSWORD}'
        self.track('app.toml', f'args = ["{option}"]\nmore = ["{option}{REAL_VALUE}"]\n'
                   f'''quoted = ['--{PASSWORD}="${{DB_PASSWORD}}"']\n'''
                   f'''suffix = ['--{PASSWORD}="${{DB_PASSWORD}}"{REAL_VALUE}']\n''')
        self.track('data.yml', f'# - "{key}=${{DB_PASSWORD}}"\n# - "{key}={REAL_VALUE}"\n'
                   f"# Don't use client --{PASSWORD}=${{PREFIX}}' {REAL_VALUE}'\n")
        result = self.check()
        for path in ('app.toml', 'data.yml'):
            self.assertNotIn(f'{path}:1:', result.stdout)
            self.assert_problem(f'{path}:2', 'hard-coded', result)
        self.assertNotIn('app.toml:3:', result.stdout)
        self.assert_problem('app.toml:4', 'hard-coded', result)
        self.assert_problem('data.yml:3', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_env_literals_keep_embedded_hash_and_collection_punctuation(self):
        entries = (f'db_{PASSWORD}=abc#{REAL_VALUE}\n'
                   f'DB_{PASSWORD.upper()}="$VALUE",{REAL_VALUE}\n'
                   f'db_{PASSWORD}="$VALUE"]{REAL_VALUE}\n'
                   f'db_{PASSWORD}="$VALUE"}}{REAL_VALUE}\n'
                   f'db_{PASSWORD}=$VALUE # from environment\n')
        self.track('.env', '#!/bin/sh\n' + entries)
        self.track('deploy.env', '# config\n' + entries)
        result = self.check()
        for path in ('.env', 'deploy.env'):
            for line in range(2, 6):
                self.assert_problem(f'{path}:{line}', 'hard-coded', result)
            self.assertNotIn(f'{path}:6:', result.stdout)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_quoted_deployment_commands_end_at_the_yaml_scalar_quote(self):
        ref = '${{ secrets.DB_PASSWORD }}'
        self.track('deploy.yml', f'args: "--user=ci --{PASSWORD}={ref}"\n'
                   f'args: \'client --{PASSWORD}="{ref}"\'\n'
                   f'args: "--user=ci --{PASSWORD}={ref}{REAL_VALUE}"\n'
                   f'args: \'client --{PASSWORD}="{ref}"{REAL_VALUE}\'\n')
        self.track('ci.yml', 'run: client "--api-key=$(seed)"\n'
                   'run: client "--api-key=$(seed)">out\n'
                   f'run: client "--api-key=$(seed)"{REAL_VALUE}\n'
                   f'run: client "--api-key=$(seed)>{REAL_VALUE}"\n')
        result = self.check()
        for path in ('deploy.yml', 'ci.yml'):
            for line in (1, 2):
                self.assertNotIn(f'{path}:{line}:', result.stdout)
            for line in (3, 4):
                self.assert_problem(f'{path}:{line}', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_workflow_options_and_indented_scalars_cannot_hide_literals(self):
        for path, content, line in (
            ('start.sh', f'db_{PASSWORD}="${{PREFIX}}"${{OTP}}\u00a0{REAL_VALUE}', 1),
            ('ci.yml', f'run: "db_{PASSWORD}=\\"${{PREFIX}}\\"${{OTP}}{REAL_VALUE} deploy"', 1),
            ('ci.yml', f'''run: 'echo '' # heading''; db_{PASSWORD}=${{PREFIX}}"{REAL_VALUE}" deploy' ''', 1),
            ('ci.yml', f'''run: "echo \\" # heading\\"; db_{PASSWORD}=${{PREFIX}}'{REAL_VALUE}' deploy"''', 1),
            ('ci.yml', f'run: "db_{PASSWORD}=\\"${{PREFIX}}\\"/{REAL_VALUE} deploy"', 1),
            ('ci.yml', f"run: 'db_{PASSWORD}='' #{REAL_VALUE}'' deploy'", 1),
            ('ci.yml', f"steps:\n  - run: 'echo ok' # db_{PASSWORD}={REAL_VALUE}", 2),
            ('data.yml', f'clientSecret:\n  - "prod: {REAL_VALUE}"', 1),
            ('data.yml', f"clientSecret:\n  - 'prod: {REAL_VALUE}'", 1),
            ('ci.yml', f"- run: 'db_{PASSWORD}={REAL_VALUE}'", 1),
            ('ci.yml', f'run: |\n  client --{PASSWORD}=${{1}}"{REAL_VALUE}"', 2),
            ('ci.yml', f'run: |\n  client --{PASSWORD}=$(cat file){REAL_VALUE}', 2),
            ('data.yml', f'clientSecret:\n  - ${{VALUE}}\n  - {REAL_VALUE}', 1),
            ('client.ini', f'{PASSWORD} =\n  # comment\n  {REAL_VALUE}', 1),
            ('start.sh', f'db_{PASSWORD}=${{PASSWORD}}"${{OTP}}"{REAL_VALUE}', 1),
            ('ci.yml', f'run: |\n  client --{PASSWORD}={REAL_VALUE}', 2),
            ('ci.yml', f'run: db_{PASSWORD}={REAL_VALUE}', 1),
            ('data.yml', f'spring.datasource.{PASSWORD}: |\n  {REAL_VALUE}', 1),
            ('data.yml', f'secret:\n  {PASSWORD}: {REAL_VALUE}', 2),
            ('client.ini', f'[auth]\n{PASSWORD} =\n  {REAL_VALUE}', 2),
            ('start.sh', f'db_{PASSWORD}="${{1}}"/{REAL_VALUE}', 1),
            ('start.sh', f'db_{PASSWORD}=abc\\\n"{REAL_VALUE}"', 1),
        ):
            with self.subTest(path=path, line=line):
                self.track(path, content + '\n')
                result = self.check()
                self.assert_problem(f'{path}:{line}', 'hard-coded', result)
                self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)
                self.track(path, '')

    def test_shell_runtime_values_are_not_literals(self):
        for value in ('\\\n"$(openssl rand -hex 32)"', '${1}', '"${12}"'):
            self.track('start.sh', f'db_{PASSWORD}={value}\n')
            self.assert_clean()
        self.track('ci.yml', f'run: |\n  export db_{PASSWORD}=${{1}}\n')
        self.assert_clean()
        self.track('ci.yml', f'- run: db_{PASSWORD}=${{1}}\n')
        self.assert_clean()

    def test_run_block_does_not_hide_neighboring_config_or_joined_words(self):
        self.track('ci.yml', f'- run: |\n    db_{PASSWORD}=${{1}}"{REAL_VALUE}"\n'
                             f'  env:\n    db_{PASSWORD}: {REAL_VALUE}\n')
        result = self.check()
        for number in (2, 4):
            self.assert_problem(f'ci.yml:{number}', 'hard-coded', result)

    def test_lowercase_shell_and_multiline_assignments_are_redacted(self):
        for path, assignment in (
            ('start.sh', f'export db_{PASSWORD}={REAL_VALUE}'),
            ('guide.md', f'export db_{PASSWORD}={REAL_VALUE}'),
            ('start.sh', f'{PASSWORD}=\\\n{REAL_VALUE}'),
            ('start.sh', f'db_{PASSWORD}=ab\\\n{REAL_VALUE}'),
            ('start.sh', f'db_{PASSWORD}=${{1}}{REAL_VALUE}'),
            ('start.sh', f'db_{PASSWORD}=${{1:-{REAL_VALUE}}}'),
            ('start.sh', f'{PASSWORD}="\n{REAL_VALUE}\n"'),
            ('ci.yml', f'run: client_api_key={REAL_VALUE}'),
            ('settings.yml', f'{PASSWORD}:\n  {REAL_VALUE}'),
            ('settings.yml', f'{PASSWORD}: |-\n  {REAL_VALUE}'),
            ('settings.yml', f'{PASSWORD}: >-\n  my private {REAL_VALUE}'),
            ('settings.yml', f'{PASSWORD}: |\n  my\n  {REAL_VALUE}'),
            ('Main.kt', f'val {PASSWORD}: String =\n    "{REAL_VALUE}"'),
            ('Main.kt', f'val {PASSWORD} = """\n{REAL_VALUE}\n"""'),
            ('data.json', f'"{PASSWORD}":\n  "{REAL_VALUE}"'),
        ):
            with self.subTest(path=path):
                self.track(path, 'first\n' + assignment + '\n')
                result = self.check()
                self.assert_problem(f'{path}:2', 'hard-coded', result)
                self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)
                self.track(path, '')

    def test_multiline_quoted_workflow_secret_is_reported_on_the_assignment(self):
        self.track('ci.yaml', f'- run: |\n    export db_{PASSWORD}="\n    {REAL_VALUE}"\n')
        result = self.check()
        self.assert_problem('ci.yaml:2', 'hard-coded', result)
        self.assertNotIn(REAL_VALUE, result.stdout + result.stderr)

    def test_quoted_assignments_are_reported_without_echoing_the_value(self):
        for line in (
            f'val {PASSWORD} = "{REAL_VALUE}"',
            f'val {PASSWORD}: String = "{REAL_VALUE}"',
            f'const val SERVER_{PASSWORD.upper()} = "{REAL_VALUE}"',
            f'connect(serverPassword = "{REAL_VALUE}")',
            f'"{PASSWORD}": "{REAL_VALUE}"',
            f"{PASSWORD}: '{REAL_VALUE}'",
            f'val passphrase = "{REAL_VALUE}"',
            f'val apiKey = "{REAL_VALUE}"',
            f'val clientSecret = "{REAL_VALUE}"',
            f'ANTHROPIC_AUTH_TOKEN="{REAL_VALUE}"',
            f'"ANTHROPIC_AUTH_TOKEN": "{REAL_VALUE}"',
        ):
            with self.subTest(line):
                self.track("notes.txt", f"first\n{line}\n")
                result = self.check()
                self.assert_problem("notes.txt:2", "hard-coded", result)
                self.assertNotIn(REAL_VALUE, result.stdout)

    def test_unquoted_shell_assignments_are_reported(self):
        for line in (
            f"OPENCODE_SERVER_{PASSWORD.upper()}={REAL_VALUE}",
            f"export OPENCODE_SERVER_{PASSWORD.upper()}={REAL_VALUE}",
            f"ANTHROPIC_AUTH_TOKEN={REAL_VALUE} opencode serve",
        ):
            with self.subTest(line):
                self.track("start.sh", f"{line}\n")
                self.assert_problem("start.sh:1", "hard-coded")

    def test_unquoted_config_values_are_reported(self):
        for path, line in (
            ("settings.yml", f"{PASSWORD}: {REAL_VALUE}"),
            ("app.properties", f"storePassword={REAL_VALUE}"),
            (".env.example", f"db_{PASSWORD}={REAL_VALUE}"),
        ):
            with self.subTest(path):
                self.track(path, f"{line}\n")
                self.assert_problem(f"{path}:1", "hard-coded")

    def test_placeholders_pass(self):
        for line in (
            f'val {PASSWORD} = ""',
            f'val {PASSWORD} = "{PASSWORD}"',
            f'val {PASSWORD} = "changeme"',
            f'val {PASSWORD} = "test-{PASSWORD}"',
            f'val {PASSWORD} = "fake_secret"',
            f'val {PASSWORD} = "testPassword"',
            f'val {PASSWORD} = "your-{PASSWORD}-here"',
            f'val {PASSWORD} = "example"',
            f'val {PASSWORD} = "***"',
            f'val {PASSWORD} = "<{PASSWORD}>"',
            f'val {PASSWORD} = "$value"',
            f'val {PASSWORD} = "${{config.value}}"',
            f'{PASSWORD}: "{{{{ secrets.VALUE }}}}"',
            '"ANTHROPIC_AUTH_TOKEN": "<Z.AI key>"',
        ):
            with self.subTest(line):
                self.track("notes.txt", f"{line}\n")
                self.assert_clean()

    def test_a_placeholder_word_is_not_a_loophole(self):
        for value in (f"test-{REAL_VALUE}", f"fake{REAL_VALUE}", "test1234", f"<{REAL_VALUE}"):
            with self.subTest(value):
                self.track("notes.txt", f'val {PASSWORD} = "{value}"\n')
                self.assert_problem("notes.txt:1", "hard-coded")

    LITERALS_SHAPED_LIKE_PLACEHOLDERS = (
        "$ecret123",
        "$ecret-123",
        "<abc123>",
        "<abc123",
        "<abc>xyz123",
        "{abc123}",
        "{abc123",
        "{abc}xyz123",
        "${abc123}",
        "${abc123",
        "${name}xyz123",
        "${X:-Tr0ub4dor}",
        "{{abc123}}",
    )

    def test_a_first_character_is_not_a_loophole_in_config_values(self):
        for path, separator in (("settings.yml", ": "), ("app.properties", "=")):
            for value in self.LITERALS_SHAPED_LIKE_PLACEHOLDERS:
                with self.subTest(path=path, value=value):
                    self.track(path, f"{PASSWORD}{separator}{value}\n")
                    self.assert_problem(f"{path}:1", "hard-coded")

    def test_a_first_character_is_not_a_loophole_in_shell_values(self):
        for value in self.LITERALS_SHAPED_LIKE_PLACEHOLDERS:
            with self.subTest(value=value):
                self.track("start.sh", f"{PASSWORD.upper()}={value}\n")
                self.assert_problem("start.sh:1", "hard-coded")

    def test_a_first_character_is_not_a_loophole_in_quoted_values(self):
        for value in self.LITERALS_SHAPED_LIKE_PLACEHOLDERS:
            with self.subTest(value=value):
                self.track("notes.txt", f'val {PASSWORD} = "{value}"\n')
                self.assert_problem("notes.txt:1", "hard-coded")

    def test_a_first_character_is_not_a_loophole_in_url_passwords(self):
        for value in ("$ecret123", "${abc123}", "<abc123>", "{abc123}"):
            with self.subTest(value=value):
                self.track("notes.txt", f"https://u:{value}@server.io\n")
                self.assert_problem("notes.txt:1", "URL")

    def test_a_config_value_is_not_a_command(self):
        for path, line in (
            ("settings.yml", f"{PASSWORD}: $(abc123)"),
            ("app.properties", f"{PASSWORD}=$(abc123)"),
        ):
            with self.subTest(path):
                self.track(path, f"{line}\n")
                self.assert_problem(f"{path}:1", "hard-coded")

    def test_an_unbalanced_command_is_not_a_command(self):
        self.track("start.sh", f"{PASSWORD.upper()}=$(abc123\n")
        self.assert_problem("start.sh:1", "hard-coded")

    def test_placeholder_forms_pass_in_config_values(self):
        for value in (
            "$NAME",
            "${name}",
            "<name>",
            "<your value here>",
            "{name}",
            "{{ secrets.VALUE }}",
            "${{ secrets.VALUE_2 }}",
        ):
            for path, separator in (("settings.yml", ": "), ("app.properties", "=")):
                with self.subTest(path=path, value=value):
                    self.track(path, f"{PASSWORD}{separator}{value}  # note\n")
                    self.assert_clean()

    def test_placeholder_forms_pass_in_shell_values(self):
        for value in (
            "$NAME",
            "${name}",
            "<name>",
            "<your value here>",
            "{name}",
            "$(cat file)",
            "$(cat $(ls dir))",
            "$(od -An -N16 /dev/urandom | tr -d ' \\n')",
            "${NAME:-}",
            "${NAME:?not set}",
        ):
            with self.subTest(value=value):
                self.track("start.sh", f"{PASSWORD.upper()}={value}\n")
                self.assert_clean()

    def test_a_literal_next_to_a_command_is_reported(self):
        for value in (
            "$(true)literal123",
            "$(cat file)literal123",
            '"$(true)literal123"',
            '"$(true)"literal123',
            '$(true)"literal123"',
            "$(true)$(true)",
            "literal123$(true)",
            '"literal123$(true)"',
            "'$(true)'",
            "'$(cat file)'",
        ):
            with self.subTest(value=value):
                self.track("start.sh", f"{PASSWORD.upper()}={value}\n")
                self.assert_problem("start.sh:1", "hard-coded")

    def test_a_quoted_command_outside_a_shell_statement_is_reported(self):
        for path, line in (
            ("settings.yml", f'{PASSWORD}: "$(abc123)"'),
            ("settings.yml", f'{PASSWORD.upper()}: "$(abc123)"'),
            ("app.properties", f'{PASSWORD}="$(abc123)"'),
            ("Main.kt", f'val {PASSWORD} = "$(abc123)"'),
            ("Main.kt", f'const val {PASSWORD.upper()} = "$(abc123)"'),
        ):
            with self.subTest(path=path, line=line):
                self.track(path, f"{line}\n")
                self.assert_problem(f"{path}:1", "hard-coded")

    def test_a_whole_command_passes_quoted_or_not(self):
        upper = PASSWORD.upper()
        for path, line in (
            ("start.sh", f'{upper}="$(cat file)"'),
            ("start.sh", f'{upper}="$(cat "file")"'),
            ("start.sh", f'{upper}="$(cat file)" ./run'),
            ("start.sh", f'{upper}="$(cat file)"; next'),
            ("start.sh", f"{upper}=$(cat file); next"),
            ("start.sh", f"{upper}=$(cat file) && next"),
            ("start.sh", f'{PASSWORD}="$(cat file)"'),
            ("ci.yml", f'      - run: SIGNING_{upper}="$(cat file)" ./gradlew'),
        ):
            with self.subTest(path=path, line=line):
                self.track(path, f"{line}\n")
                self.assert_clean()

    def test_a_literal_after_a_quoted_placeholder_is_reported(self):
        for value in (
            '"$VALUE"literal123',
            "'$VALUE'literal123",
            '"$VALUE"\'literal123\'',
            '"$VALUE""literal123"',
            '"$VALUE"-literal123',
            '"$VALUE".literal123',
            '"$VALUE"\\literal123',
            '"$VALUE"\\nliteral123',
            '"<name>"literal123',
            '""literal123',
        ):
            for name in (PASSWORD.upper(), PASSWORD):
                with self.subTest(name=name, value=value):
                    self.track("start.sh", f"{name}={value}\n")
                    self.assert_problem("start.sh:1", "hard-coded")

    def test_a_quoted_placeholder_ending_its_word_passes(self):
        upper = PASSWORD.upper()
        for path, line in (
            ("start.sh", f'{upper}="$VALUE"'),
            ("start.sh", f"{upper}='$VALUE'"),
            ("start.sh", f'{upper}="$VALUE" ./run'),
            ("start.sh", f'{upper}="$VALUE";'),
            ("start.sh", f'{upper}="$VALUE" | next'),
            ("Main.kt", f'connect({PASSWORD} = "$value",'),
            ("Main.kt", f'connect({PASSWORD} = "$value")'),
            ("Main.kt", f'val {PASSWORD} = "test-{PASSWORD}".toCharArray()'),
            ("a.json", f'{{"{PASSWORD}": "<value>"}}'),
            ("a.json", f'["{PASSWORD}": "<value>"]'),
            ("a.xml", f'<item {PASSWORD}="<value>"/>'),
            ("a.xml", f'<item {PASSWORD}="<value>">'),
            ("a.md", f'Set `{PASSWORD} = "<value>"` first.'),
            ("a.md", f'Set {PASSWORD} = "<value>". Then go.'),
            ("writer.py", f"""out.write('{upper} = "$value"\\n')"""),
        ):
            with self.subTest(path=path, line=line):
                self.track(path, f"{line}\n")
                self.assert_clean()

    def test_a_config_file_without_shell_holds_no_commands(self):
        upper = PASSWORD.upper()
        for path in (
            "app.properties", "app.ini", "app.toml", "app.conf", "app.cfg",
            "prod.env", ".env.example",
        ):
            for value in ("$(abc123)", '"$(abc123)"'):
                with self.subTest(path=path, value=value):
                    self.track(path, f"{upper}={value}\n")
                    self.assert_problem(f"{path}:1", "hard-coded")

    def test_a_shell_step_in_either_yaml_suffix_may_run_a_command(self):
        upper = PASSWORD.upper()
        for path in ("ci.yml", "ci.yaml"):
            for value in ("$(cat file)", '"$(cat file)"'):
                with self.subTest(path=path, value=value):
                    self.track(path, f"      - run: SIGNING_{upper}={value} ./gradlew\n")
                    self.assert_clean()

    def test_a_shell_step_in_a_workflow_may_run_a_command(self):
        self.track("ci.yml", f"      - run: SIGNING_{PASSWORD.upper()}=$(cat file) ./gradlew\n")
        self.assert_clean()

    def test_code_that_is_not_an_assignment_passes(self):
        self.track(
            SOURCE,
            f"val {PASSWORD}: String\n"
            f"val {PASSWORD} = readLine()\n"
            f"val {PASSWORD}Hint = \"Your {PASSWORD}\"\n"
            f'val tokenCount = "3"\n'
            f'if ({PASSWORD} == "generated") return\n'
            f'authPassword("user", "generated")\n'
            f'env.get("ANTHROPIC_AUTH_TOKEN")\n'
            f"keyPassword = System.getenv(\"KEY\")\n",
        )
        self.track(
            "start.sh",
            f"{PASSWORD.upper()}=$(cat)\n"
            f"OPENCODE_SERVER_{PASSWORD.upper()}=\"$VALUE\"\n",
        )
        self.track(
            "ci.yml",
            f"{PASSWORD}: ${{{{ secrets.VALUE }}}}\n"
            f"storePassword: ${{{{ secrets.STORE }}}}\n",
        )
        self.track("guide.md", f"The {PASSWORD}: never put it on the command line.\n")
        self.assert_clean()


class ServerAddresses(GitRepoCase):
    script = "check_boundaries.py"

    def test_literal_addresses_are_reported_without_echoing_them(self):
        address = join("192.168", ".1.", "44")
        for line in (
            f"ssh ace@{address}",
            f"http://{address}:4096",
            f'val host = "{address}"',
            f"server: {address}",
        ):
            with self.subTest(line):
                self.track("notes.txt", f"{line}\n")
                result = self.check()
                self.assert_problem("notes.txt:1", "server address", result)
                self.assertNotIn(address, result.stdout)

    def test_non_server_addresses_pass(self):
        for line in (
            "http://127.0.0.1:4096",
            "bind 0.0.0.0",
            "host = 0.0.0.0",
            'val host = "127.0.0.1"',
            "http://10.0.2.2:4096",
            "http://192.0.2.10",
            "ssh user@198.51.100.7",
            "http://203.0.113.9:4096",
            "version = 1.2.3.4",
            "gradle 9.8.2.1 ok",
            "http://999.1.1.1",
        ):
            with self.subTest(line):
                self.track("notes.txt", f"{line}\n")
                self.assert_clean()


class FileSelection(GitRepoCase):
    script = "check_boundaries.py"

    def secret_line(self):
        return f"{TOKENS['GitHub personal']}\n"

    def test_ignored_files_are_not_scanned(self):
        self.write(".gitignore", "local.properties\n")
        self.git("add", ".gitignore")
        self.write("local.properties", self.secret_line())
        self.assert_clean()

    def test_untracked_files_that_are_not_ignored_are_scanned(self):
        self.write("new.txt", self.secret_line())
        self.assert_problem("new.txt:1", "token")

    def test_no_path_is_exempt(self):
        for path in (
            "scripts/tests/samples.py",
            "scripts/check_boundaries.py",
            "docs/example.md",
            "core/testing/src/main/resources/fixtures/a.json",
            "core/model/src/test/kotlin/ATest.kt",
        ):
            with self.subTest(path):
                self.track(path, self.secret_line())
                self.assert_problem(f"{path}:1", "token")
                self.git("rm", "--force", "--quiet", "--", path)

    def test_a_tracked_file_deleted_from_disk_is_skipped(self):
        target = self.track("gone.txt", "text\n")
        target.unlink()
        self.assert_clean()

    def test_tracked_symlinks_are_skipped(self):
        outside = self.base / "outside.txt"
        outside.write_text(self.secret_line(), encoding="utf-8")
        (self.root / "link.txt").symlink_to(outside)
        self.git("add", "link.txt")
        self.assert_clean()

    def test_a_ci_workflow_shape_passes(self):
        self.track(
            ".github/workflows/ci.yml",
            "permissions:\n"
            "  contents: read\n"
            "jobs:\n"
            "  checks:\n"
            "    steps:\n"
            f"      - uses: actions/checkout@{'0123456789abcdef' * 2}01234567 # v7\n"
            "        with:\n"
            "          token: ${{ secrets.GITHUB_TOKEN }}\n"
            "      - run: python3 scripts/check_strings.py\n"
            "        env:\n"
            "          SIGNING_KEY_PASSWORD: ${{ secrets.SIGNING_KEY_PASSWORD }}\n"
            "          secrets: inherit\n",
        )
        self.assert_clean()

    def test_a_name_with_spaces_and_unicode_is_reported_verbatim(self):
        self.track("docs/şifre notları.txt", self.secret_line())
        self.assert_problem("docs/şifre notları.txt:1", "token")

    def test_reports_are_sorted_and_cover_every_problem(self):
        self.track("b.txt", self.secret_line())
        self.track("a.txt", "ok\n" + self.secret_line())
        self.track(SOURCE, "import android.os.Bundle\n")
        lines = self.check().stdout.splitlines()
        locations = [line.split(": ")[0] for line in lines if ": " in line]
        self.assertEqual(locations, ["a.txt:2", "b.txt:1", f"{SOURCE}:1"])


if __name__ == "__main__":
    unittest.main()
