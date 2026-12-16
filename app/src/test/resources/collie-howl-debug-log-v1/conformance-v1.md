# v1 conformance

- Accept valid age v1 X25519 ciphertext up to 5 MiB by default (configurable with `--max-upload` or `HOWL_MAX_UPLOAD` in bytes) and return an opaque ID.
- Reject oversized bodies and malformed/non-age ciphertext.
- Never expose public GET routes; require bearer authentication for admin reads and deletes.
- Enforce configured quota, expire stored ciphertext at TTL, and never inspect plaintext.
