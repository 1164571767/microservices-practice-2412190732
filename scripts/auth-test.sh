#!/usr/bin/env bash
# Run against a demo stack. Each run registers one disposable OWNER account.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
if [[ -n "${PYTHON:-}" ]]; then
  python_bin="$PYTHON"
elif command -v python3 >/dev/null 2>&1 && python3 -c 'import sys; sys.exit(sys.version_info < (3, 10))' 2>/dev/null; then
  python_bin=python3
else
  python_bin=python
fi
if ! command -v "$python_bin" >/dev/null 2>&1; then
  echo 'FAIL Python 3.10+ is required' >&2
  exit 1
fi
exec "$python_bin" -X utf8 - <<'PY'
import json
import os
from pathlib import Path
import secrets
import sys
from urllib.error import HTTPError, URLError
from urllib.request import HTTPRedirectHandler, Request, build_opener


class RejectRedirects(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


settings = {}
env_file = Path(".env")
if env_file.is_file():
    for line in env_file.read_text(encoding="utf-8-sig").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            name, value = line.split("=", 1)
            settings[name.strip()] = value.strip().strip("\"'")
settings.update(os.environ)
base = (settings.get("GATEWAY_URL") or f"http://127.0.0.1:{settings.get('APP_PORT') or '8080'}").rstrip("/")
opener = build_opener(RejectRedirects())
passed = 0


def check(method, endpoint, expected, *, data=None, token=None, headers=None, code=None, label=None):
    global passed
    path = endpoint.split("?", 1)[0]
    request = Request(base + endpoint, method=method, headers=headers or {})
    if data is not None:
        request.data = json.dumps(data).encode()
        request.add_header("Content-Type", "application/json")
    if token:
        request.add_header("Authorization", f"Bearer {token}")
    try:
        with opener.open(request, timeout=40) as response:
            status, body = response.status, response.read()
    except HTTPError as response:
        with response:
            status, body = response.code, response.read()
    except (URLError, TimeoutError) as error:
        raise RuntimeError(f"{method} {path}: gateway connection failed") from error
    if status != expected:
        raise RuntimeError(f"{method} {path}: expected HTTP {expected}, got {status}")
    result = None if status == 404 else json.loads(body)
    if code is not None and result.get("code") != code:
        raise RuntimeError(f"{method} {path}: expected error code {code}")
    passed += 1
    details = " | ".join(detail for detail in (code, label) if detail)
    print(f"PASS {status} {method} {path}" + (f" [{details}]" if details else ""), flush=True)
    return result


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def login(username, password):
    tokens = check("POST", "/api/auth/login", 200, data={"username": username, "password": password})
    token = tokens.get("accessToken")
    require(isinstance(token, str) and len(token.split(".")) == 3 and all(token.split(".")),
            "Login did not return a JWT access token")
    return token


def run():
    require(sys.version_info >= (3, 10), "Python 3.10+ is required")
    admin = settings.get("BOOTSTRAP_ADMIN_USERNAME")
    admin_password = settings.get("BOOTSTRAP_ADMIN_PASSWORD")
    require(admin and admin_password, "Set BOOTSTRAP_ADMIN_USERNAME and BOOTSTRAP_ADMIN_PASSWORD in .env or the environment")
    profile = "/api/identity/me"
    employees = "/api/identity/employees?size=1"
    require(check("GET", "/api/health", 200).get("status") == "UP", "Gateway health did not return UP")
    check("GET", profile, 401, code="AUTH_UNAUTHENTICATED")
    spoofed = {"X-User-Id": "forged-id", "X-User-Roles": "ADMIN", "X-Auth-Role": "ADMIN"}
    check("GET", employees, 401, headers=spoofed, code="AUTH_UNAUTHENTICATED", label="forged headers only")

    username = "week09.owner." + secrets.token_hex(6)
    password = secrets.token_urlsafe(24)
    account = check("POST", "/api/auth/register", 201, data={
        "username": username, "password": password, "displayName": "Week 09 owner",
        "phone": "199" + str(secrets.randbelow(10**11)).zfill(11),
    })
    require(account.get("roles") == ["OWNER"], "Registration did not create an OWNER")
    check("POST", "/api/auth/login", 401, data={"username": username, "password": secrets.token_urlsafe(24)},
          code="AUTH_INVALID_CREDENTIALS")
    owner_token = login(username, password)
    current = check("GET", profile, 200, token=owner_token, headers=spoofed)
    require(current.get("id") == account["id"] and current.get("roles") == ["OWNER"],
            "The profile must belong to the authenticated OWNER")
    print("PASS verified OWNER profile (credentials and tokens omitted)", flush=True)

    parts = owner_token.split(".")
    parts[2] = ("A" if parts[2][0] != "A" else "B") + parts[2][1:]
    check("GET", profile, 401, token=".".join(parts), code="AUTH_UNAUTHENTICATED", label="modified signature")
    check("GET", employees, 403, token=owner_token, code="AUTH_FORBIDDEN", label="OWNER")
    check("GET", employees, 403, token=owner_token, headers=spoofed, code="AUTH_FORBIDDEN",
          label="OWNER with forged ADMIN headers")

    admin_token = login(admin, admin_password)
    require("ADMIN" in check("GET", profile, 200, token=admin_token).get("roles", []),
            "The configured test account must have the ADMIN role")
    check("GET", employees, 200, token=admin_token, label="ADMIN")
    check("GET", "/api/owner/clients?size=1", 200, token=admin_token)
    check("GET", "/api/appointment/doctors", 200, token=admin_token)
    check("GET", "/internal/identity", 404, token=admin_token,
          headers={"X-Service-Token": "untrusted"})
    print(f"PASS {passed} HTTP checks through the gateway", flush=True)


try:
    run()
except (RuntimeError, ValueError, KeyError, AttributeError, OSError) as error:
    message = str(error) if type(error) is RuntimeError else "Invalid configuration or gateway response"
    print(f"FAIL {message}", file=sys.stderr)
    sys.exit(1)
PY
