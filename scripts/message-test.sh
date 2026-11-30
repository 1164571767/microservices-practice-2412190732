#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
export PYTHONUTF8=1
cd "$ROOT"
exec "${PYTHON:-python3}" scripts/message_test.py "$@"
