#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the real consumer gate with CI's configuration cache enabled."""

from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]


class DisplayDependencyGuardTest(unittest.TestCase):
    def run_guard(self, cache, *args):
        return subprocess.run(
            [str(ROOT / "gradlew"), "--configuration-cache", "--console=plain",
             "--project-cache-dir", str(cache), *args, ":app:verifyDisplayDependency"],
            cwd=ROOT, capture_output=True, text=True, timeout=180, check=False,
        )

    def test_real_guard_stores_and_reuses_configuration_cache(self):
        with tempfile.TemporaryDirectory(prefix="display-guard-") as temp:
            cache = Path(temp) / "cache"
            first = self.run_guard(cache)
            self.assertEqual(0, first.returncode, first.stdout[-4000:] + first.stderr[-4000:])
            self.assertIn("Configuration cache entry stored", first.stdout)
            second = self.run_guard(cache)
            self.assertEqual(0, second.returncode, second.stdout[-4000:] + second.stderr[-4000:])
            self.assertIn("Reusing configuration cache", second.stdout)
            self.assertIn(":app:verifyDisplayDependency", second.stdout)

    def test_legacy_project_is_refused_in_each_added_variant(self):
        for scope, classpath in [
            ("releaseImplementation", "releaseRuntimeClasspath"),
            ("testImplementation", "debugUnitTestRuntimeClasspath"),
            ("androidTestImplementation", "debugAndroidTestRuntimeClasspath"),
        ]:
            with self.subTest(scope=scope), tempfile.TemporaryDirectory(prefix="display-guard-") as temp:
                directory = Path(temp)
                init = directory / "legacy.gradle"
                # Isolate producer identity; keep strict external dependency locks unchanged.
                init.write_text(
                    "gradle.afterProject { project ->\n"
                    "  if (project.path == ':app') {\n"
                    "    def legacy = project.dependencies.project(path: ':display')\n"
                    "    legacy.transitive = false\n"
                    f"    project.dependencies.add('{scope}', legacy)\n"
                    "  }\n}\n"
                )
                result = self.run_guard(directory / "cache", "-I", str(init))
                self.assertNotEqual(0, result.returncode, "legacy display producer was accepted")
                self.assertIn(classpath + " must consume the published android-display artifact",
                              result.stdout + result.stderr)

    def test_an_unresolvable_display_cannot_report_success(self):
        with tempfile.TemporaryDirectory(prefix="display-guard-") as temp:
            directory = Path(temp)
            init = directory / "missing.gradle"
            init.write_text(
                "gradle.afterProject { project ->\n"
                "  if (project.path == ':app') {\n"
                "    project.configurations.configureEach {\n"
                "      resolutionStrategy.force('app.vauchi:android-display:0.0.0-guard-unavailable')\n"
                "    }\n  }\n}\n"
            )
            result = self.run_guard(directory / "cache", "--offline", "-I", str(init))
            self.assertNotEqual(0, result.returncode, "unresolvable display was accepted")
            self.assertIn("0.0.0-guard-unavailable", result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
