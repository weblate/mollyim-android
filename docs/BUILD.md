# Building Collie

Start with the [contributor guide](../.github/CONTRIBUTING.md) to set up your SDK,
build a debug APK, and run tests.

The application source is maintained directly in this repository. See the
[maintainer development cycle](https://github.com/0cwa/collie-release-engineering/blob/main/docs/DEVELOPMENT-CYCLE.md),
the [source verification guide](security/VERIFY.md), and
[RELEASING.md](RELEASING.md) for the release build and signing process.
The release build uses `tooling/reproducible-builds/build-release.sh` and the
native inputs recorded in `build-inputs`.


## Beta release preparation

When a Beta preparation merges to `main`, "PR checks" builds that TrailBlazer APK (`beta-release-build-<run ID>`) instead of the Stable one. Sign that build once the run passes. Dispatching `Build unsigned release APK` is only needed if that build is unavailable.

Prepare a Beta source commit on a review branch with a version code above the last Beta hold. For example, from a clean source commit after the release notes are ready:

```sh
python3 tooling/collie-log/stamp.py 8.36.3-3-beta1 --edition beta --version-code 178302 --date 2026-11-24
```

Review and commit the generated Beta release record, changelog, and version properties. The normal build keeps preparation optional. To require it locally, run `COLLIE_BUILD_EDITION=beta COLLIE_REQUIRE_RELEASE_PREP=1 tooling/reproducible-builds/build-release.sh <output-dir>`; the verifier must report a prepared Beta build before Gradle receives `-PcollieReleasePrepared=true`.

The workflow enables that strict check only for a direct `workflow_dispatch` on `0cwa/collieim-android` main, with the caller workflow matching the running workflow, and the requested `ref` exactly equal to the dispatch SHA. Dispatch `Build unsigned release APK` on `main`, choose `beta`, and enter the full SHA of the prepared commit. A direct Stable dispatch of `main` is checked the same way. Other workflow calls do not opt into strict preparation.

If unrelated changes land on `main` before the preparation merges, recreate the
preparation from the updated clean `main` with the pending fragments still present.
Dispatch the new prepared commit after it lands. Changing the dispatch SHA alone
leaves the recorded preparation source unchanged.
