"""Release boundary tests; GitHub and Android tool seams use synthetic APKs.

The signature tests use real local Git/SSH keys, and payload comparisons execute
the actual apkdiff helper. No test signs an Android release or contacts GitHub.
"""
import copy
import hashlib
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from textwrap import dedent
import unittest
from unittest.mock import Mock, patch
import zipfile

import apk_evidence
import publication as p

ROOT = Path(__file__).resolve().parents[2]
TAG = "v8.36.3-4-rc1"
NAME = TAG[1:]
CODE = 178206
RUN = "https://github.com/0cwa/collieim-android/actions/runs/123"


def apk(*, package=p.PACKAGE, code=CODE, name=NAME, certificate=p.CERTIFICATE,
        payload=b"app payload", signed=True, debuggable=False):
    output = io.BytesIO()
    with zipfile.ZipFile(output, "w") as archive:
        for path, data in (("fixture.json", json.dumps({"package": package, "code": code,
                                                      "name": name, "debuggable": debuggable}).encode()),
                           ("classes.dex", payload)):
            archive.writestr(zipfile.ZipInfo(path, (2020, 1, 1, 0, 0, 0)), data)
        if signed:
            archive.writestr(zipfile.ZipInfo("META-INF/fixture.RSA", (2020, 1, 1, 0, 0, 0)), certificate)
    return output.getvalue()


class FakeGitHub:
    def __init__(self):
        self.rows, self.files, self.writes = {}, {}, []
        self.next_asset = 1000
        self.latest = None
        self.fail_transition = False
        self.corrupt_download = False

    def add(self, release_id, tag, data, *, draft=False, prerelease=False):
        self.rows[release_id] = {"id": release_id, "tag_name": tag, "draft": draft,
                                 "prerelease": prerelease, "body": "Release notes", "assets": []}
        self.add_asset(release_id, "collie.apk", data)
        if not draft and not prerelease:
            self.latest = release_id

    def add_asset(self, release_id, name, data):
        self.next_asset += 1
        value = {"id": self.next_asset, "name": name, "size": len(data), "state": "uploaded",
                 "digest": "sha256:" + hashlib.sha256(data).hexdigest()}
        self.rows[release_id]["assets"].append(value)
        self.files[value["id"]] = data
        return value

    def release(self, tag):
        return copy.deepcopy(next(row for row in self.rows.values() if row["tag_name"] == tag))

    def assets(self, release_id):
        return copy.deepcopy(self.rows[release_id]["assets"])

    def releases(self):
        return copy.deepcopy(list(self.rows.values()))

    def latest_id(self):
        return self.latest

    def download(self, asset, path):
        Path(path).write_bytes(self.files[asset["id"]] + (b"corruption" if self.corrupt_download else b""))

    def upload(self, tag, paths):
        row = next(row for row in self.rows.values() if row["tag_name"] == tag)
        if not row["draft"]:
            raise AssertionError("attempted an upload to an immutable published release")
        for path in paths:
            if path.name in {asset["name"] for asset in row["assets"]}:
                raise AssertionError("attempted to replace an existing asset")
            self.add_asset(row["id"], path.name, path.read_bytes())
        self.writes.append(("upload", [path.name for path in paths]))

    def transition(self, release_id, *, prerelease, body):
        if self.fail_transition:
            self.fail_transition = False
            raise p.Failure("simulated interrupted transition")
        self.rows[release_id].update(draft=False, prerelease=prerelease, body=body)
        self.writes.append(("transition", release_id, prerelease))
        if not prerelease:
            self.latest = release_id


class Harness(p.Publication):
    def __init__(self, scratch, github):
        super().__init__(ROOT, scratch, Path("/synthetic-tools"), github)
        self.tag = {"tag_object": "a" * 40, "source_commit": "b" * 40, "source_tree": "e" * 40,
                    "version_name": NAME, "version_code": CODE}
        self.after_compare = None
        self.android_reads = 0

    def tag_identity(self, tag):
        p.stable_tag(tag)
        return dict(self.tag)

    def run(self, command, *, cwd=None):
        if Path(command[0]).name == "aapt2":
            self.android_reads += 1
            with zipfile.ZipFile(command[-1]) as archive:
                item = json.loads(archive.read("fixture.json"))
            return (f"package: name='{item['package']}' versionCode='{item['code']}' versionName='{item['name']}'" +
                    ("\napplication-debuggable" if item["debuggable"] else ""))
        if Path(command[0]).name == "apksigner":
            with zipfile.ZipFile(command[-1]) as archive:
                certificate = archive.read("META-INF/fixture.RSA").decode()
            return "Signer #1 certificate SHA-256 digest: " + certificate
        result = super().run(command, cwd=cwd)
        if "apkdiff.py" in str(command[1]) and self.after_compare:
            callback, self.after_compare = self.after_compare, None
            callback()
        return result


class PublicationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.github = FakeGitHub()
        self.github.add(10, "v8.35.1-3-rc2", apk(code=177705, name="8.35.1-3-rc2"))
        self.github.add(20, TAG, apk(), draft=True)
        self.helper = Harness(self.root / "scratch", self.github)

    def inspect(self, purpose="publish"):
        return self.helper.inspect(self.github.rows[20]["tag_name"], purpose)

    def publish(self, built_on="local"):
        return self.helper.publish(self.inspect(), built_on, "Human release notes")

    def rebuilt(self, **kwargs):
        path = self.root / "unsigned.apk"
        path.write_bytes(apk(signed=False, **kwargs))
        return path

    def test_first_release_has_no_circular_history_or_record_requirement(self):
        del self.github.rows[10]
        self.github.latest = None
        result = self.publish()
        self.assertEqual(result["status"], "PRERELEASE_PUBLISHED")
        self.assertIsNone(self.github.latest)

    def test_debuggable_signed_candidate_and_unsigned_rebuild_are_rejected(self):
        self.github.rows[20]["assets"] = []
        self.github.add_asset(20, "collie.apk", apk(debuggable=True))
        with self.assertRaisesRegex(p.Failure, "non-debuggable"):
            self.publish()
        self.assertEqual(self.github.writes, [])
        self.github.rows[20]["assets"] = []
        self.github.add_asset(20, "collie.apk", apk())
        self.publish()
        writes = list(self.github.writes)
        with self.assertRaisesRegex(p.Failure, "non-debuggable"):
            self.helper.promote(self.inspect("promote"), self.rebuilt(debuggable=True), RUN)
        self.assertEqual(self.github.writes, writes)

    def test_download_budget_stops_large_history_before_writes(self):
        limit = len(self.github.files[self.github.rows[20]["assets"][0]["id"]])
        with patch.object(p, "MAX_DOWNLOAD_BYTES", limit):
            with self.assertRaisesRegex(p.Failure, "download budget"):
                self.publish()
        self.assertEqual(self.github.writes, [])

    def test_unrelated_historical_assets_do_not_block_package_floor(self):
        self.github.rows[10]["assets"].append({"id": 900, "name": "old-manifest.json", "digest": None})
        self.publish()
        self.assertTrue(self.github.rows[20]["prerelease"])

    def test_incomplete_metadata_upload_never_publishes(self):
        with patch.object(self.github, "upload"):
            with self.assertRaisesRegex(p.Failure, "while recording publication identity"):
                self.publish()
        self.assertTrue(self.github.rows[20]["draft"])
        self.assertEqual(self.github.writes, [])

    def test_publish_records_only_canonical_apk_without_changing_latest(self):
        result = self.publish()
        self.assertEqual(self.github.latest, 10)
        self.assertTrue(self.github.rows[20]["prerelease"])
        self.assertEqual({asset["name"] for asset in result["identity"]["assets"]},
                         {"collie.apk", p.RECORD_NAME, p.MANIFEST_NAME})
        self.assertEqual(self.github.writes, [("upload", [p.RECORD_NAME, p.MANIFEST_NAME]),
                                               ("transition", 20, True)])
        record = result["identity"]["publication"]
        self.assertEqual(record["release_id"], 20)
        self.assertEqual(record["source_commit"], self.helper.tag["source_commit"])
        canonical = p.asset_identity(self.github.assets(20)[0])
        self.assertEqual(record["apks"], [canonical])
        self.assertEqual(record["built_on"], "local")

    def test_release_manifest_binds_signed_source_and_canonical_apk(self):
        result = self.publish()
        manifest = next(asset for asset in result["identity"]["assets"] if asset["name"] == "release.json")
        self.assertEqual(json.loads(self.github.files[manifest["id"]]), {
            "schema": 1,
            "channel": "stable",
            "tag": TAG,
            "source_commit": self.helper.tag["source_commit"],
            "version_name": NAME,
            "version_code": CODE,
            "package_id": p.PACKAGE,
            "apk_name": "collie.apk",
            "apk_sha256": hashlib.sha256(apk()).hexdigest(),
            "native_artifacts_path": "build-inputs/native-artifacts.json",
        })

    def test_legacy_prerelease_can_promote_without_adding_a_manifest(self):
        self.legacy_prerelease(manifest=False)
        writes = len(self.github.writes)
        self.helper.promote(self.inspect("promote"), self.rebuilt(code=178205, name="8.36.3-3"), RUN)
        self.assertEqual(self.github.writes[writes:], [("transition", 20, False)])

    def test_canonical_prerelease_requires_its_manifest_for_promotion(self):
        self.publish()
        assets = self.github.rows[20]["assets"]
        assets[:] = [asset for asset in assets if asset["name"] != p.MANIFEST_NAME]
        with self.assertRaisesRegex(p.Failure, "missing release.json"):
            self.inspect("promote")

    def test_verify_only_binds_a_canonical_only_release_to_the_source_build(self):
        self.publish()
        self.helper.promote(self.inspect("promote"), self.rebuilt(), RUN)
        writes = list(self.github.writes)
        output = self.root / "github-output"
        args = ["apk_evidence.py", "--tag", TAG, "--scratch", str(self.root / "verify"),
                "--build-tools", str(self.helper.build_tools), "--github-output", str(output)]
        verifier = Harness(self.root / "verify", self.github)

        def source_properties(command):
            self.assertEqual(command, ["git", "show", "b" * 40 + ":gradle.properties"])
            return f"releaseVersionName={NAME}\nreleaseVersionCode={CODE}\n"

        real_run = verifier.run
        with (patch.object(apk_evidence, "GitHub", return_value=self.github),
              patch.object(apk_evidence, "Publication", return_value=verifier),
              patch.object(verifier, "signed_tag_identity", return_value=self.helper.tag),
              patch.object(verifier, "run", side_effect=lambda cmd: source_properties(cmd)
                           if cmd[0] == "git" else real_run(cmd)),
              patch.object(apk_evidence, "build_artifact", return_value=(123, 456)) as build,
              patch.object(apk_evidence.sys, "argv", args)):
            self.assertEqual(apk_evidence.main(), 0)
        build.assert_called_once_with(self.github, "b" * 40, None, legacy=False, source_branch="main")
        proof = dict(line.split("=", 1) for line in output.read_text().splitlines())
        self.assertEqual(proof["source_commit"], "b" * 40)
        self.assertEqual(proof["source_tree"], "e" * 40)
        self.assertEqual(proof["artifact_id"], "456")
        self.assertEqual(Path(proof["published_apk"]).read_bytes(), apk())
        self.assertEqual(self.github.writes, writes)

    def test_conflicting_manifest_blocks_publication(self):
        self.github.add_asset(20, p.MANIFEST_NAME, b'{"schema":1,"apk_sha256":"wrong"}')
        with self.assertRaisesRegex(p.Failure, "Release manifest differs"):
            self.publish()
        self.assertEqual(self.github.writes, [])

    def test_manifest_upload_can_resume_after_record_upload(self):
        upload = self.github.upload

        def upload_without_manifest(tag, paths):
            upload(tag, [path for path in paths if path.name != p.MANIFEST_NAME])

        with patch.object(self.github, "upload", side_effect=upload_without_manifest):
            with self.assertRaisesRegex(p.Failure, "missing release.json"):
                self.publish()
        self.assertTrue(self.github.rows[20]["draft"])
        self.helper = Harness(self.root / "retry", self.github)
        self.assertEqual(self.publish()["status"], "PRERELEASE_PUBLISHED")
        self.assertEqual(self.github.writes[-2], ("upload", [p.MANIFEST_NAME]))

    def test_published_retry_is_read_only_and_never_demotes_full_release(self):
        self.publish()
        writes = list(self.github.writes)
        self.assertEqual(self.publish()["status"], "ALREADY_PRERELEASE")
        self.assertEqual(self.github.writes, writes)
        self.github.rows[20]["prerelease"] = False
        with self.assertRaisesRegex(p.Failure, "cannot be republished"):
            self.publish()
        self.assertEqual(self.github.writes, writes)

    def test_interrupted_draft_resumes_without_replacing_assets(self):
        self.github.fail_transition = True
        with self.assertRaisesRegex(p.Failure, "interrupted"):
            self.publish()
        identities = self.github.assets(20)
        self.publish()
        self.assertEqual(self.github.assets(20), identities)
        self.assertEqual(sum(write[0] == "upload" for write in self.github.writes), 1)

    def test_changed_draft_origin_cannot_overwrite_existing_record(self):
        self.github.fail_transition = True
        with self.assertRaises(p.Failure):
            self.publish("github")
        writes = list(self.github.writes)
        with self.assertRaisesRegex(p.Failure, "origin differs"):
            self.publish("local")
        self.assertEqual(writes, self.github.writes)

    def test_beta_and_unsafe_tags_are_rejected_before_remote_reads(self):
        for tag in ("trailblazer-v8.35.1", "main", "v8.35.1/other", "v8.35.1..other", "v-flag", "v8.35.1\nother"):
            with self.subTest(tag=tag), patch.object(self.github, "release") as remote:
                with self.assertRaises(p.Failure):
                    self.helper.inspect(tag, "publish")
                remote.assert_not_called()

    def test_foreign_package_and_wrong_certificate_never_reach_writes(self):
        for changes in ({"package": "im.collie.app.trailblazer"}, {"certificate": "c" * 64}):
            with self.subTest(changes=changes):
                self.github.rows[20]["assets"] = []
                self.github.add_asset(20, "collie.apk", apk(**changes))
                with self.assertRaises(p.Failure):
                    self.publish()
                self.assertEqual(self.github.writes, [])

    def test_wrong_apk_version_fails(self):
        self.github.rows[20]["assets"] = []
        self.github.add_asset(20, "collie.apk", apk(code=CODE + 1))
        with self.assertRaisesRegex(p.Failure, "identity differs"):
            self.publish()
        self.assertFalse(self.github.writes)

    def test_draft_rejects_even_identical_alias_copies(self):
        for name in ("collie-foss.apk", "molly-continued.apk", "molly-foss-continued.apk",
                     "molly-minimal.apk", "trailblazer-beta.apk"):
            with self.subTest(name=name):
                extra = self.github.add_asset(20, name, self.beta_apk() if name == "trailblazer-beta.apk" else apk())
                with self.assertRaisesRegex(p.Failure, "Unexpected release asset set"):
                    self.publish()
                self.github.rows[20]["assets"].remove(extra)
        self.assertFalse(self.github.writes)

    def test_beta_companion_is_recorded_and_survives_promotion(self):
        self.github.add_asset(20, p.BETA_NAME, self.beta_apk())
        self.publish()
        expected = self.inspect("promote")
        record = expected["publication"]
        self.assertEqual({asset["name"] for asset in expected["assets"]},
                         {p.APK_NAME, p.BETA_NAME, p.RECORD_NAME, p.MANIFEST_NAME})
        self.assertEqual(record["beta_apk"]["name"], p.BETA_NAME)
        self.assertEqual([asset["name"] for asset in record["apks"]], [p.APK_NAME])
        result = self.helper.promote(expected, self.rebuilt(), RUN)
        self.assertEqual(result["status"], "FULL_RELEASE_PUBLISHED")
        self.assertEqual(result["identity"]["assets"], expected["assets"])

    def test_wrong_beta_companion_never_reaches_writes(self):
        for changes in ({"certificate": p.CERTIFICATE}, {"debuggable": True}, {"package": "im.example"}):
            with self.subTest(changes=changes):
                extra = self.github.add_asset(20, p.BETA_NAME, self.beta_apk(**changes))
                with self.assertRaisesRegex(p.Failure, "collie-beta.apk"):
                    self.publish()
                self.github.rows[20]["assets"].remove(extra)
        self.assertFalse(self.github.writes)

    def test_beta_companion_added_after_publication_is_rejected(self):
        self.publish()
        self.github.add_asset(20, p.BETA_NAME, self.beta_apk())
        with self.assertRaisesRegex(p.Failure, "Publication record differs"):
            self.inspect("promote")

    def beta_apk(self, **changes):
        return apk(**{"package": p.BETA_PACKAGE, "certificate": p.BETA_CERTIFICATE,
                      "code": 178201, "name": "8.36.3-1-beta1", "payload": b"beta payload", **changes})

    def legacy_prerelease(self, *, beta=None, manifest=True):
        data = apk(code=178205, name="8.36.3-3")
        self.helper.tag.update(version_code=178205, version_name="8.36.3-3")
        self.github.add(20, "v8.36.3-3", data, prerelease=True)
        for alias in sorted(p.LEGACY_APK_NAMES - {p.APK_NAME}):
            self.github.add_asset(20, alias, data)
        if beta is not None:
            self.github.add_asset(20, p.BETA_NAME, beta)
        snapshot = {**self.helper.tag, "package": p.PACKAGE, "apk_certificate_sha256": p.CERTIFICATE,
                    "release": p.release_state(self.github.rows[20]), "assets": self.helper.asset_list(20)}
        self.github.add_asset(20, p.RECORD_NAME, json.dumps(p.record_for(snapshot, "local")).encode())
        if manifest:
            canonical = next(asset for asset in snapshot["assets"] if asset["name"] == p.APK_NAME)
            self.github.add_asset(20, p.MANIFEST_NAME, json.dumps(p.release_manifest(snapshot, canonical)).encode())

    def test_wrong_historical_beta_certificate_or_debuggable_beta_fails_inspection(self):
        for changes in ({"certificate": p.CERTIFICATE}, {"debuggable": True}):
            with self.subTest(changes=changes):
                self.legacy_prerelease(beta=self.beta_apk(**changes))
                with self.assertRaisesRegex(p.Failure, "collie-beta.apk"):
                    self.inspect("promote")
        self.assertFalse(self.github.writes)

    def test_historical_aliases_and_beta_companion_survive_retry_and_promotion(self):
        self.legacy_prerelease(beta=self.beta_apk())
        result = self.publish()
        self.assertEqual(result["status"], "ALREADY_PRERELEASE")
        self.assertEqual(self.github.writes, [])
        expected = self.inspect("promote")
        record = expected["publication"]
        self.assertEqual(record["beta_apk"]["name"], p.BETA_NAME)
        self.assertEqual({asset["name"] for asset in record["apks"]}, p.LEGACY_APK_NAMES)
        result = self.helper.promote(expected, self.rebuilt(code=178205, name="8.36.3-3"), RUN)
        self.assertEqual(result["status"], "FULL_RELEASE_PUBLISHED")
        self.assertEqual(result["identity"]["assets"], expected["assets"])
        self.assertEqual(result["identity"]["publication"], record)
        self.assertEqual(self.github.writes, [("transition", 20, False)])

    def test_historical_aliases_still_require_complete_matching_assets(self):
        self.legacy_prerelease()
        assets = self.github.rows[20]["assets"]
        alias = next(asset for asset in assets if asset["name"] == "collie-foss.apk")
        assets.remove(alias)
        with self.assertRaisesRegex(p.Failure, "complete historical APK set"):
            self.inspect("promote")
        self.github.add_asset(20, "collie-foss.apk", apk(payload=b"other"))
        with self.assertRaisesRegex(p.Failure, "Profile copy differs"):
            self.inspect("promote")

    def test_published_post_cutover_prerelease_cannot_have_alias_copies(self):
        self.publish()
        for alias in sorted(p.LEGACY_APK_NAMES - {p.APK_NAME}):
            self.github.add_asset(20, alias, apk())
        with self.assertRaisesRegex(p.Failure, "Unexpected release asset set"):
            self.inspect("promote")

    def test_missing_digest_duplicate_name_and_wrong_download_fail(self):
        original = copy.deepcopy(self.github.rows[20]["assets"])
        self.github.rows[20]["assets"][0]["digest"] = None
        with self.assertRaisesRegex(p.Failure, "SHA256"):
            self.inspect()
        self.github.rows[20]["assets"] = copy.deepcopy(original + original)
        with self.assertRaisesRegex(p.Failure, "Duplicate"):
            self.inspect()
        self.github.rows[20]["assets"] = original
        self.github.corrupt_download = True
        with self.assertRaisesRegex(p.Failure, "Downloaded asset differs"):
            self.inspect()
        self.assertFalse(self.github.writes)

    def test_draft_asset_substitution_after_inspection_fails_before_writes(self):
        expected = self.inspect()
        self.github.rows[20]["assets"] = []
        self.github.add_asset(20, "collie.apk", apk(payload=b"substituted"))
        with self.assertRaisesRegex(p.Failure, "changed"):
            self.helper.publish(expected, "local", "notes")
        self.assertFalse(self.github.writes)

    def test_recreated_release_and_moved_tag_fail_before_writes(self):
        expected = self.inspect()
        self.helper.tag["tag_object"] = "c" * 40
        with self.assertRaisesRegex(p.Failure, "changed"):
            self.helper.publish(expected, "local", "notes")
        self.helper.tag["tag_object"] = "a" * 40
        self.github.rows[21] = self.github.rows.pop(20)
        self.github.rows[21]["id"] = 21
        with self.assertRaisesRegex(p.Failure, "changed"):
            self.helper.publish(expected, "local", "notes")
        self.assertFalse(self.github.writes)

    def test_publication_floor_includes_prereleases_and_legacy_profile_apks(self):
        self.github.add(30, "v8.35.2-1-rc1", apk(code=CODE + 1, name="8.35.2-1-rc1"), prerelease=True)
        with self.assertRaisesRegex(p.Failure, "every published"):
            self.publish()
        del self.github.rows[30]
        self.github.add_asset(10, "molly-minimal.apk", apk(code=CODE + 1))
        with self.assertRaisesRegex(p.Failure, "every published"):
            self.publish()
        self.assertFalse(self.github.writes)

    def test_same_code_is_not_reusable_even_if_payload_matches(self):
        self.github.add(30, "vother-legacy", apk(), prerelease=True)
        with self.assertRaisesRegex(p.Failure, "already published"):
            self.publish()
        self.assertFalse(self.github.writes)

    def test_beta_package_has_an_independent_version_history(self):
        self.github.add(30, "trailblazer-v8.36.0", apk(package="im.collie.app.trailblazer",
                        code=999999, name="8.36.0", certificate="c" * 64), prerelease=True)
        self.assertEqual(self.publish()["status"], "PRERELEASE_PUBLISHED")

    def test_maintenance_publication_and_promotion_are_rejected(self):
        branch = "release/stable/8.35"
        with self.assertRaisesRegex(p.Failure, "requires the main source branch"):
            self.helper.publish(self.inspect(), "local", "Human release notes", source_branch=branch)
        self.assertFalse(self.github.writes)
        snapshot = self.publish()["identity"]
        assets = self.github.rows[20]["assets"]
        assets[:] = [asset for asset in assets if asset["name"] != p.RECORD_NAME]
        record = {**snapshot["publication"], "source_branch": branch, "trusted_main": "a" * 40}
        self.github.add_asset(20, p.RECORD_NAME, json.dumps(record).encode())
        writes = list(self.github.writes)
        with self.assertRaisesRegex(p.Failure, "record must use the main source branch"):
            self.inspect("promote")
        with self.assertRaisesRegex(p.Failure, "record must use the main source branch"):
            self.helper.promote(snapshot, self.rebuilt(), RUN)
        self.assertEqual(self.github.writes, writes)

    def test_historical_record_keeps_main_route_without_rewriting_record(self):
        self.legacy_prerelease()
        result = self.publish()
        record = result["identity"]["publication"]
        self.assertNotIn("source_branch", record)
        self.assertEqual(self.inspect("promote")["publication"], record)

    def test_draft_tag_is_checked_again_after_final_history_scan(self):
        floor = self.helper.published_floor

        def change_tag_after_upload(candidate, *, promotion):
            result = floor(candidate, promotion=promotion)
            if any(asset["name"] == p.RECORD_NAME for asset in self.github.rows[20]["assets"]):
                self.helper.tag["tag_object"] = "d" * 40
            return result

        with patch.object(self.helper, "published_floor", side_effect=change_tag_after_upload):
            with self.assertRaisesRegex(p.Failure, "Publication record differs from the signed tag"):
                self.publish()
        self.assertTrue(self.github.rows[20]["draft"])

    def test_successful_promotion_keeps_every_immutable_asset(self):
        self.publish()
        expected = self.inspect("promote")
        assets, writes = self.github.assets(20), len(self.github.writes)
        result = self.helper.promote(expected, self.rebuilt(), RUN)
        self.assertEqual(result["status"], "FULL_RELEASE_PUBLISHED")
        self.assertEqual(self.github.latest, 20)
        self.assertEqual(self.github.assets(20), assets)
        self.assertEqual(self.github.writes[writes:], [("transition", 20, False)])
        self.assertEqual(result["identity"]["publication"], expected["publication"])

    def test_reuse_rechecks_ci_and_artifact_at_the_release_update(self):
        self.publish()
        expected = self.inspect("promote")
        ci = {"run_id": 25, "run_attempt": 1}
        build = {"build_run_id": 25, "run_attempt": 1, "job_id": 36,
                 "artifact_id": 42, "artifact_digest": "sha256:" + "a" * 64}
        run = self.helper.run
        writes = list(self.github.writes)
        apk_compared = False

        def finish_comparison():
            nonlocal apk_compared
            apk_compared = True

        for superseded in ("ci", "artifact", None):
            with self.subTest(superseded=superseded):
                evidence = self.helper.scratch / f"promotion-evidence-{superseded}"
                evidence.mkdir()
                p.write_json(evidence / "ci.json", ci)
                p.write_json(evidence / "bound-build.json", build)
                self.helper.after_compare = finish_comparison
                apk_compared = False

                def verify(command, **kwargs):
                    script = Path(command[1]).name
                    if script == "verify_release_readiness.py":
                        self.assertTrue(apk_compared)
                        self.assertEqual(self.github.writes, writes)
                        refreshed = {**ci, "run_attempt": 2} if superseded == "ci" else ci
                        p.write_json(Path(command[command.index("--report") + 1]), refreshed)
                    elif script == "apk_evidence.py":
                        self.assertTrue(apk_compared)
                        self.assertEqual(self.github.writes, writes)
                        refreshed = {**build, "artifact_id": 43} if superseded == "artifact" else build
                        p.write_json(Path(command[command.index("--output") + 1]), refreshed)
                    else:
                        return run(command, **kwargs)

                with patch.object(self.helper, "run", side_effect=verify):
                    if superseded:
                        with self.assertRaisesRegex(p.Failure, "changed before promotion"):
                            self.helper.promote(expected, self.rebuilt(), RUN, reuse_ci_evidence=evidence)
                        self.assertEqual(self.github.writes, writes)
                    else:
                        self.helper.promote(expected, self.rebuilt(), RUN, reuse_ci_evidence=evidence)
                        self.assertEqual(self.github.writes[len(writes):], [("transition", 20, False)])

    def test_notes_cannot_change_structured_build_origin(self):
        self.publish("github")
        self.github.rows[20]["body"] = "Built on: local. Reproducibility: not yet verified."
        with self.assertRaisesRegex(p.Failure, "independent local"):
            self.inspect("promote")

    def test_legacy_prerelease_is_not_modified_to_invent_a_publication_record(self):
        self.github.rows[20].update(draft=False, prerelease=True, body="Built on: local.")
        with self.assertRaisesRegex(p.Failure, "legacy releases are not rewritten"):
            self.inspect("promote")
        self.assertFalse(self.github.writes)

    def test_bad_rebuild_and_wrong_identity_never_promote(self):
        self.publish()
        expected = self.inspect("promote")
        writes = list(self.github.writes)
        with self.assertRaises(subprocess.CalledProcessError):
            self.helper.promote(expected, self.rebuilt(payload=b"different"), RUN)
        with self.assertRaisesRegex(p.Failure, "Rebuilt APK identity"):
            self.helper.promote(expected, self.rebuilt(code=CODE + 1), RUN)
        self.assertEqual(self.github.writes, writes)

    def test_signed_tag_and_assets_are_checked_again_after_rebuild(self):
        self.publish()
        expected = self.inspect("promote")
        writes = list(self.github.writes)
        self.helper.after_compare = lambda: self.helper.tag.update(tag_object="d" * 40)
        with self.assertRaisesRegex(p.Failure, "Publication record differs"):
            self.helper.promote(expected, self.rebuilt(), RUN)
        self.assertEqual(self.github.writes, writes)

    def test_same_bytes_reuploaded_under_new_asset_id_cannot_pass_promotion(self):
        self.publish()
        expected = self.inspect("promote")
        writes = list(self.github.writes)

        def replace_asset():
            self.github.rows[20]["assets"] = [a for a in self.github.rows[20]["assets"] if a["name"] != "collie.apk"]
            self.github.add_asset(20, "collie.apk", apk())

        self.helper.after_compare = replace_asset
        with self.assertRaisesRegex(p.Failure, "Publication record differs"):
            self.helper.promote(expected, self.rebuilt(), RUN)
        self.assertEqual(self.github.writes, writes)

    def test_newer_full_release_prevents_older_latest_even_after_rebuild(self):
        self.publish()
        expected = self.inspect("promote")
        writes = list(self.github.writes)
        self.helper.after_compare = lambda: self.github.add(30, "v8.35.2", apk(code=CODE + 1, name="8.35.2"))
        with self.assertRaisesRegex(p.Failure, "every full"):
            self.helper.promote(expected, self.rebuilt(), RUN)
        self.assertEqual(self.github.latest, 30)
        self.assertEqual(self.github.writes, writes)

    def test_newer_prerelease_does_not_force_stable_to_publish_that_candidate(self):
        self.publish()
        self.github.add(30, "v8.35.2-1-rc1", apk(code=CODE + 1, name="8.35.2-1-rc1"), prerelease=True)
        self.helper.promote(self.inspect("promote"), self.rebuilt(), RUN)
        self.assertEqual(self.github.latest, 20)

    def test_substituted_record_cannot_authorize_promotion(self):
        self.publish()
        expected = self.inspect("promote")
        record = next(a for a in self.github.rows[20]["assets"] if a["name"] == p.RECORD_NAME)
        self.github.rows[20]["assets"].remove(record)
        changed = {**expected["publication"], "source_commit": "d" * 40}
        self.github.add_asset(20, p.RECORD_NAME, json.dumps(changed).encode())
        with self.assertRaisesRegex(p.Failure, "Publication record differs"):
            self.helper.promote(expected, self.rebuilt(), RUN)


class ParsingTests(unittest.TestCase):
    def test_stable_tags_match_the_updater_and_feed_version_grammar(self):
        for tag in ("v8.35.2", "v8.35.2-4", "v8.35.2-alpha1", "v8.35.2-beta2", "v8.35.2-4-rc1"):
            self.assertEqual(p.stable_tag(tag), tag)
            props = f"releaseVersionName={tag[1:]}\nreleaseVersionCode={CODE}\n"
            self.assertEqual(p.version_properties(props, tag)["version_name"], tag[1:])
        for tag in ("v8.35.2-dev", "v8.35.2-SNAPSHOT", "v8.35.2-custom", "v8.35.2+build",
                    "v8.35.2-4-rc1+build", "v8.35.2-rc", "v8.35.2-rc.1", "v8.35.2-rc1-extra"):
            with self.subTest(tag=tag):
                github = Mock()
                with tempfile.TemporaryDirectory() as scratch:
                    helper = Harness(Path(scratch), github)
                    with self.assertRaises(p.Failure):
                        helper.inspect(tag, "publish")
                github.release.assert_not_called()

    def test_asset_stream_enforces_declared_length_and_removes_incomplete_output(self):
        github = p.GitHub()
        with tempfile.TemporaryDirectory() as directory:
            for data, accepted in ((b"abcd", True), (b"abc", False), (b"abcde", False)):
                output = Path(directory) / "asset.apk"
                process = Mock()
                process.__enter__ = Mock(return_value=process)
                process.__exit__ = Mock(return_value=False)
                process.stdout = io.BytesIO(data)
                process.wait.return_value = 0
                with patch.object(p.subprocess, "Popen", return_value=process):
                    if accepted:
                        github.download({"id": 1, "size": 4}, output)
                        self.assertEqual(output.read_bytes(), data)
                        output.unlink()
                        process.kill.assert_not_called()
                    else:
                        with self.assertRaises(p.Failure):
                            github.download({"id": 1, "size": 4}, output)
                        self.assertFalse(output.exists())
                        process.kill.assert_called_once()

    def test_source_version_is_exact_and_unique(self):
        valid = f"releaseVersionName={NAME}\nreleaseVersionCode={CODE}\n"
        self.assertEqual(p.version_properties(valid, TAG)["version_code"], CODE)
        for invalid in (valid + f"releaseVersionCode={CODE}\n", valid.replace(str(CODE), "0"),
                        valid.replace(NAME, "8.35.2"), valid.replace(str(CODE), "2147483648")):
            with self.assertRaises(p.Failure):
                p.version_properties(invalid, TAG)

    def test_duplicate_record_keys_are_rejected(self):
        with self.assertRaises(p.Failure):
            json.loads('{"built_on":"github","built_on":"local"}', object_pairs_hook=p.unique_object)

    def test_collection_reads_every_page_and_rejects_duplicate_ids(self):
        github = p.GitHub()
        with patch.object(github, "api", side_effect=[[{"id": i + 1} for i in range(100)], [{"id": 101}]]) as api:
            self.assertEqual(len(github.collection("releases")), 101)
            self.assertIn("page=2", api.call_args.args[0])
        with patch.object(github, "api", side_effect=[[{"id": i + 1} for i in range(100)], [{"id": 1}]]):
            with self.assertRaisesRegex(p.Failure, "duplicate"):
                github.collection("releases")

    def test_transition_writes_exact_release_id_and_explicit_latest_policy(self):
        github = p.GitHub()
        with patch.object(github, "api") as api:
            github.transition(123, prerelease=True, body="notes")
            self.assertEqual(api.call_args.args, ("releases/123",))
            self.assertEqual(api.call_args.kwargs["body"], {"draft": False, "prerelease": True,
                                                          "make_latest": "false", "body": "notes"})
            github.transition(123, prerelease=False, body="verified")
            self.assertEqual(api.call_args.kwargs["body"]["make_latest"], "true")


@unittest.skipUnless(shutil.which("git") and shutil.which("ssh-keygen"), "Git and SSH tools required")
class SignedTagTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        temporary_environment = patch.dict(os.environ, {"TMPDIR": str(self.root)})
        temporary_environment.start()
        self.addCleanup(temporary_environment.stop)
        self.source, self.reader = self.root / "source", self.root / "reader"
        self.source.mkdir()
        self.reader.mkdir()
        self.key = self.root / "fixture-signing-key"
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(self.key)], check=True)
        self.git(self.source, "init", "-q")
        self.git(self.source, "config", "user.name", "Release fixture")
        self.git(self.source, "config", "user.email", "fixture@example.invalid")
        self.git(self.source, "config", "gpg.format", "ssh")
        self.git(self.source, "config", "user.signingKey", str(self.key))
        (self.source / "gradle.properties").write_text(f"releaseVersionName={NAME}\nreleaseVersionCode={CODE}\n")
        changelog = self.source / f"fastlane/metadata/android/en-US/changelogs/{CODE}.txt"
        changelog.parent.mkdir(parents=True)
        changelog.write_text("Fixture change\n")
        self.git(self.source, "add", ".")
        self.git(self.source, "-c", "commit.gpgSign=false", "commit", "-qm", "Local fixture")
        self.git(self.source, "tag", "-s", "-m", "Fixture release", TAG)
        self.git(self.reader, "init", "-q")
        self.git(self.reader, "remote", "add", "origin", str(self.source))
        signers = self.reader / ".github/release-signers"
        signers.parent.mkdir()
        signers.write_text('fixture@example.invalid namespaces="git" ' + self.key.with_suffix(".pub").read_text())
        self.helper = p.Publication(self.reader, self.root / "scratch", self.root / "unused")

    def git(self, directory, *args):
        return subprocess.check_output(["git", "-C", str(directory), *args], stderr=subprocess.PIPE, text=True).strip()

    def test_actual_approved_ssh_tag_binds_exact_source_and_version(self):
        result = self.helper.tag_identity(TAG)
        self.assertEqual(result["source_commit"], self.git(self.source, "rev-parse", "HEAD"))
        self.assertEqual(result["source_tree"], self.git(self.source, "rev-parse", "HEAD^{tree}"))
        self.assertEqual(result["tag_object"], self.git(self.source, "rev-parse", TAG))
        self.assertEqual(result["version_code"], CODE)

    @unittest.skipUnless(shutil.which("bash"), "Bash required")
    def test_notes_step_reads_only_nonempty_regular_files_from_the_signed_commit(self):
        workflow = (ROOT / ".github/workflows/release.yml").read_text()
        step = workflow.split("      - name: Read release notes from the signed tag commit\n", 1)[1]
        step = step.split("\n      - ", 1)[0]
        self.assertIn("SOURCE_COMMIT: ${{ steps.identity.outputs.source_commit }}", step)
        script = dedent(step.split("        run: |\n", 1)[1])
        relative = Path(f"docs/release-notes/{NAME}.md")
        notes = self.source / relative
        notes.parent.mkdir(parents=True)
        payload = b"Signed notes with trailing spaces  \n"
        for mode in ("regular", "executable", "empty", "symlink", "tree"):
            with self.subTest(mode=mode):
                if mode == "symlink":
                    notes.symlink_to("../../gradle.properties")
                elif mode == "tree":
                    notes.mkdir()
                    (notes / "child").write_bytes(payload)
                else:
                    notes.write_bytes(b"" if mode == "empty" else payload)
                    if mode == "executable":
                        notes.chmod(0o755)
                self.git(self.source, "add", ".")
                self.git(self.source, "-c", "commit.gpgSign=false", "commit", "-qm", mode)
                self.git(self.source, "tag", "-fs", "-m", mode, TAG)
                identity = self.helper.tag_identity(TAG)
                result = subprocess.run(["bash", "-e", "-c", script], cwd=self.reader, text=True,
                                        capture_output=True, env={
                                            **os.environ, "SOURCE_COMMIT": identity["source_commit"],
                                            "VERSION": NAME, "RUNNER_TEMP": str(self.root),
                                            "GITHUB_SERVER_URL": "https://github.com",
                                            "GITHUB_REPOSITORY": p.REPOSITORY, "GITHUB_RUN_ID": "123",
                                        })
                if mode == "regular":
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertTrue((self.root / "notes.md").read_bytes().startswith(payload))
                else:
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(f"nonempty regular file at {relative}", result.stdout)
                if mode == "tree":
                    shutil.rmtree(notes)
                else:
                    notes.unlink()

    @unittest.skipUnless(shutil.which("bash"), "Bash required")
    def test_publication_requires_a_prepared_stable_commit(self):
        workflow = (ROOT / ".github/workflows/release.yml").read_text()
        publish = workflow.split("  verify:", 1)[0]
        name = "      - name: Require a prepared Stable release\n"
        self.assertLess(publish.index(name), publish.index("publication.py publish"))
        script = dedent(publish.split(name, 1)[1].split("\n      - ", 1)[0].split("        run: |\n", 1)[1])
        commit = self.git(self.source, "rev-parse", "HEAD")
        (self.root / "server").mkdir()
        (self.root / "server/repo").symlink_to(self.source)
        checker = self.root / "workspace/tooling/reproducible-builds/verify-release-prep.py"
        checker.parent.mkdir(parents=True)
        for body, accepted in (("print('true')", True), ("print('false')", False), ("raise SystemExit(1)", False)):
            with self.subTest(body=body):
                checker.write_text(body + "\n")
                shutil.rmtree(self.root / "release-source", ignore_errors=True)
                result = subprocess.run(["bash", "-e", "-c", script], cwd=self.root, text=True, capture_output=True, env={
                    **os.environ, "SOURCE_COMMIT": commit, "RUNNER_TEMP": str(self.root),
                    "GITHUB_SERVER_URL": str(self.root / "server"), "GITHUB_REPOSITORY": "repo",
                    "GITHUB_WORKSPACE": str(self.root / "workspace"),
                })
                self.assertEqual(result.returncode == 0, accepted, result.stdout + result.stderr)
                self.assertEqual("is not a prepared Stable release" in result.stdout, not accepted)

    def test_lightweight_and_unsigned_annotated_tags_are_rejected(self):
        for annotated in (False, True):
            self.git(self.source, "tag", "-d", TAG)
            args = ("tag", "-a", "-m", "Unsigned", TAG) if annotated else ("tag", TAG)
            self.git(self.source, "-c", "tag.gpgSign=false", *args)
            with self.assertRaises(p.Failure):
                self.helper.tag_identity(TAG)

    def test_approved_signed_tag_cannot_be_aliased_under_another_release_name(self):
        other_tag = "v8.35.1-4-rc2"
        self.git(self.source, "tag", "-s", "-m", "Signed for a different release name", other_tag)
        other_object = self.git(self.source, "rev-parse", other_tag)
        signers = str(self.reader / ".github/release-signers")
        self.git(self.source, "-c", "gpg.ssh.allowedSignersFile=" + signers, "verify-tag", other_object)
        # Source version still matches TAG, but the signed object's own name does not.
        self.git(self.source, "update-ref", "refs/tags/" + TAG, other_object)
        github = FakeGitHub()
        github.add(20, TAG, apk(), draft=True)
        self.helper.github = github
        with self.assertRaisesRegex(p.Failure, "Signed tag header"):
            self.helper.inspect(TAG, "publish")
        self.assertEqual(github.writes, [])

    def test_signed_release_tag_must_directly_name_the_source_commit(self):
        inner_tag = "v8.35.1-4-rc2"
        self.git(self.source, "tag", "-s", "-m", "Inner tag", inner_tag)
        self.git(self.source, "tag", "-f", "-s", "-m", "Nested tag", TAG, inner_tag)
        with self.assertRaisesRegex(p.Failure, "point directly to a commit"):
            self.helper.tag_identity(TAG)

    def test_other_signer_cannot_use_a_valid_signature(self):
        other = self.root / "other-key"
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(other)], check=True)
        (self.reader / ".github/release-signers").write_text('fixture@example.invalid namespaces="git" ' +
                                                           other.with_suffix(".pub").read_text())
        with self.assertRaises(subprocess.CalledProcessError):
            self.helper.tag_identity(TAG)


class PromotionWorkflowTests(unittest.TestCase):
    def test_failed_job_retry_uses_the_original_identity_artifact_id(self):
        workflow = (ROOT / '.github/workflows/promote.yml').read_text()
        check, final = workflow.split('  compare-and-promote:', 1)
        self.assertIn('identity_artifact_id: ${{ steps.identity-artifact.outputs.artifact-id }}', check)
        self.assertIn('- id: identity-artifact\n        uses: actions/upload-artifact@', check)
        self.assertIn('needs: [check, build]', final)
        self.assertIn('artifact-ids: ${{ needs.check.outputs.identity_artifact_id }}', final)
        self.assertNotIn('name: promotion-identity-${{ github.run_id }}-${{ github.run_attempt }}', final)

    def test_promotion_requires_main_for_inspection_and_both_ci_checks(self):
        workflow = (ROOT / ".github/workflows/promote.yml").read_text()
        check, final = workflow.split("  compare-and-promote:", 1)
        self.assertNotIn("inputs.source_branch", workflow)
        self.assertEqual(check.count("--source-branch main"), 3)
        self.assertEqual(final.count("--source-branch main"), 4)
        self.assertIn('cmp "$RUNNER_TEMP/promotion-evidence/ci.json" "$RUNNER_TEMP/promotion-evidence/final-ci.json"', final)
        self.assertIn(
            'cmp "$RUNNER_TEMP/promotion-evidence/bound-build.json" "$RUNNER_TEMP/promotion-evidence/final-bound-build.json"',
            final,
        )

    def test_prerelease_compares_draft_bytes_before_mutation(self):
        workflow = (ROOT / ".github/workflows/release.yml").read_text()
        publish, verify = workflow.split("  verify:", 1)
        self.assertIn("--allow-draft --tag", publish)
        self.assertIn("--bound-build", publish)
        self.assertIn('result=$(env -u GH_TOKEN bash', publish)
        self.assertLess(publish.index("verify-apk-match.sh"), publish.index("publication.py publish"))
        self.assertIn("inputs.verify_only", verify)
        self.assertIn("--legacy-build-run", verify)
        self.assertIn("--verify-artifact-dir", verify)
        self.assertNotIn("write", verify)

    def test_final_promotion_refreshes_exact_source_ci_after_rebuild(self):
        workflow = (ROOT / '.github/workflows/promote.yml').read_text()
        final = workflow.split('  compare-and-promote:', 1)[1]
        self.assertIn('actions: read', final)
        self.assertIn('SOURCE_COMMIT: ${{ needs.check.outputs.source_commit }}', final)
        self.assertIn('verify_release_readiness.py --repository "$GH_REPO" --sha "$SOURCE_COMMIT"', final)
        self.assertIn('--report "$RUNNER_TEMP/promotion-evidence/final-ci.json"', final)
        self.assertLess(final.index('verify_release_readiness.py'), final.index('publication.py promote'))

    def test_opt_in_ci_reuse_preserves_defaults_permissions_concurrency_and_order(self):
        workflow = (ROOT / ".github/workflows/promote.yml").read_text()
        header, rest = workflow.split("\njobs:\n", 1)
        check, rest = rest.split("\n  build:\n", 1)
        build, final = rest.split("\n  compare-and-promote:\n", 1)
        self.assertIn("reuse_ci_artifact:\n", header)
        self.assertIn("default: false", header)
        self.assertNotIn("verify_only", workflow)
        self.assertIn("permissions:\n  contents: read\n", header)
        self.assertIn("group: release-im.collie.app\n  cancel-in-progress: false", header)
        self.assertNotIn("write", check)
        self.assertIn("if: ${{ !inputs.reuse_ci_artifact }}", build)
        self.assertIn("uses: ./.github/workflows/build-release.yml", build)
        self.assertIn("(inputs.reuse_ci_artifact && needs.build.result == 'skipped')", final)
        self.assertIn("(!inputs.reuse_ci_artifact && needs.build.result == 'success')", final)
        self.assertLess(final.index("apk_evidence.py --ci-report"), final.index("apk_evidence.py --tag"))
        self.assertLess(final.index("apk_evidence.py --verify-artifact-dir"), final.index("verify-apk-match.sh"))
        self.assertLess(final.index("verify-apk-match.sh"), final.index("publication.py promote"))
        self.assertIn('--reuse-ci-evidence "$RUNNER_TEMP/promotion-evidence"', final)
        self.assertIn("env -u GH_TOKEN bash", final)


class GitHubReleaseLookupTests(unittest.TestCase):
    """The real lookup, with only the gh API transport replaced."""

    def lookup(self, rows):
        github = p.GitHub()
        calls = []

        def api(suffix, **_):
            calls.append(suffix)
            require_page = suffix.startswith("releases?per_page=100&page=")
            self.assertTrue(require_page, suffix)
            return copy.deepcopy(rows) if suffix.endswith("page=1") else []

        github.api = api
        return github, calls

    def test_draft_release_is_found_without_the_tags_endpoint(self):
        github, calls = self.lookup([{"id": 7, "tag_name": TAG, "draft": True, "prerelease": False},
                                     {"id": 6, "tag_name": "v8.35.1-3-rc2", "draft": False, "prerelease": False}])
        self.assertEqual(github.release(TAG)["id"], 7)
        self.assertFalse(any("releases/tags/" in call for call in calls))

    def test_missing_or_duplicate_release_is_rejected(self):
        for rows in ([], [{"id": 7, "tag_name": TAG}, {"id": 8, "tag_name": TAG}]):
            github, _ = self.lookup(rows)
            with self.assertRaisesRegex(p.Failure, "exactly one GitHub release"):
                github.release(TAG)


if __name__ == "__main__":
    unittest.main()
