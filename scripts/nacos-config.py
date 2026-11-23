"""Seed PetCare configuration or verify a live gateway refresh against a test peer."""

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[1]
ENV_LEVELS = {"dev": "INFO", "test": "WARN", "prod": "INFO"}
SERVICES = ("identity", "patient", "clinic", "pharmacy", "billing",
            "notification", "reporting", "gateway")
GATEWAY = "gateway-service"
LOG_KEY = "logging.level.com.zjgsu.sfy"
LOG_SETTING = re.compile(
    rf"^{re.escape(LOG_KEY)}[ \t]*=[ \t]*(TRACE|DEBUG|INFO|WARN|ERROR|OFF)(?=[ \t]*\r?$)",
    re.MULTILINE,
)
LOGGER_URL = "http://127.0.0.1:8089/actuator/loggers/com.zjgsu.sfy"
CONFIG_PATH = "/nacos/v3/admin/cs/config"


def local_settings():
    settings = {}
    env_file = ROOT / ".env"
    if env_file.is_file():
        for line in env_file.read_text(encoding="utf-8-sig").splitlines():
            key, sep, value = line.strip().partition("=")
            if sep and not key.startswith("#"):
                value = value.strip()
                if value[:1] in ("'", '"') and value[-1:] == value[:1]:
                    value = value[1:-1]
                else:
                    value = re.split(r"\s+#", value, maxsplit=1)[0]
                settings[key.strip()] = value
    return settings | dict(os.environ)


class Nacos:
    def __init__(self, settings):
        self.base = settings.get("NACOS_API_URL", "http://127.0.0.1:8848").rstrip("/")
        url = urlsplit(self.base)
        if url.scheme != "https" and (url.scheme != "http" or url.hostname not in
                                      {"localhost", "127.0.0.1", "::1"}):
            raise RuntimeError("Use a loopback Nacos API URL or HTTPS for credentials")
        self.token = None
        password = settings.get("NACOS_PASSWORD", "")
        if not password or password.startswith("replace-"):
            raise RuntimeError("Set NACOS_PASSWORD in .env or the process environment")
        login = self.request("/nacos/v3/auth/user/login", {
            "username": settings.get("NACOS_USERNAME", "nacos"), "password": password,
        }, post=True)
        self.token = login.get("accessToken") or (login.get("data") or {}).get("accessToken")
        if not self.token:
            raise RuntimeError("Nacos login did not return an access token")

    def request(self, path, values, *, post=False, missing_ok=False):
        body = urlencode(values)
        headers = {"Content-Type": "application/x-www-form-urlencoded"}
        if self.token:
            headers["accessToken"] = self.token
        request = Request(self.base + path + ("" if post else "?" + body),
                          data=body.encode() if post else None, headers=headers)
        try:
            with urlopen(request, timeout=10) as response:
                result = json.load(response)
        except HTTPError as error:
            if missing_ok and error.code == 404:
                return None
            raise RuntimeError(f"Nacos returned HTTP {error.code} for {path}") from None
        code = result.get("code", 0)
        if missing_ok and code == 20003:
            return None
        if code != 0:
            raise RuntimeError(f"Nacos returned code {code} for {path}")
        return result

    @staticmethod
    def coordinates(environment, service):
        return {
            "namespaceId": "public",
            "groupName": f"PETCARE_CONFIG_{environment}",
            "dataId": f"{service}.properties",
        }

    def get(self, environment, service):
        config = self.request(CONFIG_PATH, self.coordinates(environment, service), missing_ok=True)
        return config["data"]["content"] if config is not None else None

    def publish(self, environment, service, content):
        config = self.coordinates(environment, service)
        result = self.request(CONFIG_PATH, config | {"content": content, "type": "properties"},
                              post=True)
        if result.get("data") is not True:
            raise RuntimeError(f"Nacos did not confirm publication of {config['dataId']}")


def seed(nacos, environments):
    for environment in environments:
        for name in SERVICES:
            service = f"{name}-service"
            data_id = f"{service}.properties"
            group = f"PETCARE_CONFIG_{environment}"
            if nacos.get(environment, service) is None:
                nacos.publish(environment, service, f"{LOG_KEY}={ENV_LEVELS[environment]}\n")
                print(f"CREATED {group}/{data_id} = {ENV_LEVELS[environment]}")
            else:
                print(f"KEPT    {group}/{data_id}")


def docker(*args):
    result = subprocess.run(["docker", *args], cwd=ROOT, text=True, capture_output=True,
                            timeout=90, check=True)
    return result.stdout.strip()


def fingerprint(container):
    return docker("inspect", "--format", "{{.Id}} {{.Image}} {{.State.StartedAt}}", container)


def log_level(container):
    body = json.loads(docker("exec", container, "wget", "-qO-", LOGGER_URL))
    return body.get("configuredLevel")


def wait_until_level(container, expected, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            if log_level(container) == expected:
                return
        except (subprocess.CalledProcessError, ValueError):
            pass
        time.sleep(2)
    raise RuntimeError(f"Logger on {container[:12]} did not reach {expected} within {timeout}s")


@contextmanager
def test_gateway():
    name = "petcare-nacos-config-test"
    try:
        docker("compose", "run", "--detach", "--rm", "--no-deps", "--name", name,
               "-e", "PETCARE_ENV=test", GATEWAY)
    except subprocess.CalledProcessError as error:
        if "is already in use" in (error.stderr or ""):
            raise RuntimeError(f"Another verification owns the {name} container") from None
        raise
    try:
        yield name
    finally:
        docker("stop", name)


def log_setting(content, environment):
    matches = list(LOG_SETTING.finditer(content or ""))
    if len(matches) != 1:
        raise RuntimeError(f"Expected one '{LOG_KEY}=LEVEL' in the {environment} gateway Data ID")
    return matches[0]


def verify(nacos, timeout, gateway_container):
    dev = gateway_container or docker("compose", "ps", "--quiet", GATEWAY)
    if len(dev.splitlines()) != 1 or docker("exec", dev, "printenv", "PETCARE_ENV") != "dev":
        raise RuntimeError("Start one Compose gateway with PETCARE_ENV=dev before verifying")
    with test_gateway() as test:
        original = nacos.get("dev", GATEWAY)
        dev_setting = log_setting(original, "dev")
        dev_level = dev_setting.group(1)
        test_level = log_setting(nacos.get("test", GATEWAY), "test").group(1)
        if dev_level == test_level:
            raise RuntimeError("The dev and test gateway Data IDs need different log levels")
        changed_level = next(level for level in ("DEBUG", "INFO", "WARN")
                             if level not in (dev_level, test_level))
        start, end = dev_setting.span(1)
        changed = original[:start] + changed_level + original[end:]
        wait_until_level(dev, dev_level, timeout)
        wait_until_level(test, test_level, timeout)
        dev_before, test_before = fingerprint(dev), fingerprint(test)
        print(f"PASS service read at startup: dev={dev_level}, test={test_level}", flush=True)
        print(f"     dev container / image / started: {dev_before}", flush=True)
        try:
            if nacos.get("dev", GATEWAY) != original:
                raise RuntimeError("The dev Data ID changed during setup")
            nacos.publish("dev", GATEWAY, changed)
            print(f"     published PETCARE_CONFIG_dev/{GATEWAY}.properties: {changed_level}", flush=True)
            wait_until_level(dev, changed_level, timeout)
            if log_level(test) != test_level:
                raise RuntimeError("The test logger changed when only dev was published")
            print(f"PASS live logger: dev={changed_level}, test={test_level}", flush=True)
        finally:
            current = nacos.get("dev", GATEWAY)
            if current == changed:
                nacos.publish("dev", GATEWAY, original)
                wait_until_level(dev, dev_level, timeout)
                print(f"PASS restored and observed dev={dev_level}", flush=True)
            elif current != original:
                raise RuntimeError("Another writer changed the dev Data ID during the check")
        if log_level(test) != test_level:
            raise RuntimeError("The test logger changed during restoration")
        if fingerprint(dev) != dev_before or fingerprint(test) != test_before:
            raise RuntimeError("A gateway container was restarted or replaced")
        print("PASS container IDs, image IDs and start times stayed unchanged")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    seed_parser = commands.add_parser("seed", help="publish only missing configuration records")
    seed_parser.add_argument("environment", nargs="+", choices=ENV_LEVELS)
    verify_parser = commands.add_parser("verify", help="observe a live dev change and test isolation")
    verify_parser.add_argument("--timeout", type=int, default=120, help="seconds per refresh wait")
    verify_parser.add_argument("--gateway-container", help="use a running dev gateway candidate")
    args = parser.parse_args()
    nacos = Nacos(local_settings())
    if args.command == "seed":
        seed(nacos, args.environment)
    else:
        verify(nacos, args.timeout, args.gateway_container)


if __name__ == "__main__":
    try:
        main()
    except (KeyError, OSError, RuntimeError, ValueError, subprocess.SubprocessError) as error:
        if isinstance(error, subprocess.SubprocessError):
            error = "Docker command failed; check the Compose project and gateway logs"
        print(f"FAIL {error}", file=sys.stderr)
        sys.exit(1)
