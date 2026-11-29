#!/bin/sh
# SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Runs python3 with defusedxml importable: the system interpreter when it
# has the package, otherwise through uv, which fetches the pinned version
# without touching the host's Python (vauchi/private#1438). The runner is
# a shared shell host, so the job installs nothing into it.
#
# Usage: python-defusedxml.sh <python arguments...>
set -eu

if python3 -c 'import defusedxml' 2>/dev/null; then
    exec python3 "$@"
fi
if command -v uv >/dev/null 2>&1; then
    exec uv run -q --no-project --with defusedxml==0.7.1 python3 "$@"
fi
echo "python-defusedxml: needs python3 with defusedxml, or uv to fetch it" >&2
exit 2
