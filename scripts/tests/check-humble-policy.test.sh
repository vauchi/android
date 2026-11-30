#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
APP_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$scratch/bin" "$scratch/app checkout"
cat > "$scratch/bin/python3" <<'PYTHON'
#!/bin/sh
printf '%s\n' "$PWD" "$@" > "$POLICY_CALLS"
exit "${POLICY_EXIT:-0}"
PYTHON
chmod +x "$scratch/bin/python3"
export PATH="$scratch/bin:$PATH" POLICY_CALLS="$scratch/calls"
export CI_PROJECT_NAME=android-app CI_PROJECT_DIR="$scratch/app checkout"
passed=0
failed=0
expect() {
    if "$@"; then passed=$((passed + 1)); else
        printf 'FAIL: %s\n' "$*" >&2
        failed=$((failed + 1))
    fi
}
run() {
    : > "$POLICY_CALLS"
    result=0
    bash "$APP_ROOT/scripts/check-humble-policy.sh" "$@" > "$scratch/output" 2>&1 || result=$?
}
for mode in mr release; do
    run "$mode"
    expect test "$result" -eq 0
    printf '%s\n' "$CI_PROJECT_DIR" .ratchet-scripts/humble_check.py \
        --repo android --repo-path "$CI_PROJECT_DIR" \
        --config .ratchet-scripts/humble_check_rules.json \
        --check .ratchet-scripts/humble_check.baseline.json > "$scratch/expected"
    if [[ "$mode" == release ]]; then printf '%s\n' --require-zero >> "$scratch/expected"; fi
    expect cmp "$scratch/expected" "$POLICY_CALLS"
done
export POLICY_EXIT=8
run mr
expect test "$result" -eq 8
unset POLICY_EXIT
run unknown
expect test "$result" -eq 2
expect test ! -s "$POLICY_CALLS"
run
expect test "$result" -eq 2
expect test ! -s "$POLICY_CALLS"
run ''
expect test "$result" -eq 2
expect test ! -s "$POLICY_CALLS"
run mr unexpected
expect test "$result" -eq 2
expect test ! -s "$POLICY_CALLS"
export CI_PROJECT_DIR=''
run mr
expect test "$result" -ne 0
expect test ! -s "$POLICY_CALLS"
printf '%s passed, %s failed\n' "$passed" "$failed"
test "$failed" -eq 0
