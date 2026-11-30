#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail
case "${1:-mr}" in
    mr) set -- ;;
    release) set -- --require-zero ;;
    *) echo 'Usage: check-humble-policy.sh [mr|release]' >&2; exit 2 ;;
esac
: "${CI_PROJECT_DIR:?CI_PROJECT_DIR must select the application checkout}"
cd "$CI_PROJECT_DIR"
# The pinned rule registry calls this policy android. A GitLab project
# rename must not change its rule selection or debt budget.
python3 .ratchet-scripts/humble_check.py \
    --repo android \
    --repo-path "$CI_PROJECT_DIR" \
    --config .ratchet-scripts/humble_check_rules.json \
    --check .ratchet-scripts/humble_check.baseline.json "$@"
