# Which tests run when

| When | What runs | What a failure stops |
| --- | --- | --- |
| Draft PR | Fast lint and layer trailers | Merging |
| PR that only changes `docs/` or top-level `.md` files | The same | Merging |
| Any other PR | Every unit test. Build changes also build the release APK and TrailBlazer Beta | Merging, if a unit test, fast lint or layer trailers fails |
| After a merge, on `main` | Every unit test and the release APK, compiled from scratch | Releasing that commit |
| Every night, if `main` changed | `nightly.yml` | Nothing by itself. It opens an issue |
| Release | [The release steps](../RELEASING.md) | That release |

We have GitHub's free runners, shared by all our repositories, and no paid testers. So a PR should be tested in about
half an hour, a release never waits for a nightly, and nothing needs days of testing.

## Rules

- **A pull request needs the `Tests passed` status to merge.** `tests-passed.yml` sets it. Don't require the
  `Unit tests` job instead: GitHub counts a skipped job as passed, and that job is skipped on drafts and after a title edit.
- **PRs reuse the code `main` compiled, but never its test results.** Only `main` saves compiled code, and it never
  reuses any itself, so a bad cached file cannot reach a release.
- **A failing `main` doesn't block everything.** An older commit that passed can still be released.
- **Revert first, then fix.** Never revert a database change that has shipped. Fix it with a new one.
- **A flaky test** gets one more try. If it protects messages, keys or the lock, fix it. Never move or skip it.
- **Don't connect the self-hosted runner to this repository.** It is public, so anyone's PR could run code on it.
