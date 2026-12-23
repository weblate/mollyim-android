"""Checks for the website's translations."""
import re
import unittest
from pathlib import PurePosixPath

import i18n

PAGE = """<!doctype html>
<html lang="en">
<link rel="canonical" href="https://collie.im/apps/">
<body><p>Read <a class="x" href="../features/#top">the guide</a> &amp; <strong>try it</strong>.</p>
<img src="../assets/dog.svg" alt="A dog"><a href="https://github.com/0cwa">Collie IM</a>
<footer></footer></body>
</html>
"""
KEY = "Read <1>the guide</1> & <2>try it</2>."


class TranslationTest(unittest.TestCase):
    def test_english_strings_are_up_to_date(self):
        self.assertEqual(i18n.english(), i18n.load("en"), "run python3 tooling/site/i18n.py --write")

    def test_every_language_keeps_tags_and_placeholders(self):
        expected = i18n.english()
        for path in sorted(i18n.STRINGS.glob("*.json")):
            with self.subTest(language=path.stem):
                self.assertIn(path.stem, i18n.LANGUAGES)
                self.assertEqual([], i18n.problems(i18n.load(path.stem), expected))

    def test_problems_finds_lost_crossed_and_stray_marks(self):
        expected = {KEY: KEY, "Version {{RELEASE_TAG}}": ""}
        for value in ("Lies <1>den Text</1>.", "<1>a<2>b</1>c</2>", "<1>a</1> <2>b</2> <b>"):
            with self.subTest(value=value):
                self.assertTrue(i18n.problems({KEY: value}, expected))
        self.assertTrue(i18n.problems({"Version {{RELEASE_TAG}}": "Version"}, expected))
        self.assertEqual([], i18n.problems({KEY: "<2>Probier</2> & lies <1>den Text</1>."}, expected))

    def localize(self, language, strings):
        return i18n.localize(PAGE, PurePosixPath("apps/index.html"), language, ["en", language],
                             {"", "apps/", "features/"}, strings)

    def test_translated_page_moves_tags_and_escapes_text(self):
        page = self.localize("de", {KEY: "<2>Probier</2> & lies <1>den <Text></1>.", "A dog": 'Ein "Hund"'})
        self.assertIn('<strong>Probier</strong> &amp; lies <a class="x" href="../features/#top">den &lt;Text&gt;</a>.', page)
        self.assertIn('alt="Ein &quot;Hund&quot;"', page)
        self.assertIn(">Collie IM</a>", page)

    def test_translated_page_has_its_own_address_and_shared_assets(self):
        page = self.localize("ar", {})
        self.assertIn('<html lang="ar" dir="rtl">', page)
        self.assertIn('rel="canonical" href="https://collie.im/ar/apps/"', page)
        self.assertIn('hreflang="x-default" href="https://collie.im/apps/"', page)
        self.assertIn('src="../../assets/dog.svg"', page)
        self.assertIn('href="https://github.com/0cwa"', page)
        self.assertRegex(page, r'<a href="../../apps/" lang="en"')
        self.assertIn("Read <a", page)  # missing text stays English

    def test_language_names_are_unique(self):
        self.assertEqual(len(i18n.LANGUAGES), len(set(i18n.LANGUAGES.values())))
        self.assertTrue(all(re.fullmatch(r"[a-z]{2}(-[A-Z][a-z]{3}|-[A-Z]{2})?", code) for code in i18n.LANGUAGES))


if __name__ == "__main__":
    unittest.main()
