#!/usr/bin/env bash
set -Eeuo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd -- "$SCRIPT_DIR/.." && pwd)"
ALLOWLIST="$REPO_ROOT/docs/secret-scan-allowlist.txt"

if [[ ! -f "$ALLOWLIST" ]]; then
    printf 'Missing secret allowlist: %s\n' "$ALLOWLIST" >&2
    exit 2
fi

python - "$ALLOWLIST" <<'PY'
from pathlib import Path
import re
import subprocess
import sys

allowlist_path = Path(sys.argv[1])
allowed_values = [
    line.strip()
    for line in allowlist_path.read_text(encoding="utf-8").splitlines()
    if line.strip() and not line.lstrip().startswith("#")
]
if len(allowed_values) != len(set(allowed_values)):
    print("FAIL: duplicate entries in docs/secret-scan-allowlist.txt", file=sys.stderr)
    raise SystemExit(1)

def git_grep(*args):
    result = subprocess.run(
        ["git", "grep", "--untracked", "-nI", *args, "--", ".", ":!docs/secret-scan-allowlist.txt"],
        text=True,
        capture_output=True,
        check=False,
    )
    if result.returncode not in (0, 1):
        print("FAIL: git grep could not complete", file=sys.stderr)
        raise SystemExit(result.returncode)
    return result.stdout.splitlines()

def is_allowed_location(path):
    return (
        path in {".env.example", "docker-compose.yml"}
        or path.startswith("src/main/resources/db/dev/")
        or path.startswith("src/test/")
        or (path.startswith("simulator/") and Path(path).name.startswith("test_"))
    )

def is_test_code(path):
    return path.startswith("src/test/") or (
        path.startswith("simulator/") and Path(path).name.startswith("test_")
    )

errors = 0
for value in allowed_values:
    matches = git_grep("-F", "-e", value)
    if not matches:
        print("FAIL: stale entry in docs/secret-scan-allowlist.txt", file=sys.stderr)
        errors += 1
        continue
    for match in matches:
        path, line_number, _ = match.split(":", 2)
        if not is_allowed_location(path):
            print(f"FAIL: allowlisted credential occurs outside approved paths: {path}:{line_number}", file=sys.stderr)
            errors += 1

credential_assignment = re.compile(
    r"""(?ix)
    (?:\b[A-Z0-9_]*(?:PASSWORD|PASSWD|SECRETS?|TOKEN)\b|\bAPI_KEY\b|\bX-API-KEY\b)
    [ \t]*[:=][ \t]*
    (?:\$\{[^}]*?:-?)?
    (?:"([^"]+)"|'([^']+)'|([A-Za-z0-9_!@#$%^&*+=~/-]{8,}))
    """
)
raw_token_patterns = [
    re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
    re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}\b"),
    re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b"),
    re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----"),
]

for match in git_grep("-i", "-E", "-e", r"(password|passwd|secret|token|api[_-]?key)|AKIA[0-9A-Z]{16}|eyJ[A-Za-z0-9_-]{10,}\."):
    path, line_number, text = match.split(":", 2)
    candidates = [
        next(group for group in candidate.groups() if group is not None)
        for candidate in credential_assignment.finditer(text)
    ]
    raw_tokens = any(pattern.search(text) for pattern in raw_token_patterns)
    candidates = [
        candidate
        for candidate in candidates
        if candidate not in {"has-password", "app_password"}
        and not re.search(r"[$(){} .]", candidate)
        and not candidate.startswith(("+", "?"))
        and (
            re.search(r"[-_0-9]", candidate)
            or len(candidate) >= 24
        )
    ]
    if not candidates and not raw_tokens:
        continue
    if is_test_code(path):
        continue
    if raw_tokens:
        print(f"FAIL: token or private-key material detected at {path}:{line_number}", file=sys.stderr)
        errors += 1
    for candidate in candidates:
        if candidate not in allowed_values:
            print(f"FAIL: unallowlisted credential literal at {path}:{line_number}", file=sys.stderr)
            errors += 1

if errors:
    raise SystemExit(1)
print(f"PASS: checked {len(allowed_values)} exact dev-only allowlist values; no unapproved credentials found.")
PY
