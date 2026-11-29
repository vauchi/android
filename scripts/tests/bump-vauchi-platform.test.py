#!/usr/bin/env python3
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
"""A platform bump moves the build file and every strict Gradle lock together."""

import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "bump-vauchi-platform.sh"

BUILD = """dependencies {
        implementation("app.vauchi:vauchi-platform:0.111.0")
        screenshotTestImplementation("app.vauchi:vauchi-platform:0.111.0")
        implementation("net.java.dev.jna:jna:5.14.0@aar")
}
"""
LOCK = """# This is a Gradle generated file for dependency locking.
androidx.core:core:1.13.1=debugCompileClasspath,releaseRuntimeClasspath
app.vauchi:vauchi-platform:0.111.0=debugCompileClasspath,releaseRuntimeClasspath
net.java.dev.jna:jna:5.14.0=debugCompileClasspath,releaseRuntimeClasspath
empty=
"""
LOCK_WITHOUT_THE_PLATFORM = """# This is a Gradle generated file for dependency locking.
app.vauchi:contract:0.102.0=releaseRuntimeClasspath
empty=
"""


class BumpVauchiPlatformTests(unittest.TestCase):
    def setUp(self):
        self.scratch = tempfile.TemporaryDirectory()
        self.root = Path(self.scratch.name)
        self.build = self.root / "app/build.gradle.kts"
        self.lock = self.root / "app/gradle.lockfile"
        self.display_lock = self.root / "display/gradle.lockfile"
        self.build.parent.mkdir(parents=True)
        self.display_lock.parent.mkdir(parents=True)
        self.build.write_text(BUILD, encoding="utf-8")
        self.lock.write_text(LOCK, encoding="utf-8")
        self.display_lock.write_text(LOCK_WITHOUT_THE_PLATFORM, encoding="utf-8")

    def tearDown(self):
        self.scratch.cleanup()

    def bump_to(self, version):
        return subprocess.run(
            ["sh", str(SCRIPT), version, str(self.root)],
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
        )

    def test_the_build_file_and_its_lock_name_the_new_version(self):
        result = self.bump_to("0.112.0")

        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            self.build.read_text(encoding="utf-8"), BUILD.replace("0.111.0", "0.112.0")
        )
        self.assertEqual(
            self.lock.read_text(encoding="utf-8"), LOCK.replace("0.111.0", "0.112.0")
        )

    def test_a_lock_that_does_not_name_the_platform_is_left_alone(self):
        self.bump_to("0.112.0")

        self.assertEqual(
            self.display_lock.read_text(encoding="utf-8"), LOCK_WITHOUT_THE_PLATFORM
        )

    def test_it_prints_the_files_it_changed_for_the_job_to_stage(self):
        result = self.bump_to("0.112.0")

        self.assertEqual(
            result.stdout.splitlines(), ["app/build.gradle.kts", "app/gradle.lockfile"]
        )

    def test_a_lock_on_another_version_than_the_build_file_fails_the_bump(self):
        self.lock.write_text(LOCK.replace("0.111.0", "0.110.0"), encoding="utf-8")

        result = self.bump_to("0.112.0")

        self.assertEqual(result.returncode, 1)
        self.assertIn("app/gradle.lockfile", result.stderr)
        self.assertIn("0.110.0", result.stderr)

    def test_a_build_file_without_the_platform_fails_the_bump(self):
        self.build.write_text("dependencies {}\n", encoding="utf-8")

        result = self.bump_to("0.112.0")

        self.assertEqual(result.returncode, 1)
        self.assertIn("app/build.gradle.kts", result.stderr)

    def test_a_version_that_is_not_a_version_is_refused_and_changes_nothing(self):
        for version in ["", "0.112.0|x", "v0.112.0", "0.112.0\n1"]:
            with self.subTest(version=version):
                result = self.bump_to(version)

                self.assertEqual(result.returncode, 2)
                self.assertEqual(self.build.read_text(encoding="utf-8"), BUILD)
                self.assertEqual(self.lock.read_text(encoding="utf-8"), LOCK)


if __name__ == "__main__":
    unittest.main()
