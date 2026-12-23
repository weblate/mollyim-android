"""Translate the website: English text in docs/site is the key, tooling/site/i18n/<language>.json holds the rest.

`python3 tooling/site/i18n.py --write` updates en.json after the English changes.
Inline tags become numbers in a key (`Read <1>the guide</1>`), so translators never see links or classes.
Text without a translation stays English.
"""

from __future__ import annotations

import argparse
import html
import json
import re
import sys
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "docs" / "site"
STRINGS = Path(__file__).with_name("i18n")
SITE_URL = "https://collie.im/"
RTL = {"ar", "he", "ug"}
LANGUAGES = {
    "en": "English", "ar": "العربية", "bs": "Bosanski", "ca": "Català", "cs": "Čeština", "de": "Deutsch",
    "el": "Ελληνικά", "es": "Español", "et": "Eesti", "fi": "Suomi", "fr": "Français", "ga": "Gaeilge",
    "gl": "Galego", "he": "עברית", "hr": "Hrvatski", "hu": "Magyar", "id": "Bahasa Indonesia", "it": "Italiano",
    "ja": "日本語", "ko": "한국어", "lt": "Lietuvių", "lv": "Latviešu", "nb": "Norsk bokmål", "nl": "Nederlands",
    "pa": "ਪੰਜਾਬੀ", "pl": "Polski", "pt": "Português (Portugal)", "pt-BR": "Português (Brasil)", "ro": "Română",
    "ru": "Русский", "sr": "Српски", "sv": "Svenska", "ta": "தமிழ்", "tr": "Türkçe", "ug": "ئۇيغۇرچە",
    "uk": "Українська", "vi": "Tiếng Việt", "zh-Hans": "简体中文",
}
# Text that the builder adds, so it is not in the page source.
BUILDER_TEXT = ("Priority", "No upcoming features are listed right now. Share an idea in our forum.", "Language")
# Names stay the same in every language.
NAMES = {"Collie", "Collie IM", "Collie Desktop", "Collie Pack", "Collieglot", "SpeechDog", "CollieSocket", "Collie Whistle",
         "Collie Barkup", "Collie Fetch", "Collie Howl", "Obtainium", "AGPL-3.0", "GPL-3.0"}

TOKEN = re.compile(r"<!--.*?-->|<(script|style|svg)\b.*?</\1>|<[^>]+>|[^<]+", re.S)
INLINE = {"a", "strong", "em", "code", "span", "b", "i", "small", "kbd"}
VOID = {"img", "br", "wbr", "input"}
ATTRIBUTES = re.compile(r'(?<=\s)(aria-label|alt|title|placeholder|data-copied|data-copy-failed)="([^"]+)"')
META = re.compile(r'(<meta (?:name="description"|property="og:(?:title|description)") content=")([^"]+)(")')
LABEL = re.compile(r'class="[^"]*\b(?:status-badge|status-tag|beta-tag|tag|plan-badge)\b')
MARK = re.compile(r"</?\d+/?>|\{\{[A-Z_]+\}\}")


def tag_name(token: str) -> str:
    return re.match(r"</?([a-zA-Z0-9]+)", token)[1].lower()


def tokens(source: str):
    """Yield (kind, text): text, open, close, void or block."""
    labels = []  # open spans; True for a status label, which stands on its own
    for match in TOKEN.finditer(source):
        text = match[0]
        if not text.startswith("<"):
            yield "text", text
        elif text.startswith("<svg") or (text[1] not in "!/" and tag_name(text) in VOID):
            yield "void", text
        elif text.startswith(("<!", "<script", "<style")) or tag_name(text) not in INLINE:
            yield "block", text
        elif tag_name(text) == "span":
            if text.startswith("</"):
                yield ("block" if labels.pop() else "close"), text
            else:
                labels.append(bool(LABEL.search(text)))
                yield ("block" if labels[-1] else "open"), text
        else:
            yield ("close" if text.startswith("</") else "open"), text


def elements(run: list) -> list[list]:
    """Split a run into its top-level pieces."""
    pieces, depth = [], 0
    for token in run:
        if depth == 0:
            pieces.append([])
        pieces[-1].append(token)
        depth += {"open": 1, "close": -1}.get(token[0], 0)
    return pieces


def translate_run(run: list, t) -> str:
    pieces = elements(run)
    blank = [len(p) == 1 and (p[0][0] == "void" or not p[0][1].strip()) for p in pieces]
    if all(blank):
        return "".join(text for _, text in run)
    if not any(p[0][0] == "text" and p[0][1].strip() for p in pieces):
        return "".join(p[0][1] if len(p) == 1 else p[0][1] + translate_run(p[1:-1], t) + p[-1][1] for p in pieces)
    first, last = blank.index(False), len(blank) - blank[::-1].index(False)
    head, tail = ("".join(text for p in part for _, text in p) for part in (pieces[:first], pieces[last:]))
    key, originals, stack = "", {}, []
    for kind, text in (token for p in pieces[first:last] for token in p):
        if kind == "text":
            key += html.unescape(text)
        elif kind == "close":
            number = stack.pop()
            originals[f"</{number}>"] = text
            key += f"</{number}>"
        else:
            number = len(originals) + 1 - sum(k.startswith("</") for k in originals)
            mark = f"<{number}/>" if kind == "void" else f"<{number}>"
            originals[mark] = text
            key += mark
            if kind == "open":
                stack.append(number)
    lead, trail = re.match(r"\s*", key)[0], re.search(r"\s*$", key)[0]
    key = " ".join(key.split())
    if key in NAMES or not re.search(r"[^\W\d_]", MARK.sub("", key)):
        return "".join(text for _, text in run)
    parts = re.split(r"(</?\d+/?>)", t(key))
    return head + lead + "".join(originals[p] if p in originals else html.escape(p, quote=False) for p in parts) + trail + tail


def translate(source: str, t) -> str:
    """Return the page with every piece of text passed through t."""
    out, run = [], []
    attribute = lambda value: html.escape(t(html.unescape(value)), quote=True)
    for kind, text in [*tokens(source), ("block", "")]:
        if kind == "block":
            out += [translate_run(run, t), text]
            run = []
        else:
            run.append((kind, text))
    page = META.sub(lambda m: m[1] + attribute(m[2]) + m[3], "".join(out))
    return TOKEN.sub(lambda m: m[0] if m[1] or not m[0].startswith("<") or m[0].startswith("<!--")
                     else ATTRIBUTES.sub(lambda a: a[0] if a[2] in NAMES else f'{a[1]}="{attribute(a[2])}"', m[0]), page)


def source_pages(source: Path = SOURCE) -> list[PurePosixPath]:
    return sorted(PurePosixPath(p.relative_to(source).as_posix()) for p in source.rglob("*.html"))


def english(source: Path = SOURCE) -> dict[str, str]:
    found = dict.fromkeys(BUILDER_TEXT)
    for page in source_pages(source):
        translate((source / page).read_text(encoding="utf-8"), lambda key: found.setdefault(key) or key)
    return {key: key for key in found}


def problems(strings: dict[str, str], expected: dict[str, str]) -> list[str]:
    """Faults that would break a page. Missing text is not one: it stays English."""
    bad = []
    for key, value in strings.items():
        if key not in expected or not value:
            continue
        depth = []
        for mark in re.findall(r"</?\d+>", value):
            if mark[1] != "/":
                depth.append(mark[1:-1])
            elif not depth or depth.pop() != mark[2:-1]:
                bad.append(f"tags do not match: {key}")
                break
        if sorted(MARK.findall(key)) != sorted(MARK.findall(value)):
            bad.append(f"a tag or placeholder is missing or extra: {key}")
        elif re.search(r"[<>]|\{\{|\}\}", MARK.sub("", value)):
            bad.append(f"stray bracket: {key}")
    return bad


def load(language: str, strings: Path = STRINGS) -> dict[str, str]:
    path = strings / f"{language}.json"
    return json.loads(path.read_text(encoding="utf-8")) if path.is_file() else {}


def available(strings: Path = STRINGS) -> list[str]:
    return ["en", *(code for code in LANGUAGES if code != "en" and (strings / f"{code}.json").is_file())]


def address(page: PurePosixPath, language: str) -> str:
    folder = "" if str(page.parent) == "." else f"{page.parent}/"
    return ("" if language == "en" else f"{language}/") + folder


def language_links(page: PurePosixPath, languages: list[str], current: str, title: str) -> str:
    up = "../" * (len(page.parts) - 1 + (current != "en"))
    items = "".join(
        f'<li><a href="{up + address(page, code) or "./"}" lang="{code}" hreflang="{code}"'
        f'{" aria-current=\"true\"" if code == current else ""}>{LANGUAGES[code]}</a></li>' for code in languages)
    return f'  <nav id="languages" class="shell languages" aria-labelledby="languages-title"><h2 id="languages-title">{title}</h2><ul>{items}</ul></nav>\n'


def localize(source: str, page: PurePosixPath, language: str, languages: list[str], pages: set[str], strings: dict[str, str]) -> str:
    """One page in one language, with its links, language list and search engine hints."""
    t = lambda key: strings.get(key) or key
    text = source if language == "en" else translate(source, t)
    if language != "en":
        def link(match):
            target = re.split("[?#]", match[2], maxsplit=1)[0]
            parts = list(page.parent.parts)
            for part in target.split("/"):
                if part == "..":
                    parts = parts[:-1]
                elif part not in ("", "."):
                    parts.append(part)
            folder = "/".join(parts) + ("/" if parts else "")
            return match[0] if not target or folder in pages else f'{match[1]}="../{match[2]}"'
        text = TOKEN.sub(lambda m: m[0] if m[1] or not m[0].startswith("<") else re.sub(
            r'(?<=\s)(href|src)="(?![a-zA-Z][a-zA-Z0-9+.-]*:|#|\{\{)([^"]*)"', link, m[0]), text)
        text = re.sub(rf'(<link rel="canonical" href="|<meta property="og:url" content="|<a [^>]*href="){re.escape(SITE_URL)}(?=["#]|{"|".join(re.escape(p) for p in pages if p) or "$"})',
                      rf"\g<1>{SITE_URL}{language}/", text)
        direction = ' dir="rtl"' if language in RTL else ""
        text = re.sub(r'<html lang="en"', f'<html lang="{language}"{direction}', text, count=1)
    hints = "" if len(languages) == 1 else "".join(f'<link rel="alternate" hreflang="{code}" href="{SITE_URL}{address(page, code)}">\n' for code in languages)
    if hints:
        hints += f'<link rel="alternate" hreflang="x-default" href="{SITE_URL}{address(page, "en")}">\n'
    text = re.sub(r'(<link rel="canonical"[^>]*>\n)', lambda m: m[1] + hints, text, count=1)
    if len(languages) == 1:
        return text
    return text.replace("</footer>", language_links(page, languages, language, html.escape(t("Language"))) + "</footer>")


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--write", action="store_true", help="update en.json from the English pages")
    args = ap.parse_args()
    expected, path = english(), STRINGS / "en.json"
    if args.write:
        STRINGS.mkdir(exist_ok=True)
        path.write_text(json.dumps(expected, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    failed = load("en") != expected
    if failed:
        print("en.json is out of date; run python3 tooling/site/i18n.py --write", file=sys.stderr)
    for code in available()[1:]:
        strings = load(code)
        for problem in problems(strings, expected):
            failed = True
            print(f"{code}: {problem}", file=sys.stderr)
        print(f"{code}: {sum(bool(strings.get(key)) for key in expected)}/{len(expected)}")
    return int(failed)


if __name__ == "__main__":
    sys.exit(main())
