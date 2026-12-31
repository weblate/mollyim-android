#!/usr/bin/env python3
"""Host half of the isolated "Restore from computer" test: real Collie Pack, real Barkup, one disposable emulator.

The script puts itself in new user, network, mount and PID namespaces, so it needs no root and nothing it starts can
reach another host. Inside there is only loopback and a dummy interface with one private address. All data is made up.

Run with --help for required inputs. Writes summary.txt and network.txt to OUT/<time>/ and removes the emulator disk and all service state.
Nothing secret is printed or kept: secrets stay in memory, where logcat and notifications are compared with them.
"""
import argparse
import base64
import collections
import hashlib
import http.client
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import signal
import socket
import ssl
import struct
import subprocess
import sys
import threading
import time
import traceback

PACK_APP_ID = "im.collie.Pack"
PKG = "im.collie.app.trailblazer"
TEST_PKG = PKG + ".test"
RUNNER = TEST_PKG + "/org.thoughtcrime.securesms.testing.SignalTestRunner"
TEST_CLASS = "org.thoughtcrime.securesms.registration.v2.BarkupFreshRestoreDeviceTest"
EXCHANGE = "barkup-fresh-restore"
MEDIA = f"/data/media/0/Android/data/{PKG}"
HIDDEN_PATHS = ("/run", "/tmp", "/dev/shm", "/dev/bus/usb")
HOST_IP = "192.168.53.1"
ROUTE = f"https://{HOST_IP}:18083"
ADB_PORT = 5047
CONSOLE_PORT = 5580  # The emulator also takes the next port, for adb.
SERIAL = f"emulator-{CONSOLE_PORT}"
IMAGE = "system-images;android-35;google_apis;x86_64"

# Name in Pack's binary folder -> (file in the sidecar folder, expected SHA-256).
SIDECARS = {
    "collie-barkup": ("collie-barkup", "fad364cd175c214720413215132d3c48a914b3f94e5e0010c66d953dfe608957"),
    "colliesocket": ("mollysocket", "e5104a810d8b64401ab0f1dabd49fa83e964bc48bb931b47b59afe5c46888dbc"),
    "collie-whistle": ("collie-whistle", "4b37340d09ba0bfe9bed8f011dae036b80076d67cb7bee9f1b9d76e90d22809d"),
}


class PhaseFailed(Exception):
    pass


class Failed(Exception):
    pass


def require(condition, message):
    if not condition:
        raise Failed(message)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def wait_for(check, what, seconds=30, interval=0.2):
    end = time.monotonic() + seconds
    problem = ""
    while True:
        try:
            result = check()
            if result:
                return result
        except (OSError, subprocess.SubprocessError, ValueError) as error:
            problem = f" ({type(error).__name__})"
        if time.monotonic() > end:
            raise Failed(f"timed out after {seconds} s waiting for {what}{problem}")
        time.sleep(interval)


def listening(port):
    for table in ("/proc/net/tcp", "/proc/net/tcp6"):
        for row in Path(table).read_text().splitlines()[1:]:
            fields = row.split()
            if int(fields[1].rsplit(":", 1)[1], 16) == port and fields[3] == "0A":
                return True
    return False


# ---------------------------------------------------------------------------------------------------- secret scanner

class Scanner:
    """Compares text with the secrets of this run. It reports kinds and counts, never the matched text."""

    TOKEN_RUN = re.compile(r"[A-Za-z0-9]{32,}")

    THREADTIME = re.compile(r"^\d\d-\d\d +\d\d:\d\d:\d\d\.\d+ +\d+ +\d+ +[VDIWEFA] +[^:\n]+: ?", re.M)

    def __init__(self):
        self.exact = collections.defaultdict(set)
        self.compact = collections.defaultdict(set)  # compared without spaces, dashes and case
        self.token_hashes = set()  # Barkup stores SHA-256 of device tokens, so the host can recognise them

    def add(self, kind, value):
        if value:
            self.exact[kind].add(value)

    def add_recovery_key(self, value):
        storage = re.sub(r"[\s-]", "", value).lower()
        # Match AccountEntropyPool.CHARACTER_DISPLAY_MAP as well as the stored key.
        display = storage.replace("o", "#").replace("0", "=")
        self.compact["recovery key"].update((storage, display))

    def add_phone(self, value):
        self.add("phone number", value)
        self.add("phone number", value.lstrip("+"))

    def add_account(self, account):
        """account.json is written by the device test. Fields are found by name; all three must be there."""
        fields = {re.sub(r"[^a-z0-9]", "", key.lower()): value for key, value in account.items()}
        wanted = {
            "recovery key": ("aep", "accountentropypool", "recoverykey"),
            "message body": ("body", "messagebody", "message"),
            "phone number": ("e164", "phonenumber", "phone"),
        }
        for kind, names in wanted.items():
            value = next((fields[name] for name in names if isinstance(fields.get(name), str)), None)
            require(value and len(value) >= 7, f"account.json has no usable {kind} field; its keys: {sorted(account)}")
            if kind == "recovery key":
                self.add_recovery_key(value)
            elif kind == "phone number":
                self.add_phone(value)
            else:
                self.add(kind, value)

    def scan(self, text):
        found = collections.Counter()
        if self.compact:
            # Android repeats the threadtime prefix on each line of a multiline message.
            messages = self.THREADTIME.sub("", text)
            squeezed = re.sub(r"[\s-]", "", messages).lower()
            for kind, values in self.compact.items():
                found[kind] += sum(value in squeezed for value in values)
        for line in text.splitlines():
            for kind, values in self.exact.items():
                found[kind] += sum(value in line for value in values)
            if re.search(r"Bearer\s+[A-Za-z0-9._~+/=-]{8,}", line):
                found["bearer header"] += 1
            if self.token_hashes:
                for run in self.TOKEN_RUN.findall(line):
                    for start in range(len(run) - 31):
                        if hashlib.sha256(run[start:start + 32].encode()).hexdigest() in self.token_hashes:
                            found["device token"] += 1
        return +found

    def redact(self, text, unknown=False):
        """Remove the known secrets; with `unknown`, also anything that looks like a token or a number."""
        for values in self.exact.values():
            for value in values:
                text = text.replace(value, "[redacted]")
        for values in self.compact.values():
            for value in values:
                text = re.sub(r"[\s-]*".join(map(re.escape, value)), "[redacted]", text, flags=re.I)
        # A hash-only token or a key split by log prefixes cannot be removed by literal replacement.
        if self.scan(text):
            return "[redacted]"
        if not unknown:
            return text
        return re.sub(r"(?=[A-Za-z0-9+/=_]*\d)[A-Za-z0-9+/=_]{24,}|\+\d{7,}", "[redacted]", text)


def scanner_self_test():
    scanner = Scanner()
    token = secrets.token_hex(16)
    key = "ab0o" * 16
    scanner.add_account({"e164": "+15555550123", "aep": key, "messageBody": "planted synthetic message"})
    scanner.add("QR token", "PlantedQrToken0123456789abcdefgh")
    scanner.token_hashes.add(hashlib.sha256(token.encode()).hexdigest())
    spaced = " ".join(key.upper()[i:i + 4] for i in range(0, 64, 4))
    displayed = "-".join(["AB=#"] * 16)
    for variant in (key, spaced, displayed, displayed.replace("-", "\n")):
        require(scanner.scan(variant) == {"recovery key": 1}, "scanner missed a recovery key format")
        require(scanner.redact(variant) == "[redacted]", "redaction missed a recovery key format")
    require(scanner.scan("x" * 225 + token) == {"device token": 1}, "scanner missed a late device token")
    logged = "\n".join(["12-27 08:04:03.123  1001  2002 I Restore : AB=#"] * 16)
    require(scanner.scan(logged) == {"recovery key": 1}, "scanner missed a multiline logcat key")
    require(scanner.redact(logged) == "[redacted]", "redaction missed a multiline logcat key")
    require(scanner.redact(token + ".invalid") == "[redacted]", "redaction missed a hash-only device token")
    planted = (f"key {spaced}\nqr=PlantedQrToken0123456789abcdefgh\nbody: planted synthetic message\n"
               f"to 15555550123\nraw{token}tail\nAuthorization: Bearer abcdefgh12345678\n")
    found = scanner.scan(planted)
    expected = {"recovery key", "QR token", "message body", "phone number", "device token", "bearer header"}
    require(set(found) == expected, f"scanner found only {sorted(found)}")
    require(not scanner.scan("ordinary line 1555555 planted\nBearer \n" + "a" * 64), "scanner flagged clean text")
    cleaned = scanner.redact(planted, unknown=True)
    require(not set(scanner.scan(cleaned)) - {"bearer header"}, "redaction left a secret")


# -------------------------------------------------------------------------------------------- instrumentation result

def test_result(output):
    """Read `am instrument -r -w` output. A pass is exactly one test, passed, with nothing failed or skipped.

    Only status reports that name a test are counted: a test may send reports of its own with the same code numbers.
    """
    parts = re.split(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)[ \t\r]*$", output, flags=re.M)
    codes = collections.Counter(int(code) for report, code in zip(parts[::2], parts[1::2])
                                if re.search(r"^INSTRUMENTATION_STATUS: test=", report, re.M))
    result = {"run": codes[1], "passed": codes[0], "failed": codes[-1] + codes[-2], "skipped": codes[-3] + codes[-4],
              "crashed": "Process crashed" in output or "INSTRUMENTATION_FAILED" in output}
    finished = re.search(r"^INSTRUMENTATION_CODE: -1\s*$", output, re.M) is not None
    result["ok"] = (finished and not result["crashed"] and result["run"] == result["passed"] == 1
                    and not result["failed"] and not result["skipped"])
    return result


def result_self_test():
    def output(*codes, end="INSTRUMENTATION_CODE: -1\n"):
        report = "INSTRUMENTATION_STATUS: test=name\nINSTRUMENTATION_STATUS_CODE: {}\n"
        return "".join(report.format(code) for code in codes) + end

    require(test_result(output(1, 0))["ok"], "a passing run was rejected")
    own = "INSTRUMENTATION_STATUS: barkupErrorScreen=words\nINSTRUMENTATION_STATUS_CODE: 0\n"
    require(test_result(output(1, end="") + own + output(0))["ok"], "a test's own status report was counted")
    require(not test_result(output(1, end="") + own + output(-2))["ok"], "a failure after an own report was accepted")
    bad = {"no tests": output(), "failed": output(1, -2), "error": output(1, -1), "assumption skip": output(1, -4),
           "ignored": output(-3), "no final code": output(1, 0, end=""),
           "crash": output(1, end="INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: 0\n"),
           "two tests": output(1, 0, 1, 0)}
    for name, text in bad.items():
        require(not test_result(text)["ok"], f"a run with {name} was accepted")


# ------------------------------------------------------------------------------------------------------- namespaces

def launch(arguments, run):
    """Outer process: start this script again in new namespaces and terminate the child if the parent exits."""
    require(not Path("/.flatpak-info").exists(), "run this on the host (host-exec), not inside the Flatpak")
    command = ["unshare", "--user", "--map-root-user", "--net", "--mount", "--pid", "--fork", "--kill-child",
               "--mount-proc", sys.executable, "-I", os.path.abspath(sys.argv[0]), *sys.argv[1:]]
    environment = {**os.environ, "BFR_RUN": str(run), "BFR_OUTER_NET": os.readlink("/proc/self/ns/net")}
    alive_read, alive_write = os.pipe()  # the script inside sees end of file if this process is killed
    environment["BFR_ALIVE_FD"] = str(alive_read)
    child = subprocess.Popen(command, env=environment, pass_fds=[alive_read])
    os.close(alive_read)

    def forward(received, _frame):  # unshare does not pass signals on, so send them to the script inside
        for pid in Path(f"/proc/{child.pid}/task/{child.pid}/children").read_text().split():
            os.kill(int(pid), received)
    for number in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(number, forward)
    try:
        return child.wait()
    finally:
        os.close(alive_write)


def isolate():
    """Inner process, first step: prove there is no way out, hide host sockets, then add the private network."""
    require(os.readlink("/proc/self/ns/net") != os.environ["BFR_OUTER_NET"], "still in the host network namespace")
    require([name for _, name in socket.if_nameindex()] == ["lo"], "expected a new network namespace with only lo")
    # Unix sockets in these folders lead to the host (DNS resolver, D-Bus, PipeWire, Wayland). USB would reach phones.
    for folder in HIDDEN_PATHS:
        if Path(folder).is_dir():
            subprocess.run(["mount", "-t", "tmpfs", "-o", "mode=0700", "tmpfs", folder], check=True)
    for command in (["link", "set", "lo", "up"], ["link", "add", "bfr0", "type", "dummy"],
                    ["addr", "add", f"{HOST_IP}/24", "dev", "bfr0"], ["link", "set", "bfr0", "up"]):
        subprocess.run(["ip", *command], check=True)
    routes = []
    for family in ("-4", "-6"):
        output = subprocess.run(["ip", "-j", family, "route", "show", "table", "all"], check=True,
                                capture_output=True).stdout
        routes += json.loads(output or "[]")
    outward = [r for r in routes if r.get("dst") == "default" or r.get("gateway")]
    require(not outward, "the namespace has a default or gateway route")
    try:
        socket.create_connection(("1.1.1.1", 443), 3).close()
    except OSError as error:
        return f"no default or gateway route; connect to 1.1.1.1:443 gave {error.strerror}"
    raise Failed("a public address is reachable")


class DnsSink(threading.Thread):
    """Answers every query with "no such name" and counts the names that were asked."""

    def __init__(self):
        super().__init__(daemon=True)
        self.names = collections.Counter()
        self.socket = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.socket.bind((HOST_IP, 53))
        self.start()

    def run(self):
        while True:
            try:
                query, peer = self.socket.recvfrom(4096)
                labels, position = [], 12
                while query[position]:
                    length = query[position]
                    labels.append(query[position + 1:position + 1 + length].decode("ascii", "replace"))
                    position += 1 + length
                self.names[".".join(labels)] += 1
                question = query[12:position + 5]
                self.socket.sendto(query[:2] + struct.pack(">HHHHH", 0x8183, 1, 0, 0, 0) + question, peer)
            except (OSError, IndexError):
                if self.socket.fileno() < 0:
                    return


# ------------------------------------------------------------------------------------------------------------ run

class Run:
    def __init__(self, arguments):
        self.arguments = arguments
        self.out = Path(os.environ["BFR_RUN"])
        self.state = self.out / "state"
        self.scanner = Scanner()
        self.summary_lines = []
        self.pack = self.adb_server = self.emulator = self.logcat = self.capture = None
        self.sink = None
        self.logcat_data = bytearray()
        self.notifications = []
        self.outside = collections.Counter()  # non-local destinations the guest tried
        self.captured_lines = 0
        self.outputs = []  # instrumentation output, scanned but never written
        self.revoked_token = None
        self.redeemed = None
        self.libraries_noted = False

    def note(self, text):
        text = self.scanner.redact(text)
        self.summary_lines.append(text)
        (self.out / "summary.txt").write_text("\n".join(self.summary_lines) + "\n")
        try:
            print(text, flush=True)
        except OSError:  # the caller is gone; summary.txt still gets the line
            pass

    # ------------------------------------------------------------------ environment and Pack

    def prepare(self):
        arguments = self.arguments
        for name in ("home", "data", "config", "cache", "tmp", "bin", "avd"):
            (self.state / name).mkdir(parents=True, mode=0o700, exist_ok=True)
        runtime = Path("/run/bfr")  # short, because Unix socket paths are limited; /run is private here
        runtime.mkdir(mode=0o700)
        self.runtime = runtime
        sdk = arguments.sdk
        self.environment = {
            "PATH": "/usr/bin:/usr/sbin", "LANG": "C.UTF-8", "HOME": str(self.state / "home"),
            "XDG_DATA_HOME": str(self.state / "data"), "XDG_CONFIG_HOME": str(self.state / "config"),
            "XDG_CACHE_HOME": str(self.state / "cache"), "XDG_RUNTIME_DIR": str(runtime),
            "TMPDIR": str(self.state / "tmp"), "ANDROID_TMP": str(self.state / "tmp"),
            "DBUS_SESSION_BUS_ADDRESS": f"unix:path={runtime}/no-session-bus",
            "ANDROID_HOME": str(sdk), "ANDROID_SDK_ROOT": str(sdk), "JAVA_HOME": str(arguments.java),
            "ANDROID_AVD_HOME": str(self.state / "avd"), "ANDROID_ADB_SERVER_PORT": str(ADB_PORT),
            "ADB_MDNS": "0", "ADB_MDNS_AUTO_CONNECT": "0",
        }
        self.note(f"{arguments.pack.name} sha256 {sha256(arguments.pack)}")
        for name, (source, expected) in SIDECARS.items():
            path = arguments.sidecars / source
            actual = sha256(path)
            self.note(f"{name} sha256 {actual}")
            require(actual == expected, f"{name} is not the expected build")
            target = self.state / "bin" / name
            if name == "colliesocket" and arguments.openssl:
                target.write_text(f"#!/bin/sh\nLD_LIBRARY_PATH={shlex.quote(str(arguments.openssl))} exec {shlex.quote(str(path))} \"$@\"\n")
                target.chmod(0o700)
            else:
                target.symlink_to(path)
        self.environment["COLLIE_PACK_BIN_DIR"] = str(self.state / "bin")

    def spawn(self, command, log, **options):
        output = open(log, "ab")
        try:
            return subprocess.Popen(command, env=self.environment, cwd=self.state, stdin=subprocess.DEVNULL,
                                    stdout=output, stderr=output, **options)
        finally:
            output.close()

    def request(self, command, **values):
        with socket.socket(socket.AF_UNIX) as connection:
            connection.settimeout(40)
            connection.connect(str(self.runtime / "app" / PACK_APP_ID / "supervisor.sock"))
            connection.sendall(json.dumps({"cmd": command, **values}).encode() + b"\n")
            reply = json.loads(connection.makefile("rb").readline())
        require(reply.get("ok"), f"Pack refused {command}: {reply.get('error')}")
        return reply

    def status(self):
        return self.request("status")["status"]

    def start_pack(self):
        command = [str(self.arguments.pack), "daemon"]
        missing = subprocess.run(["ldd", command[0]], capture_output=True, text=True).stdout
        if "not found" in missing:  # no WebKitGTK on this host: take it from a Flatpak GNOME runtime
            libraries = self.arguments.pack_libs
            require(libraries, "missing Pack libraries, specify --pack-libs")
            command = [str(libraries / "ld-linux-x86-64.so.2"), "--library-path", str(libraries), *command]
            if not self.libraries_noted:
                self.note(f"Pack's missing libraries are loaded from {libraries}")
                self.libraries_noted = True
        self.pack = self.spawn(command, self.state / "pack.log")

        def ready():
            require(self.pack.poll() is None, "Pack exited")
            return self.status()
        wait_for(ready, "Pack")

    def barkup_ready(self):
        wait_for(lambda: (self.status()["barkup"]["service"] or {}).get("responding")
                 and listening(18083), "Barkup with phone access")

    def phone_access(self, enabled):
        self.request("set_barkup", enabled=enabled, phone=enabled, keep_tunnel=True)
        if enabled:
            self.barkup_ready()
        else:
            wait_for(lambda: not listening(18083) and not listening(18082), "Barkup to stop")

    def stop_process(self, process, name, grace=30):
        if process is None:
            return
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(grace)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(10)
                self.note(f"cleanup: {name} needed SIGKILL")

    def stop_pack(self):
        if self.pack is None:
            return
        barkup = None
        try:
            barkup = (self.status()["barkup"]["service"] or {}).get("pid")
        except (OSError, Failed, ValueError, KeyError):
            pass
        self.stop_process(self.pack, "Pack")
        self.pack = None
        if barkup:
            wait_for(lambda: not Path(f"/proc/{barkup}").exists(), "Barkup to exit")

    # ------------------------------------------------------------------ Barkup as a phone and as its owner

    def offer(self):
        """A fresh QR: the JSON that Pack's window draws, written compactly."""
        offer = self.request("barkup_phone_pair")["detail"]
        require(offer["routes"][0] == ROUTE and offer["url"] == ROUTE, "the QR's first route is not the private one")
        require(offer.get("certificate") and offer.get("token") and "tunnel" not in offer, "unexpected QR fields")
        self.scanner.add("QR token", offer["token"])
        self.remember_tokens()
        return offer, json.dumps(offer, separators=(",", ":"), sort_keys=True, ensure_ascii=False).encode()

    def api(self, offer, method, path, body=None, token=None):
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_verify_locations(cadata=ssl.DER_cert_to_PEM_cert(base64.b64decode(offer["certificate"])))
        connection = http.client.HTTPSConnection("barkup.invalid", 18083, context=context, timeout=10)
        connection.sock = context.wrap_socket(socket.create_connection((HOST_IP, 18083), 10),
                                              server_hostname="barkup.invalid")
        try:
            headers = {"Content-Type": "application/json"}
            if token:
                headers["Authorization"] = "Bearer " + token
            connection.request(method, path, body, headers)
            response = connection.getresponse()
            return response.status, response.read()
        finally:
            connection.close()

    def redeem(self, offer, label="Host check"):
        status, body = self.api(offer, "POST", "/v1/pair/redeem",
                                json.dumps({"token": offer["token"], "label": label}))
        if status != 200:
            return status, None
        reply = json.loads(body)
        self.scanner.add("device token", reply["token"])
        self.remember_tokens()
        return status, reply

    def barkup_cli(self, *arguments):
        root = self.state / "data/collie-pack/barkup"
        environment = {"BARKUP_DATA": str(root / "data"), "BARKUP_STATE_DIR": str(root / "state")}
        return subprocess.run([str(self.state / "bin/collie-barkup"), *arguments], env=environment, check=True,
                              capture_output=True, timeout=20, text=True).stdout

    def devices(self):
        rows = [line.split("\t") for line in self.barkup_cli("devices", "list").splitlines()]
        return {row[0]: row[2] for row in rows}

    def remember_tokens(self):
        path = self.state / "data/collie-pack/barkup/state/.devices.json"
        if path.exists():
            state = json.loads(path.read_text())
            self.scanner.token_hashes.update(state.get("devices", {}).values())
            self.scanner.token_hashes.update(state.get("bootstrap", {}))

    def prepare_restart_checks(self):
        """One redeemed QR and one revoked device, both rejected now; the same must hold after a restart."""
        offer, _ = self.offer()
        status, device = self.redeem(offer, "To revoke")
        require(status == 200, f"first redeem gave {status}")
        again, _ = self.redeem(offer, "Replay")
        require(again == 403, f"second redeem of one QR gave {again}, not 403")
        self.redeemed = offer
        before, _ = self.api(offer, "GET", "/v1/snapshots", token=device["token"])
        require(before == 200, f"new device got {before}")
        keep, _ = self.offer()
        status, self.kept = self.redeem(keep, "Kept")
        require(status == 200, f"redeem gave {status}")
        self.barkup_cli("devices", "revoke", device["device_id"])
        self.revoked_token = device["token"]
        after, _ = self.api(offer, "GET", "/v1/snapshots", token=self.revoked_token)
        require(after in (401, 403), f"revoked device got {after}")
        self.note(f"host pairing: redeem 200; same QR again {again}; device 200 before revoke, {after} after")

    def check_after_restart(self):
        revoked_before = {name for name, state in self.devices().items() if state == "revoked"}
        self.stop_pack()
        require(not listening(18083), "Barkup survived Pack")
        self.start_pack()
        self.barkup_ready()
        replay, _ = self.redeem(self.redeemed, "Replay after restart")
        status, _ = self.api(self.redeemed, "GET", "/v1/snapshots", token=self.revoked_token)
        kept, _ = self.api(self.redeemed, "GET", "/v1/snapshots", token=self.kept["token"])
        revoked_after = {name for name, state in self.devices().items() if state == "revoked"}
        require(replay == 403, f"redeemed QR gave {replay} after restart")
        require(status in (401, 403), f"revoked device got {status} after restart")
        require(kept == 200, f"active device got {kept} after restart")
        require(revoked_before <= revoked_after, "a revocation was lost in the restart")
        self.note(f"after Pack and Barkup restart: redeemed QR {replay}; revoked device {status}; "
                  f"active device {kept}; {len(revoked_after)} device(s) still listed as revoked")

    # ------------------------------------------------------------------ emulator

    def adb(self, *arguments, data=None, timeout=90, check=True):
        result = subprocess.run([str(self.arguments.sdk / "platform-tools/adb"), "-P", str(ADB_PORT), "-s", SERIAL,
                                 *arguments], env=self.environment, input=data, capture_output=True, timeout=timeout,
                                **({} if data is not None else {"stdin": subprocess.DEVNULL}))
        if check:
            require(result.returncode == 0, f"adb {' '.join(arguments[:3])} exited {result.returncode}")
        return result

    def shell(self, command, **options):
        return self.adb("shell", command, **options).stdout.decode("utf-8", "replace").strip()

    def boot(self):
        sdk = self.arguments.sdk
        adb = str(sdk / "platform-tools/adb")
        self.adb_server = self.spawn([adb, "-P", str(ADB_PORT), "nodaemon", "server"], self.state / "adb.log")
        wait_for(lambda: listening(ADB_PORT), "private adb server")
        subprocess.run([str(sdk / "cmdline-tools/latest/bin/avdmanager"), "create", "avd", "-n", "bfr", "-k", IMAGE,
                        "-d", "pixel_5"], env=self.environment, input=b"no\n", check=True, capture_output=True,
                       timeout=120)
        command = [str(sdk / "emulator/emulator"), "-avd", "bfr", "-ports", f"{CONSOLE_PORT},{CONSOLE_PORT + 1}",
                   "-no-window", "-no-audio", "-no-snapshot", "-no-boot-anim", "-gpu", "swiftshader_indirect",
                   "-feature", "-Vulkan", "-feature", "-WiFiPacketStream", "-cores", "3", "-memory", "3072",
                   "-partition-size", "6144", "-camera-back", "none", "-camera-front", "none", "-no-metrics",
                   "-dns-server", HOST_IP]
        started = time.monotonic()
        self.emulator = self.spawn(command, self.state / "emulator.log")

        def booted():
            require(self.emulator.poll() is None, "the emulator exited before boot completed")
            return self.shell("getprop sys.boot_completed", check=False, timeout=15) == "1"
        wait_for(booted, "Android to boot", 600, 2)
        self.note(f"emulator booted in {time.monotonic() - started:.0f} s as {SERIAL} on private adb port {ADB_PORT}")
        self.adb("root")
        wait_for(lambda: self.shell("id -u", check=False, timeout=15) == "0", "root adb", 60)
        wait_for(lambda: self.shell("cmd package path android", check=False).startswith("package:"), "packages", 120)
        self.start_logcat()
        self.start_capture()

    def start_logcat(self):
        self.shell("logcat -b all -G 16M", check=False)
        self.logcat = subprocess.Popen(
            [str(self.arguments.sdk / "platform-tools/adb"), "-P", str(ADB_PORT), "-s", SERIAL, "logcat", "-b", "all",
             "-v", "threadtime"], env=self.environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL)

        def read(stream):
            for block in iter(lambda: stream.read1(65536), b""):
                self.logcat_data.extend(block)
        threading.Thread(target=read, args=(self.logcat.stdout,), daemon=True).start()

    def start_capture(self):
        for attempt in (1, 2, 3):
            try:
                return self.capture_once()
            except Failed as error:
                if attempt == 3:
                    raise
                self.note(f"capture: {error}; starting it again")

    def capture_once(self):
        """Watch, inside the guest, every packet it sends; keep only destinations outside the private networks."""
        require(self.shell("command -v tcpdump", check=False), "the system image has no tcpdump")
        expression = "udp or icmp or icmp6 or (tcp[tcpflags] & tcp-syn != 0) or (ip6 and tcp and ip6[53] & 2 != 0)"
        self.capture = subprocess.Popen(
            [str(self.arguments.sdk / "platform-tools/adb"), "-P", str(ADB_PORT), "-s", SERIAL, "shell",
             f"tcpdump -i any -nn -l -p '{expression}'"], env=self.environment,
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        local = [ipaddress.ip_network(n) for n in ("127.0.0.0/8", "10.0.2.0/24", f"{HOST_IP}/32", "224.0.0.0/4",
                                                    "255.255.255.255/32", "::1/128", "fe80::/10", "fec0::/10",
                                                    "ff00::/8")]
        packet = re.compile(r"(\S+)\s+Out\s+IP6? \S+ > ([0-9a-f.:]+): (\S+)")

        messages = collections.deque(maxlen=5)  # tcpdump's own lines, shown if it stops

        def read(stream):
            for line in stream:
                text = line.decode("utf-8", "replace")
                match = packet.search(text)
                if not match:
                    if " IP" not in text:
                        messages.append(text.strip())
                    continue
                self.captured_lines += 1
                destination, kind = match.group(2), match.group(3)
                port = ""
                try:
                    address = ipaddress.ip_address(destination)
                except ValueError:
                    host, _, port = destination.rpartition(".")
                    try:
                        address = ipaddress.ip_address(host)
                    except ValueError:
                        continue
                if not any(address in network for network in local):
                    protocol = "tcp" if kind.startswith("Flags") else "icmp" if kind.startswith("ICMP") else "udp"
                    self.outside[f"{protocol} {address} {port}".strip()] += 1
        reader = threading.Thread(target=read, args=(self.capture.stdout,), daemon=True)
        reader.start()
        time.sleep(3)
        if self.capture.poll() is not None:
            reader.join(5)
            raise Failed(f"tcpdump stopped with code {self.capture.returncode}: {list(messages)}")

    def guest_connect(self, host, port):
        """Open a TCP connection from the guest, send nothing and close it. Returns the exit code and message."""
        result = self.adb("shell", f"nc -w 5 -W 2 -q 1 {host} {port} </dev/null", check=False, timeout=30)
        return result.returncode, (result.stderr + result.stdout).decode("utf-8", "replace")[:200].strip()

    def guest_connects(self, host, port):
        return self.guest_connect(host, port)[0] == 0

    def check_guest_network(self):
        last = [None]
        def reachable():
            last[0] = self.guest_connect(HOST_IP, 18083)
            return last[0][0] == 0
        try:
            wait_for(reachable, "the emulator to open TCP to Barkup", 180, 2)
        except Failed as error:
            state = self.shell("ip -br link; ip -4 -br addr; cmd wifi status", check=False)
            lines = self.logcat_data.decode("utf-8", "replace").splitlines()
            about = re.compile(r"(?i)dhcp|wlan0|eth0|AndroidWifi|SupplicantState|associat")
            text = state + "\n\n" + "\n".join([line for line in lines if about.search(line)][-300:])
            (self.out / "network-failure.txt").write_text(self.scanner.redact(text, unknown=True) + "\n")
            raise Failed(f"{error}; nc gave {last[0]}; see network-failure.txt")
        require(not self.guest_connects(HOST_IP, 18099), "a closed port looked open, so the check means nothing")
        require(not self.guest_connects("1.1.1.1", 443), "the emulator reached a public address")
        self.shell("ping -c 1 -W 3 bfr-probe.example.com", check=False)
        wait_for(lambda: any(k.startswith("tcp 1.1.1.1 443") for k in self.outside), "the capture to show 1.1.1.1", 15)
        wait_for(lambda: self.sink.names["bfr-probe.example.com"], "the DNS record of the probe", 15)
        self.note(f"guest: TCP to {HOST_IP}:18083 opened; closed port {HOST_IP}:18099 and public 1.1.1.1:443 failed; "
                  "the 1.1.1.1 attempt and the DNS probe were recorded")

    def collect_notifications(self):
        self.notifications.append(self.shell("dumpsys notification --noredact"))

    # ------------------------------------------------------------------ app, files and instrumentation

    def install(self):
        for apk in (self.arguments.app, self.arguments.test):
            self.note(f"apk {apk.name} sha256 {sha256(apk)}")
            self.adb("install", "-r", "-t", str(apk), timeout=600)
        require(f"package:{PKG}" in self.shell("pm list packages").splitlines(), f"the app APK is not {PKG}")
        require(TEST_PKG in self.shell("pm list instrumentation"), "the test APK is not the expected instrumentation")

    def clear(self):
        require(self.shell(f"pm clear {PKG}", timeout=120) == "Success", "pm clear failed")
        self.shell(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS", check=False)

    def push(self, name, data):
        """Write through the lower file system and give the files to the app, so it can read and write beside them.

        The file gets its name only once it is complete and the app's, because the test acts as soon as it exists.
        """
        uid = self.shell(f"stat -c %u /data/data/{PKG}")
        require(uid.isdigit(), "no app user id")
        directory = f"{MEDIA}/files/{EXCHANGE}"
        partial = f"{directory}/{name}.partial"
        self.shell(f"mkdir -p {directory}")
        self.adb("shell", "-T", f"cat > {partial}", data=data)
        self.shell(f"chown {uid}:ext_data_rw {MEDIA} {MEDIA}/files {directory} {partial} && "
                   f"chmod 2770 {MEDIA} {MEDIA}/files {directory} && chmod 660 {partial} && "
                   f"mv -f {partial} {directory}/{name}")

    def exists(self, name):
        return self.adb("shell", f"test -e {MEDIA}/files/{EXCHANGE}/{name}", check=False).returncode == 0

    def pull(self, name):
        return self.adb("exec-out", f"cat {MEDIA}/files/{EXCHANGE}/{name}").stdout

    def instrument(self, method, during=None):
        """Run one test method. `during(wait_marker)` does the host's part of a handshake while it runs."""
        selection = f"-e class {TEST_CLASS}#{method}"
        command = f"am instrument -r -w -e barkupFreshRestore true {selection} {RUNNER}"
        process = subprocess.Popen(
            [str(self.arguments.sdk / "platform-tools/adb"), "-P", str(ADB_PORT), "-s", SERIAL, "shell", command],
            env=self.environment, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        chunks = []
        reader = threading.Thread(target=lambda: chunks.extend(iter(process.stdout.readline, b"")), daemon=True)
        reader.start()

        def wait_marker(name, seconds=300):
            def present():
                require(process.poll() is None, f"the test ended before creating {name}")
                return self.exists(name)
            wait_for(present, f"the test to create {name}", seconds, 0.5)

        problem = None
        try:
            if during:
                during(wait_marker)
            process.wait(1200)
        except (Failed, subprocess.SubprocessError, OSError) as error:
            problem = error
        finally:
            if process.poll() is None:
                if problem:  # give the test a moment to report its own failure before stopping it
                    try:
                        process.wait(30)
                    except subprocess.TimeoutExpired:
                        self.shell(f"am force-stop {PKG}", check=False)
                self.stop_process(process, "instrumentation")
        reader.join(10)
        output = b"".join(chunks).decode("utf-8", "replace")
        self.outputs.append(output)
        result = test_result(output)
        ok = result["ok"] and not problem and process.returncode == 0
        self.note(f"phase {method}: tests run {result['run']}, passed {result['passed']}, failed {result['failed']}, "
                  f"skipped {result['skipped']}{', process crashed' if result['crashed'] else ''} -> "
                  f"{'PASS' if ok else 'FAIL'}")
        if not ok:
            # The seed can fail before its secrets are known. Retain only the phase and counts above.
            self.remember_tokens()
            if problem:
                raise Failed(f"{method}: {problem}")
            require(result["run"] > 0, f"{method}: am instrument ran 0 tests")
            require(not result["skipped"], f"{method}: a test was skipped")
            raise PhaseFailed(f"{method} failed")

    def phases(self):
        failures = []

        def fresh(with_account=True, offer_first=None):
            self.clear()
            offer, text = self.offer()
            if offer_first:
                offer_first(offer)
            self.push("offer.json", text)
            if with_account:
                self.push("account.json", account)
            return offer

        def finish(method, during=None):
            try:
                self.instrument(method, during)
            except PhaseFailed as error:
                # The next case gets a clean installation. Preserve independent results and fail the whole run.
                if method in ("seedAndUpload", "restoreFromComputer"):
                    raise
                failures.append(str(error))
            self.remember_tokens()
            self.collect_notifications()

        before = set(self.devices())
        fresh(with_account=False)
        finish("seedAndUpload")
        account = self.pull("account.json")
        self.scanner.add_account(json.loads(account))
        snapshots = [path for path in (self.state / "data/collie-pack/barkup/data").rglob("signal-backup-*")
                     if not path.name.endswith("-tmp")]  # -tmp is an unfinished upload
        require(snapshots and set(self.devices()) - before, "Barkup holds no snapshot from a new device")
        self.note(f"host: Barkup holds {len(snapshots)} snapshot(s) from the app's device")

        def redeem_first(offer):
            status, _ = self.redeem(offer)
            require(status == 200, f"host redeem gave {status}")

        def devices_after_offer(method, prepare=None):
            fresh(offer_first=prepare)
            known = set(self.devices())
            finish(method)
            return set(self.devices()) - known

        require(not devices_after_offer("reusedQrIsRejected", redeem_first), "the used QR still paired the app")
        self.note("host: the used QR created no further device")
        devices_after_offer("wrongRecoveryKeyIsRejected")

        fresh()
        known = set(self.devices())

        def revoke(wait_marker):
            wait_marker("at-registration")
            added = set(self.devices()) - known
            require(added, "the restoring app has no device to revoke")
            for device in added:
                self.barkup_cli("devices", "revoke", device)
            require(all(self.devices()[device] == "revoked" for device in added), "revocation was not saved")
            self.note(f"host: revoked {len(added)} restoring device(s)")
            self.push("continue", b"")
        finish("revokedDuringRestoreImportsNothing", revoke)

        fresh()

        def disconnect(wait_marker):
            wait_marker("at-registration")
            self.phone_access(False)
            self.note("host: Barkup stopped through Pack (ports 18082 and 18083 closed)")
            self.push("continue", b"")
            wait_marker("awaiting-retry")
            self.phone_access(True)
            self.note("host: Barkup running again")
            self.push("retry", b"")
        finish("disconnectDuringRestoreThenRetry", disconnect)

        fresh()

        def capture_restore(wait_marker):
            wait_marker("at-registration")
            # Keep the download in progress until Android posts its deferred foreground notification.
            pid = self.status()["barkup"]["service"]["pid"]
            require(pid > 1 and Path(f"/proc/{pid}/exe").samefile(self.state / "bin/collie-barkup"),
                    "Pack did not identify the local Barkup process")
            os.kill(pid, signal.SIGSTOP)
            try:
                self.push("continue", b"")

                def progress_visible():
                    self.collect_notifications()
                    # NotificationIds.BACKUP_PROGRESS. Match the app's active record, not notification history.
                    active = self.notifications[-1].partition("Notification List:")[2].split("Enqueued Notification List:")[0]
                    return any(f"pkg={PKG} " in record and " id=100 " in record and "android.title=" in record
                               for record in active.split("NotificationRecord(")[1:])

                wait_for(progress_visible, "active restore notification", 30, 0.5)
                self.note("privacy: captured active backup progress notification during restore")
            finally:
                os.kill(pid, signal.SIGCONT)

        finish("restoreFromComputer", capture_restore)
        self.shell(f"am force-stop {PKG}")
        require(self.exists("result.json"), "restoreFromComputer left no result.json")
        finish("verifyAfterRestart")
        return failures

    def check_privacy(self):
        self.collect_notifications()
        marker = secrets.token_hex(12)
        self.shell(f"log -t RestoreTest {marker}")
        wait_for(lambda: marker.encode() in self.logcat_data, "final logcat marker")
        require(self.capture.poll() is None and self.logcat.poll() is None, "capture stopped early")
        logcat = self.logcat_data.decode("utf-8", "replace")
        require(logcat.count("\n") > 100, "logcat was not captured")
        notifications = "\n".join(self.notifications)
        require("Notification" in notifications, "dumpsys notification gave nothing")
        self.remember_tokens()
        sources = {"logcat": logcat, "notifications": notifications, "instrumentation output": "\n".join(self.outputs)}
        sources["emulator console"] = (self.state / "emulator.log").read_text("utf-8", "replace")
        sources["Pack console"] = (self.state / "pack.log").read_text("utf-8", "replace")
        logs = self.state / "data/collie-pack"
        log_files = list(logs.rglob("*.log"))
        require(any(p.name == "barkup.log" and p.stat().st_size for p in log_files), "no Barkup log captured")
        sources["Pack and Barkup logs"] = "\n".join(p.read_text("utf-8", "replace") for p in log_files)
        bad = {name: dict(found) for name, text in sources.items() if (found := self.scanner.scan(text))}
        self.note(f"privacy scan: {logcat.count(chr(10))} logcat lines, {len(notifications.splitlines())} notification "
                  f"dump lines; secrets found: {bad or 'none'}")
        if "logcat" in bad:  # name the log tags, never the lines, so that the source can be found
            tags = collections.Counter()
            for line in logcat.splitlines():
                if self.scanner.scan(line):
                    tag = re.match(r"\S+\s+\S+\s+\d+\s+\d+\s+\w\s+(.*?)\s*:", line)
                    tags[tag.group(1) if tag else "?"] += 1
            self.note(f"logcat lines with a secret, by tag: {dict(tags)}")
        require(not bad, "a secret reached a log or notification")

    def write_network(self):
        if self.sink is None:
            return
        lines = ["DNS names the emulator asked for (all answered 'no such name'):"]
        lines += [f"  {count} {name}" for name, count in sorted(self.sink.names.items())] or ["  none"]
        lines += [f"Destinations outside the private networks the emulator sent to ({self.captured_lines} packets seen;"
                  " none can leave the namespace):"]
        lines += [f"  {count} {name}" for name, count in sorted(self.outside.items())] or ["  none"]
        self.remember_tokens()
        report = "\n".join(lines)
        require(not self.scanner.scan(report), "a secret reached the network report")
        (self.out / "network.txt").write_text(report + "\n")

    def cleanup(self):
        def step(action, name):
            try:
                action()
            except Exception as error:  # every step must get its turn
                self.note(f"cleanup: {name}: {type(error).__name__} {error}")

        if not (self.out / "network.txt").exists():
            step(self.write_network, "network record")
        step(lambda: self.stop_process(self.capture, "tcpdump", 5), "tcpdump")
        step(lambda: self.stop_process(self.logcat, "logcat", 5), "logcat")

        def stop_emulator():
            if self.emulator and self.emulator.poll() is None:
                self.adb("emu", "kill", check=False, timeout=20)
                try:
                    self.emulator.wait(60)
                except subprocess.TimeoutExpired:
                    self.stop_process(self.emulator, "emulator")
        step(stop_emulator, "emulator")
        step(lambda: self.stop_process(self.adb_server, "adb server", 10), "adb server")
        step(self.stop_pack, "Pack")
        step(self.stop_leftovers, "leftovers")
        step(lambda: shutil.rmtree(self.state), "state folder")
        self.note(f"cleanup: emulator, adb server, Pack and Barkup stopped; state and AVD "
                  f"{'still present' if self.state.exists() else 'removed'}")

    def stop_leftovers(self):
        """This is PID 1 of a private PID namespace, so every other process here is one that the run started."""
        def reap():
            try:
                while os.waitpid(-1, os.WNOHANG)[0]:
                    pass
            except ChildProcessError:
                pass

        def alive():
            reap()
            return [int(p.name) for p in Path("/proc").iterdir() if p.name.isdigit() and p.name != "1"]

        for number in (signal.SIGTERM, signal.SIGKILL):
            left = alive()
            for pid in left:
                name = Path(f"/proc/{pid}/comm").read_text().strip() if Path(f"/proc/{pid}/comm").exists() else "?"
                self.note(f"cleanup: leftover process {pid} {name} gets {number.name}")
                try:
                    os.kill(pid, number)
                except ProcessLookupError:
                    pass
            end = time.monotonic() + 10
            while alive() and time.monotonic() < end:
                time.sleep(0.2)

    def run(self):
        self.note("namespace: " + isolate())
        for port in range(18080, 18085):
            require(not listening(port), f"port {port} is in use")
        self.prepare()
        self.sink = DnsSink()
        scanner_self_test()
        result_self_test()
        self.start_pack()
        self.phone_access(True)
        status = self.status()
        self.note(f"Pack up; Barkup responding with phone access; CollieSocket {status['colliesocket']['state']}; "
                  f"Whistle {status['whistle']['state']}")
        self.offer()
        self.note(f"Pack QR: first route {ROUTE}")
        self.prepare_restart_checks()
        self.check_after_restart()
        self.boot()
        self.check_guest_network()
        self.install()
        failures = self.phases()
        self.prepare_restart_checks()
        self.check_after_restart()
        self.check_privacy()
        self.write_network()
        require((self.out / "network.txt").stat().st_size > 0, "missing network report")
        require(not failures, ", ".join(failures))


def parse():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("app", type=Path, help="app APK")
    parser.add_argument("test", type=Path, help="test APK")
    parser.add_argument("--out", type=Path, required=True, help="scratch directory for results")
    parser.add_argument("--pack", type=Path, required=True, help="Collie Pack desktop executable")
    parser.add_argument("--pack-libs", type=Path, help="GNOME runtime library directory if needed")
    parser.add_argument("--sidecars", type=Path, required=True, help="directory with the pinned service binaries")
    parser.add_argument("--openssl", type=Path, help="optional OpenSSL library directory")
    parser.add_argument("--sdk", type=Path, default=os.getenv("ANDROID_HOME"))
    parser.add_argument("--java", type=Path, default=os.getenv("JAVA_HOME"))
    arguments = parser.parse_args()
    if not arguments.sdk or not arguments.java:
        parser.error("set ANDROID_HOME and JAVA_HOME or specify --sdk and --java")
    for name in ("app", "test", "out", "pack", "pack_libs", "sidecars", "sdk", "java", "openssl"):
        value = getattr(arguments, name)
        if value is not None:
            path = value.resolve()
            if any(path.is_relative_to(folder) for folder in HIDDEN_PATHS):
                parser.error(f"{name} is hidden by the isolated runner. Use a directory under your home outside "
                             + ", ".join(HIDDEN_PATHS))
            setattr(arguments, name, path)
    return arguments


def main():
    arguments = parse()
    if "BFR_RUN" not in os.environ:
        run = arguments.out / time.strftime("%Y%m%d-%H%M%S")
        run.mkdir(parents=True, mode=0o700)
        print(f"run folder: {run}", flush=True)
        return launch(arguments, run)
    require(os.getpid() == 1, "expected to be the first process of a new PID namespace")

    stop_signals = (signal.SIGTERM, signal.SIGINT, signal.SIGHUP)

    def interrupted(number, _frame):
        for other in stop_signals:  # one is enough; a second must not cut the cleanup short
            signal.signal(other, signal.SIG_IGN)
        raise Failed(f"interrupted by signal {number}")
    for number in stop_signals:
        signal.signal(number, interrupted)

    def watch_parent(descriptor):
        os.read(descriptor, 1)
        os.kill(os.getpid(), signal.SIGTERM)
    threading.Thread(target=watch_parent, args=(int(os.environ["BFR_ALIVE_FD"]),), daemon=True).start()
    run = Run(arguments)
    started = time.monotonic()
    failure = None
    try:
        run.run()
    except BaseException as error:
        failure = error
        where = "".join(traceback.format_tb(error.__traceback__)[-3:])
        run.note(f"FAILED: {type(error).__name__}: {error}\n{where}")
    finally:
        for number in stop_signals:
            signal.signal(number, signal.SIG_IGN)
        run.cleanup()
        require(not run.state.exists(), "cleanup left service state or emulator data")
    run.note(f"result: {'FAIL' if failure else 'PASS'} in {time.monotonic() - started:.0f} s")
    return 1 if failure else 0


if __name__ == "__main__":
    sys.exit(main())
