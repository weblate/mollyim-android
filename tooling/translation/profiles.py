"""Rebuild local language hints from this checkout's Android translations."""
from collections import Counter
from pathlib import Path
import re
import xml.etree.ElementTree as ET

main = Path(__file__).resolve().parents[2] / "app/src/main"
profiles = {}
for path in sorted((main / "res").glob("values*/strings.xml")):
    tag = path.parent.name.removeprefix("values-")
    tag = {"values": "en", "in": "id", "iw": "he", "zh-rCN": "zh"}.get(tag, tag)
    if not re.fullmatch("[a-z]{2,3}", tag):
        continue
    counts = Counter()
    for item in ET.parse(path).findall("string"):
        if item.get("translatable") == "false":
            continue
        for word in re.findall(r"[^\W\d_]+", "".join(item.itertext()).lower()):
            padded = "_" + word + "_"
            counts.update(padded[i:i+3] for i in range(len(word)))
    if len(counts) > 250:
        profiles[tag] = " ".join(key for key, _ in counts.most_common(650))
(main / "assets/translation_profiles.txt").write_text(
    "".join(f"{tag} {data}\n" for tag, data in sorted(profiles.items())), encoding="utf-8"
)
