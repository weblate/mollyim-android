#!/usr/bin/env python3
# Copyright 2026 Collie contributors. SPDX-License-Identifier: AGPL-3.0-only
"""Prepare the public speech samples and verified models before disconnecting the emulator."""

import gzip
import hashlib
import json
import os
from pathlib import Path
import subprocess

dog = Path(os.environ["SPEECHDOG"])
glot = Path(os.environ["COLLIEGLOT"]) / "app/src"
work = Path(os.environ["VOICE_WORK"])
audio = work / "audio"
models = work / "models"
audio.mkdir(parents=True, exist_ok=True)
models.mkdir(exist_ok=True)


def checked(data, expected):
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"Fixture checksum mismatch, expected {expected}")
    return data


def download(url, digest):
    print(f"Fetching {url}", flush=True)
    return checked(subprocess.check_output(["curl", "-fsSL", "--proto", "=https", url]), digest)


# The same small model used by SpeechDog's upgrade test.
speech = work / "whisper-tiny-Q8_0.gguf"
digest = "325b9c7997cd1eff81ef709d55766565e71be696130cc3a3d444713798706834"
if speech.exists():
    checked(speech.read_bytes(), digest)
else:
    url = "https://huggingface.co/handy-computer/whisper-tiny-gguf/resolve/1bd61cda36bbd22c88fc5a33842498a6e1d30f45/"
    speech.write_bytes(download(url + speech.name, digest))

policy = json.loads((glot / "hardened/assets/model-policy.json").read_text())
pack = next(item for item in policy["packs"] if item["id"] == "catalog-en-es")
for asset in pack["assets"]:
    path = models / asset["url"].rsplit("/", 1)[1].removesuffix(".gz")
    expected = asset["installed"]["sha256"]
    if path.exists():
        checked(path.read_bytes(), expected)
        continue
    # The reverse pack in the test checkout already contains the shared vocabulary.
    data = (glot / "androidTest/assets" / path.name.replace("enes", "esen")).read_bytes()
    if hashlib.sha256(data).hexdigest() != expected:
        data = gzip.decompress(download(asset["url"], asset["wire"]["sha256"]))
    path.write_bytes(checked(data, expected))


def convert(source, output, fmt):
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", dog / source,
                    "-ar", "16000", "-ac", "1", "-f", fmt, output], check=True)


convert("third_party/transcribe.cpp/samples/fleurs-es.wav", work / "incoming.aac", "adts")
convert("app/src/main/assets/speech.ogg", work / "speech.aac", "adts")
convert("app/src/main/assets/speech.ogg", audio / "reply.pcm", "s16le")
