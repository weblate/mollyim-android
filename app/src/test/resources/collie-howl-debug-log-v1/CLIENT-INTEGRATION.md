# Client integration

Compress the log with gzip, encrypt it locally using age v1 and the current X25519 public recipient, and POST the binary ciphertext to `/v1/logs` with `X-Howl-Key-Id`. Keep the returned ID and expiry for support. Never send plaintext or the identity to the service. The maximum ciphertext size is 5 MiB by default (configurable with `--max-upload` or `HOWL_MAX_UPLOAD` in bytes).

The key ID is a client-supplied label of 1–64 ASCII letters, digits, underscores or hyphens. The service validates its syntax only: it does not retain the label, look up a key, verify the recipient, or enforce rotation. Distribute the current recipient and its label together through a trusted channel. When rotating, retain old private identities until all logs encrypted to them have expired or been deleted. Operators must know which identity to try; the server cannot recover the label.

An administrator can pull a receipt using `collie-howl pull --url URL --id ID --token-file TOKEN_FILE --output log.age` and decrypt using `collie-howl decrypt --identity-file IDENTITY_FILE --input log.age --output log`. Protect the token and identity files. `keygen` prints a usable `key_id` alongside the identity and recipient.
