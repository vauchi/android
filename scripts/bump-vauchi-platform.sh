#!/bin/sh
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Moves app.vauchi:vauchi-platform to VERSION in app/build.gradle.kts and in
# every Gradle lock that names it, and prints the files it changed.
#
# WHY: locks are strict, so a bump of the build file alone cannot resolve
# and its merge request is red (vauchi/private#1426).
#
# Usage: bump-vauchi-platform.sh VERSION [ROOT]
# Exit: 0 bumped, 1 the tree is not what a bump expects, 2 bad arguments.
set -eu

VERSION="${1-}"
ROOT="${2:-.}"
COORDINATE="app.vauchi:vauchi-platform:"
BUILD_FILE="app/build.gradle.kts"

if [ "$(printf '%s' "$VERSION" | wc -l)" -ne 0 ] ||
    ! printf '%s\n' "$VERSION" | grep -Eqx '[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?'; then
    echo "ERROR: VERSION must look like 1.2.3 or 1.2.3-rc.1" >&2
    exit 2
fi

cd "$ROOT"

if [ ! -f "$BUILD_FILE" ]; then
    echo "ERROR: $BUILD_FILE not found" >&2
    exit 1
fi
OLD_VERSION=$(awk -F"$COORDINATE" 'NF > 1 { split($2, v, "\""); print v[1]; exit }' "$BUILD_FILE")
if [ -z "$OLD_VERSION" ]; then
    echo "ERROR: $BUILD_FILE does not name $COORDINATE" >&2
    exit 1
fi

LOCKS=$(find . -name gradle.lockfile -not -path '*/build/*' -not -path '*/.gradle/*' |
    sed 's|^\./||' | sort)
LOCKS_TO_BUMP=""
for lock in $LOCKS; do
    locked=$(awk -F"$COORDINATE" 'index($0, c) == 1 { split($2, v, "="); print v[1] }' c="$COORDINATE" "$lock")
    [ -n "$locked" ] || continue
    if [ "$locked" != "$OLD_VERSION" ]; then
        echo "ERROR: $lock locks $COORDINATE$locked, $BUILD_FILE names $OLD_VERSION" >&2
        exit 1
    fi
    LOCKS_TO_BUMP="$LOCKS_TO_BUMP $lock"
done

# index/substr, not a regex: the dots of a version match any character.
for file in "$BUILD_FILE" $LOCKS_TO_BUMP; do
    awk -v old="$COORDINATE$OLD_VERSION" -v new="$COORDINATE$VERSION" '{
        out = ""
        while ((at = index($0, old)) > 0) {
            out = out substr($0, 1, at - 1) new
            $0 = substr($0, at + length(old))
        }
        print out $0
    }' "$file" >"$file.bump"
    mv "$file.bump" "$file"
    echo "$file"
done
