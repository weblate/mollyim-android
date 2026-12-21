## Summary

<!-- Keep PRs well scoped (one feature or fix per PR). Stacked PRs are welcome. For larger changes, discuss in the Collie Matrix room or open an issue first. -->

## Testing

<!-- Describe the tests or checks you ran. Include screenshots for UI changes when helpful (optional for outside contributors). -->

## Checklist

- [ ] Each non-merge commit includes one `Layer: <name>` trailer matching an entry in [`tooling/layers.toml`](../tooling/layers.toml) (e.g., `Layer: docs` or `Layer: settings`). Outside contributors without signing keys can still open a PR; a maintainer can help if needed.
- [ ] PRs land with a merge commit (not squash or rebase) so every commit keeps its `Layer:` trailer.
