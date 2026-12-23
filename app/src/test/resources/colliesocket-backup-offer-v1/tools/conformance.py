#!/usr/bin/env python3
"""Check the backup-offer/v1 fixtures without using any server code.

The server test also uses `Phone` from this file. All data is synthetic. The
requirements are those of contracts/pairing/v1/tools/requirements.txt.
"""

import base64
from datetime import datetime, timezone
import hashlib
import importlib.util
import ipaddress
import json
from pathlib import Path
import re

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from jsonschema import Draft202012Validator, ValidationError

ROOT = Path(__file__).resolve().parents[1]
FIXTURES = ROOT / "fixtures"
PROTOCOL = "backup-offer/v1"
LIFETIME = 660
TOLERANCE = 60
SEND_MARGIN = 10
MAX_JSON = 3072
PADDED = 3993
MAX_RETAINED = 32
MAX_WRONG_ENTRIES = 3
NETWORKS = [ipaddress.ip_network(n) for n in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10")]


class Rejected(Exception):
    pass


def unique(pairs):
    value = dict(pairs)
    if len(value) != len(pairs):
        raise ValueError("duplicate field")
    return value


def whole(_):
    raise ValueError("only integers are allowed")


def strict_json(text):
    return json.loads(text, object_pairs_hook=unique, parse_float=whole, parse_constant=whole)


def schema(name):
    value = json.loads((ROOT / f"{name}.schema.json").read_text())
    Draft202012Validator.check_schema(value)
    return Draft202012Validator(value)


OFFER, MESSAGE = schema("offer"), schema("message")


def confirmation_code(line):
    digest = hashlib.sha256(b"collie-backup-offer/v1:confirm\0" + line.encode("ascii")).digest()
    return f"{int.from_bytes(digest[:8], 'big') % 1_000_000:06}"


def check_offer(line):
    """Return the parsed offer and its expiry. Time is checked by the caller."""
    try:
        if not re.fullmatch(r"\{[ -~]*\}", line):
            raise ValueError("one printable ASCII JSON object is required")
        offer = strict_json(line)
        OFFER.validate(offer)
        if type(offer["collie_barkup_pairing"]) is not int or offer["routes"][0] != offer["url"]:
            raise ValueError("wrong version or first route")
        for route in offer["routes"]:
            address = ipaddress.IPv4Address(route[len("https://"):-len(":18083")])
            if not any(address in network for network in NETWORKS):
                raise ValueError("public route")
        if "tunnel" in offer:
            host, _, port = offer["tunnel"][len("https://"):].partition(":")
            if len(host) > 253 or int(port or 0) > 65535:
                raise ValueError("invalid tunnel")
        der = base64.b64decode(offer["certificate"], validate=True)
        if base64.b64encode(der).decode() != offer["certificate"]:
            raise ValueError("non-canonical base64")
        # This parser rejects trailing data itself.
        certificate = x509.load_der_x509_certificate(der)
        names = certificate.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        if "barkup.invalid" not in names.get_values_for_type(x509.DNSName):
            raise ValueError("wrong certificate name")
        certificate.verify_directly_issued_by(certificate)
        expires = datetime.strptime(offer["expires_at"], "%Y-%m-%dT%H:%M:%SZ").replace(tzinfo=timezone.utc)
        return offer, int(expires.timestamp())
    except (ValueError, TypeError, ValidationError, InvalidSignature, x509.ExtensionNotFound) as error:
        raise Rejected("invalid_offer") from error


def sender_check(line, now):
    """What the server requires before it sends."""
    _, expires = check_offer(line)
    if expires > now + LIFETIME:
        raise Rejected("invalid_offer")
    if expires - SEND_MARGIN <= now:
        raise Rejected("offer_expired")
    return expires


class Phone:
    """The receiving rules of the README, with its state in memory.

    Each method is one step under the lock of the README's rules.
    """

    def __init__(self, account, receiver_id, instance, subscription_epoch, import_id, clock_high_water=0):
        self.account = account
        self.identity = {"receiver_id": receiver_id, "instance": instance,
                         "subscription_epoch": subscription_epoch, "import_id": import_id}
        self.clock_high_water = clock_high_water
        self.seen = {}
        self.locked = False
        self.on_screen = False
        self.pending = None
        self.wrong_entries = 0
        self.attempts = 0
        self.pairing = None
        self.backup = None

    def owner(self):
        return self.account, dict(self.identity)

    def receive(self, plaintext, now):
        """Accept a message for the owner to confirm. This never connects.

        Return the only thing that the notification may carry.
        """
        if self.locked:
            raise Rejected("locked")
        text = plaintext.rstrip(b" ")
        if len(plaintext) > PADDED or len(text) > MAX_JSON:
            raise Rejected("invalid_message")
        try:
            message = strict_json(text.decode("utf-8", "strict"))
            if isinstance(message, dict) and message.get("protocol") != PROTOCOL:
                raise Rejected("wrong_protocol")
            MESSAGE.validate(message)
        except (ValueError, ValidationError) as error:
            raise Rejected("invalid_message") from error
        if any(message[key] != value for key, value in self.identity.items()):
            raise Rejected("receiver_mismatch")
        issued, expires = message["issued_at"], message["expires_at"]
        if not 1 <= expires - issued <= LIFETIME or issued > now + TOLERANCE:
            raise Rejected("invalid_time")
        if expires <= now:
            raise Rejected("expired")
        if now < self.clock_high_water:
            raise Rejected("clock_rollback")
        retained = {key: end for key, end in self.seen.items() if end + TOLERANCE > now}
        if message["offer_id"] in retained:
            raise Rejected("duplicate")
        if len(retained) >= MAX_RETAINED:
            raise Rejected("too_many_offers")
        _, offer_expires = check_offer(message["offer"])
        if offer_expires != expires:
            raise Rejected("invalid_offer")
        if self.pairing or (self.pending and self.on_screen and now < self.pending["expires_at"]):
            raise Rejected("busy")
        self.seen = {**retained, message["offer_id"]: expires}
        self.clock_high_water = now
        self.pending = {**message, "owner": self.owner()}
        self.on_screen, self.wrong_entries = False, 0
        return message["offer_id"]

    def forget(self):
        self.pending, self.on_screen, self.pairing = None, False, None

    def lock(self):
        self.locked = True
        self.forget()

    def change_owner(self, account=None, **identity):
        """A new account, receiver or import, under the same lock. It cancels everything."""
        self.account = account or self.account
        self.identity.update(identity)
        self.forget()

    def current(self, offer_id, now):
        """The pending offer, if it is this one and may still be used."""
        message = self.pending
        if self.locked or message is None or message["offer_id"] != offer_id:
            raise Rejected("nothing_to_confirm")
        reason = ("clock_rollback" if now < self.clock_high_water else
                  "expired" if now >= message["expires_at"] else
                  "receiver_mismatch" if message["owner"] != self.owner() else None)
        if reason:
            self.forget()
            raise Rejected(reason)
        return message

    def open(self, offer_id, now):
        """The owner opened the notification. Return what the request shows."""
        offer = json.loads(self.current(offer_id, now)["offer"])
        self.on_screen = True
        return {"address": offer["url"], "tunnel": offer.get("tunnel"), "replaces": self.backup}

    def confirm(self, offer_id, entry, now):
        """The owner typed a number. Return the attempt and the text for the existing pairing code."""
        message = self.current(offer_id, now)
        if not self.on_screen:
            raise Rejected("nothing_to_confirm")
        if not re.fullmatch(r"[0-9]{6}", entry):
            raise Rejected("not_six_digits")
        if entry != confirmation_code(message["offer"]):
            self.wrong_entries += 1
            if self.wrong_entries == MAX_WRONG_ENTRIES:
                self.forget()
            raise Rejected("wrong_number")
        self.forget()
        self.attempts += 1
        self.pairing = (self.attempts, message["owner"])
        return self.attempts, message["offer"]

    def finish(self, attempt, connection):
        """Barkup accepted this attempt's token. Only now replace the old connection."""
        if self.pairing is None or self.pairing[0] != attempt:
            raise Rejected("pairing_cancelled")
        (_, owner), self.pairing = self.pairing, None
        if self.locked or owner != self.owner():
            raise Rejected("pairing_cancelled")
        self.backup = connection


def compact(value):
    return json.dumps(value, separators=(",", ":")).encode()


def change(base, case):
    value = {**base, **case.get("set", {})}
    value.pop(case.get("remove"), None)
    return compact(value).decode()


def rejected(operation, expected, name):
    try:
        operation()
    except Rejected as error:
        assert str(error) == expected, f"{name}: expected {expected}, got {error}"
    else:
        raise AssertionError(f"{name}: accepted")


def load_v4():
    spec = importlib.util.spec_from_file_location(
        "encrypted_push_v4", ROOT.parents[1] / "encrypted-push/v4/tools/conformance.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def rejected_by_v4(plaintext):
    """The event check of a phone that does not know backup-offer/v1."""
    v4 = load_v4()
    try:
        v4.validate("event", plaintext)
    except (ValueError, ValidationError):
        return True
    return False


def phone_states(base, line, identity, now):
    """What happens after a valid message. Return the number of refusals checked."""
    number, end = confirmation_code(line), base["expires_at"]
    wrong = f"{(int(number) + 1) % 1_000_000:06}"
    checks = []

    def message(index):
        offer_id = f"00000000-0000-4000-8000-{index:012x}"
        return offer_id, compact({**base, "offer_id": offer_id})

    def refuse(reason, name, operation, *arguments):
        rejected(lambda: operation(*arguments), reason, name)
        checks.append(name)

    def showing(index=1, at=now):
        phone = Phone(*identity)
        offer_id = phone.receive(message(index)[1], at)
        assert offer_id == message(index)[0], "the notification may carry only the offer_id"
        phone.open(offer_id, at)
        return phone, offer_id

    phone, first = showing()
    phone.backup = "old connection"
    assert number not in str(phone.open(first, now)), "the phone must not show the number"
    assert phone.open(first, now)["replaces"] == "old connection"
    attempt, text = phone.confirm(first, number, now + 5)
    assert text == line
    assert phone.backup == "old connection", "replaced before the new offer was redeemed"
    refuse("busy", "new offer while pairing", phone.receive, message(2)[1], now + 5)
    phone.finish(attempt, "new connection")
    assert phone.backup == "new connection"
    refuse("nothing_to_confirm", "second confirmation", phone.confirm, first, number, now + 5)
    refuse("duplicate", "repeated push", phone.receive, message(1)[1], now + 5)
    refuse("clock_rollback", "clock set back", phone.receive, message(2)[1], now - 1)

    phone, first = showing()
    refuse("busy", "swap behind an open request", phone.receive, message(2)[1], now + 1)
    for entry in ("", number[:5], number + "0", " " + number[1:], "\u0661" * 6):
        refuse("not_six_digits", "entry that is not six digits", phone.confirm, first, entry, now + 1)
    for _ in range(MAX_WRONG_ENTRIES - 1):
        refuse("wrong_number", "wrong number", phone.confirm, first, wrong, now + 1)
        phone.open(first, now + 1)
    assert phone.confirm(first, number, now + 1)[1] == line, "a third entry must still work"
    phone, first = showing()
    for _ in range(MAX_WRONG_ENTRIES):
        refuse("wrong_number", "wrong number", phone.confirm, first, wrong, now + 1)
    refuse("nothing_to_confirm", "right number after three wrong ones", phone.confirm, first, number, now + 1)
    refuse("duplicate", "same offer after three wrong entries", phone.receive, message(1)[1], now + 1)

    phone = Phone(*identity)
    first, second = phone.receive(message(1)[1], now), phone.receive(message(2)[1], now)
    refuse("nothing_to_confirm", "notification of a replaced offer", phone.open, first, now)
    refuse("nothing_to_confirm", "number without an open request", phone.confirm, second, number, now)
    phone.open(second, now)
    refuse("nothing_to_confirm", "number for another offer", phone.confirm, first, number, now)
    refuse("expired", "late confirmation", phone.confirm, second, number, end)

    phone, first = showing()
    phone.lock()
    refuse("locked", "locked app", phone.receive, message(2)[1], now)
    phone.locked = False
    refuse("nothing_to_confirm", "request kept across a lock", phone.confirm, first, number, now)
    epoch = base["subscription_epoch"]
    for changed, restored in (({"subscription_epoch": epoch + 1}, {"subscription_epoch": epoch}),
                              ({"account": "another account"}, {"account": "account"})):
        phone, first = showing()
        phone.change_owner(**changed)
        refuse("nothing_to_confirm", "owner changed before confirmation", phone.confirm, first, number, now)
        phone, first = showing()
        phone.backup = "old connection"
        cancelled, _ = phone.confirm(first, number, now)
        phone.change_owner(**changed)
        refuse("pairing_cancelled", "owner changed while pairing", phone.finish, cancelled, "first server")
        phone.change_owner(**restored)
        refuse("pairing_cancelled", "owner changed and restored", phone.finish, cancelled, "first server")
        second = phone.receive(message(2)[1], now)
        phone.open(second, now)
        attempt, _ = phone.confirm(second, number, now)
        refuse("pairing_cancelled", "late answer after a restored owner", phone.finish, cancelled, "first server")
        assert phone.backup == "old connection"
        phone.finish(attempt, "second server")
        assert phone.backup == "second server"
    phone, first = showing()
    cancelled, _ = phone.confirm(first, number, now)
    phone.lock()
    phone.locked = False
    refuse("pairing_cancelled", "locked while pairing", phone.finish, cancelled, "first server")
    second = phone.receive(message(2)[1], now)
    phone.open(second, now)
    attempt, _ = phone.confirm(second, number, now)
    refuse("pairing_cancelled", "late answer to a cancelled attempt", phone.finish, cancelled, "first server")
    phone.finish(attempt, "second server")
    assert phone.backup == "second server", "a late answer must not end the newer attempt"

    phone = Phone(*identity)
    for index in range(MAX_RETAINED):
        phone.receive(message(index)[1], now)
    refuse("too_many_offers", "flood", phone.receive, message(MAX_RETAINED)[1], now)
    return len(checks)


def main():
    line = (FIXTURES / "offer.json").read_text().removesuffix("\n")
    cases = json.loads((FIXTURES / "offer-cases.json").read_text())
    now = cases["now"]
    assert sender_check(line, now) == cases["expires_at"]
    vectors = json.loads((FIXTURES / "confirmation-codes.json").read_text())["vectors"]
    for vector in vectors:
        check_offer(vector["offer"])
        assert confirmation_code(vector["offer"]) == vector["confirmation_code"], vector["name"]
    assert vectors[0]["offer"] == line and any(v["confirmation_code"].startswith("0") for v in vectors)
    for case in cases["cases"]:
        text = case["raw"].replace("$OFFER", line) if "raw" in case else change(json.loads(line), case)
        run = lambda: sender_check(text, case.get("now", now))
        rejected(run, case["error"], case["name"]) if case["error"] else run()

    base = json.loads((FIXTURES / "message.json").read_text())
    assert base["offer"] == line, "the message must carry Barkup's line unchanged"
    identity = ["account"] + [base[key] for key in ("receiver_id", "instance", "subscription_epoch", "import_id")]
    padded = compact(base).ljust(PADDED, b" ")
    assert rejected_by_v4(padded), "an older phone must refuse this message"
    messages = json.loads((FIXTURES / "message-cases.json").read_text())["cases"]
    for case in messages:
        text = case["raw"].replace("$MESSAGE", compact(base).decode()) if "raw" in case else change(base, case)
        phone = Phone(*identity)
        run = lambda: phone.receive(text.encode(), case.get("now", now))
        if case["error"]:
            rejected(run, case["error"], case["name"])
            assert phone.pending is None and not phone.seen and not phone.clock_high_water, case["name"]
        else:
            run()

    states = phone_states(base, line, identity, now)

    # The largest offer Barkup and Pack can make: eight routes and a tunnel.
    label = "a" * 63
    largest = json.loads(line)
    largest["routes"] = [f"https://100.127.255.{n}:18083" for n in range(248, 256)]
    largest.update(url=largest["routes"][0], tunnel=f"https://{label}.{label}.{label}.{'a' * 61}:65535")
    text = compact(largest).decode()
    sender_check(text, now)
    size = len(compact({**base, "instance": "i" * 128, "subscription_epoch": 2 ** 53 - 1, "offer": text}))
    assert size <= MAX_JSON
    print(f"PASS {PROTOCOL}: {len(cases['cases'])} offer cases, {len(messages)} message cases, {len(vectors)} numbers, {states} phone state checks; "
          f"largest offer {len(text)} bytes in {size} of {MAX_JSON} bytes")


if __name__ == "__main__":
    main()
