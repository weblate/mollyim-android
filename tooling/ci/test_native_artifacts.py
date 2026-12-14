"""The published library list must name the native files Gradle builds with.

The F-Droid site keeps only the libraries listed in a release's native-artifacts.json.
"""

import json
from pathlib import Path
import re
import tomllib
import unittest
import xml.etree.ElementTree as ET


ROOT = Path(__file__).resolve().parents[2]
GROUP = "im.collie.native"


class NativeArtifactsTest(unittest.TestCase):
    def test_list_names_the_files_gradle_uses(self):
        plan = json.loads((ROOT / "build-inputs/native-artifacts.json").read_text())
        settings = (ROOT / "settings.gradle.kts").read_text()
        repositories = set(re.findall(r'https://repo\.collie\.im/native-inputs/v\d+/maven/', settings))
        self.assertEqual({plan["repository"]}, repositories)

        catalog = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())
        selected = set()
        for library in catalog["libraries"].values():
            if isinstance(library, str):
                group, name, version = library.split(":")
            else:
                group, name = library["module"].split(":") if "module" in library else (library["group"], library["name"])
                version = library.get("version")
                if isinstance(version, dict):
                    version = catalog["versions"][version["ref"]] if "ref" in version else None
            if group == GROUP:
                selected.add((name, version))
        self.assertTrue(selected)

        verified = {}
        metadata = ET.parse(ROOT / "gradle/verification-metadata.xml")
        for component in metadata.iterfind(".//{*}component"):
            name, version = component.get("name"), component.get("version")
            if component.get("group") == GROUP and (name, version) in selected:
                for artifact in component.iterfind("{*}artifact"):
                    path = f"{GROUP.replace('.', '/')}/{name}/{version}/{artifact.get('name')}"
                    verified[path] = artifact.find("{*}sha256").get("value")

        self.assertEqual({file["path"]: file["sha256"] for file in plan["files"]}, verified)
        for file in plan["files"]:
            self.assertEqual(file["url"], plan["repository"] + file["path"])


if __name__ == "__main__":
    unittest.main()
