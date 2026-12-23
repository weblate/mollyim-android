#!/usr/bin/env python3
"""Export Collie-only strings for translation, write the results back, and check them.

See docs/translation/TRANSLATING.md. Languages use Android's folder names, e.g. de, pt-rBR, iw.

  translations.py languages
  translations.py export LANG OUT_DIR        write part-N.json and reference.json
  translations.py import LANG DIR [--replace]  read part-N.out.json, write values-LANG
  translations.py check [LANG ...]           check translations that are in the repo
"""

import argparse
import collections
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

ROOT = Path(__file__).resolve().parents[2]
PART_SIZE = 175

# Collie-only files that do not use the collie_ prefix.
EXTRA_SOURCES = {
  "barkup_progress.xml",
  "barkup_qr.xml",
  "call_permissions.xml",
  "call_permissions_actions.xml",
  "network_privacy_inline_strings.xml",
  "pairing_v1.xml",
  "passphrase_lockdown_strings.xml",
  "recovery_pin_guard.xml",
  "swipe_to_reply_strings.xml",
}
NAMES = ["Collie Pack", "CollieSocket", "MollySocket", "Collieglot", "Collie", "Molly", "Signal", "UnifiedPush", "Barkup", "Round Sync", "WebSocket", "Orbot", "SOCKS5", "TrailBlazer", "GitHub", "Android"]
# Signal's own wording for these is given to the translator.
TERMS = ["Linked devices", "Chat folders", "Chats", "Stories", "Groups", "Contacts", "Note to Self", "Disappearing messages", "Backups", "Passphrase", "Privacy", "Notifications", "Settings", "Mute", "Unmute", "Pin", "Unpin", "Archive", "Block", "Unread", "Safety number", "Read receipts", "Stickers", "Voice Message", "Recovery key", "Screen lock", "Proxy", "Debug log", "Cancel", "Save", "Delete", "Remove", "Try again", "Learn more", "Not now", "Turn on", "Turn off"]
PLACEHOLDER = re.compile(r"%(?:\d+\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z%]")
STOPS = (".", "。", "।", "۔", "．")
# In these languages the "one" and "two" forms name the number themselves.
NUMBER_OPTIONAL = {"ar", "iw", "ga"}
# In these languages "one" also covers other numbers, such as 21.
ONE_COVERS_MORE = {"bs", "hr", "lt", "lv", "ru", "sr", "uk"}


def sources():
  files = subprocess.check_output(["git", "ls-files", "*/src/main/res/values/*.xml"], cwd=ROOT, text=True).split()
  return [ROOT / f for f in files if Path(f).name.startswith("collie_") or Path(f).name in EXTRA_SOURCES]


def languages():
  return sorted(p.parent.name[len("values-"):] for p in ROOT.glob("app/src/main/res/values-*/collie_strings.xml"))


def decode(text):
  text = text.strip()
  if len(text) > 1 and text[0] == text[-1] == '"' and not text.endswith('\\"'):
    text = text[1:-1]
  text = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m[1], 16)), text)
  return re.sub(r"\\(.)", lambda m: {"n": "\n", "t": "\t"}.get(m[1], m[1]), text, flags=re.S)


def encode(text):
  quoted = text != text.strip(" ")
  text = text.replace("\\", "\\\\").replace("\n", "\\n").replace('"', '\\"').replace("'", "\\'")
  if text[:1] in ("@", "?"):
    text = "\\" + text
  text = xml_escape(text)
  return f'"{text}"' if quoted else text


def read(path):
  """Return {name: (value, comment)}. A plural's value is a dict of forms.

  A comment after a blank line describes every string up to the next blank line
  or comment. Any other comment describes only the next string.
  """
  if not path.exists():
    return {}
  out, comment, section, space = {}, "", False, ""
  root = ET.parse(path, ET.XMLParser(target=ET.TreeBuilder(insert_comments=True))).getroot()
  for e in root:
    blank, space = space.count("\n") > 1, e.tail or ""
    if e.tag is ET.Comment:
      comment, section = " ".join(e.text.split()), blank
      continue
    if blank:
      comment = ""
    if e.get("translatable") == "false" or e.tag not in ("string", "plurals"):
      continue
    if len(e) and e.tag == "string":
      raise SystemExit(f"{path}: {e.get('name')} has inline markup, which this tool does not support")
    value = decode(e.text or "") if e.tag == "string" else {i.get("quantity"): decode(i.text or "") for i in e if i.tag == "item"}
    out[e.get("name")] = (value, comment)
    if not section:
      comment = ""
  return out


def target(source, lang):
  return source.parent.parent / f"values-{lang}" / source.name


def signal(lang):
  folder = "values" if lang == "en" else f"values-{lang}"
  out = {}
  for path in ("app/src/main/res/{}/strings.xml", "app/src/main/res/{}/strings2.xml", "feature/app-settings/src/main/res/{}/strings.xml", "feature/app-settings/src/main/res/{}/strings2.xml"):
    if (ROOT / path.format(folder)).exists():
      out.update(read_loose(ROOT / path.format(folder)))
  return out


def read_loose(path):
  root = ET.parse(path).getroot()
  return {e.get("name"): decode("".join(e.itertext())) for e in root if e.tag == "string"}


def plural_forms(lang):
  if lang == "sr":  # Signal's Serbian translation leaves out "few"
    return ["one", "few", "other"]
  root = ET.parse(ROOT / f"app/src/main/res/values-{lang}/strings.xml").getroot()
  sets = collections.Counter(tuple(i.get("quantity") for i in e if i.tag == "item") for e in root if e.tag == "plurals")
  return list(sets.most_common(1)[0][0])


def key(source, name):
  return f"{source.relative_to(ROOT).parts[0 if source.is_relative_to(ROOT / 'app') else 1]}/{source.stem}/{name}"


def export(lang, out):
  out.mkdir(parents=True, exist_ok=True)
  en, tr, forms = signal("en"), signal(lang), plural_forms(lang)
  by_text = {}
  for name, text in en.items():
    if re.search(r"payment|money|currency|donat|badge|MessageDetails", name, re.I) or not PLACEHOLDER.sub("", text).strip(" ,."):
      continue  # the same English often means something else there
    if name in tr and tr[name] != text and "Collie" not in text:
      by_text.setdefault(text, tr[name])
  parts = [[]]
  for source in sources():
    existing = read(target(source, lang))
    for name, (value, comment) in read(source).items():
      if name in existing:
        continue
      entry = {"key": key(source, name), "en": value}
      if comment:
        entry["comment"] = comment
      if isinstance(value, str) and value in by_text:
        entry["signal_wording"] = by_text[value]
      if len(parts[-1]) >= PART_SIZE:
        parts.append([])
      parts[-1].append(entry)
  lower = {k.lower(): v for k, v in by_text.items()}
  tone = [(en[n], tr[n]) for n in en if n in tr and re.search(r"\byour?\b", en[n]) and 60 < len(en[n]) < 160 and "Collie" not in en[n] and "%" not in en[n] and tr[n] != en[n]]
  reference = {"language": lang, "plural_forms": forms, "signal_terms": {t: lower[t.lower()] for t in TERMS if t.lower() in lower}, "signal_tone_examples": [{"en": a, lang: b} for a, b in tone[:: max(1, len(tone) // 30)][:30]]}
  (out / "reference.json").write_text(json.dumps(reference, ensure_ascii=False, indent=1))
  parts = [p for p in parts if p]
  for i, part in enumerate(parts, 1):
    (out / f"part-{i}.json").write_text(json.dumps(part, ensure_ascii=False, indent=1))
  print(f"{lang}: {sum(map(len, parts))} strings in {len(parts)} parts, plural forms {forms}")


def problems(lang, en, tr, forms, signal_name):
  """Return (errors, warnings) for one string or plural."""
  if isinstance(en, dict):
    if not isinstance(tr, dict):
      return ["must be a plural"], []
    errors, warnings = [], []
    if set(tr) != set(forms):
      errors.append(f"plural forms {sorted(tr)}, expected {sorted(forms)}")
    english_omits = PLACEHOLDER.findall(en.get("one", "")) != PLACEHOLDER.findall(en["other"])
    for form, text in tr.items():
      optional = form in ("one", "two") and (lang in NUMBER_OPTIONAL or (form == "one" and english_omits and lang not in ONE_COVERS_MORE))
      e, w = problems(lang, en["other"], text, forms, signal_name)
      errors += [f"[{form}] {x}" for x in e if not (optional and x.startswith("placeholders"))]
      warnings += [f"[{form}] {x}" for x in w]
    return errors, warnings
  if not isinstance(tr, str) or not tr.strip():
    return ["empty or not text"], []
  errors, warnings = [], []
  if sorted(PLACEHOLDER.findall(en)) != sorted(PLACEHOLDER.findall(tr)):
    errors.append(f"placeholders {PLACEHOLDER.findall(tr)}, expected {PLACEHOLDER.findall(en)}")
  if en.count("\n") != tr.count("\n"):
    errors.append(f"{tr.count(chr(10))} line breaks, expected {en.count(chr(10))}")
  if en.rstrip().endswith(".") != tr.rstrip().endswith(STOPS) and lang != "th":
    abbreviation = len(tr) <= 8 and not en.rstrip().endswith(".")
    (warnings if abbreviation else errors).append("final full stop does not match the English")
  if "..." in tr or "--" in tr:
    errors.append("use … and — instead of ... and --")
  if en.count("\\") != tr.count("\\"):
    errors.append("backslashes do not match the English; write plain text without escapes")
  if (en[:1] == " ") != (tr[:1] == " ") or (en[-1:] == " ") != (tr[-1:] == " "):
    warnings.append("outer spaces differ")
  rest_en, rest_tr = en, re.sub("Round[-\u00a0\u2011]Sync", "Round Sync", tr)
  for name in NAMES:
    wanted = signal_name if name == "Signal" else name
    pattern = rf"{name}(?![a-z])"
    if re.search(pattern, rest_en) and wanted not in rest_tr:
      errors.append(f"missing the name {wanted}")
    rest_en, rest_tr = re.sub(pattern, "", rest_en), rest_tr.replace(wanted, "")
  if "Collie" in rest_tr or ("Signal" not in en and signal_name in rest_tr and signal_name != "Signal"):
    errors.append("adds a product name the English does not have")
  if tr == en and len(PLACEHOLDER.sub("", rest_en).split()) > 2:
    warnings.append("same as the English")
  if len(tr) > max(len(en) * 1.6, len(en) + 12):
    warnings.append(f"long: {len(tr)} characters for {len(en)}")
  return errors, warnings


def signal_name(lang):
  """The form of "Signal" that Signal's own translation uses."""
  en, tr = signal("en"), signal(lang)
  both = [n for n in en if "Signal" in en[n] and n in tr]
  if sum("Signal" in tr[n] for n in both) * 2 > len(both):
    return "Signal"
  words = collections.Counter(w for n in both for w in set(re.findall(r"[^\W\d_]{4,}", tr[n])))
  return words.most_common(1)[0][0]


def report(lang, found, show_warnings):
  errors = 0
  for k, (e, w) in found.items():
    errors += len(e)
    for x in e:
      print(f"ERROR {lang} {k}: {x}")
    for x in w if show_warnings else []:
      print(f"warn  {lang} {k}: {x}")
  return errors


def load(folder):
  merged = {}
  for path in sorted(folder.glob("part-*.out.json")):
    merged.update(json.loads(path.read_text()))
  return merged


def write(lang, folder, replace):
  done, forms, name_form = load(folder), plural_forms(lang), signal_name(lang)
  found, missing, plan = {}, [], []
  for source in sources():
    entries = read(source)
    old = {n: v for n, (v, _) in read(target(source, lang)).items()}
    new = dict(old)
    for name, (value, _) in entries.items():
      k = key(source, name)
      if name in old and not (replace and k in done):
        continue
      if k not in done:
        missing.append(k)
        continue
      found[k] = problems(lang, value, done[k], forms, name_form)
      new[name] = done[k]
    if new != old:
      plan.append((source, [(n, new[n]) for n in entries if n in new]))
  errors = report(lang, found, True) + len(missing)
  for k in missing:
    print(f"ERROR {lang} {k}: missing")
  known = {key(s, n) for s in sources() for n in read(s)}
  for k in done.keys() - known:
    print(f"ERROR {lang} {k}: unknown key")
    errors += 1
  if errors:
    print(f"{lang}: {errors} errors, nothing written")
    return 1
  for source, items in plan:
    lines = ['<?xml version="1.0" encoding="utf-8"?>', "<resources>"]
    for name, value in items:
      if isinstance(value, str):
        lines.append(f'    <string name="{name}">{encode(value)}</string>')
      else:
        lines.append(f'    <plurals name="{name}">')
        lines += [f'        <item quantity="{f}">{encode(value[f])}</item>' for f in forms]
        lines.append("    </plurals>")
    path = target(source, lang)
    path.parent.mkdir(exist_ok=True)
    path.write_text("\n".join(lines + ["</resources>", ""]))
  print(f"{lang}: wrote {len(plan)} files")
  return 0


def check(langs):
  errors = 0
  for lang in langs or languages():
    forms, name_form, found, total, have = plural_forms(lang), signal_name(lang), {}, 0, 0
    for source in sources():
      english, translated = read(source), read(target(source, lang))
      total += len(english)
      for name, (value, _) in translated.items():
        if name in english:
          have += 1
          found[key(source, name)] = problems(lang, english[name][0], value, forms, name_form)
    bad = report(lang, found, False)
    errors += bad
    print(f"{lang}: {have}/{total} translated, {bad} errors")
  return 1 if errors else 0


def main():
  parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
  sub = parser.add_subparsers(dest="command", required=True)
  sub.add_parser("languages")
  for command in ("export", "import"):
    p = sub.add_parser(command)
    p.add_argument("lang")
    p.add_argument("dir", type=Path)
    if command == "import":
      p.add_argument("--replace", action="store_true", help="also overwrite strings that are already translated")
  sub.add_parser("check").add_argument("lang", nargs="*")
  args = parser.parse_args()
  if args.command == "languages":
    print("\n".join(languages()))
  elif args.command == "export":
    export(args.lang, args.dir)
  elif args.command == "import":
    return write(args.lang, args.dir, args.replace)
  else:
    return check(args.lang)
  return 0


if __name__ == "__main__":
  sys.exit(main())
