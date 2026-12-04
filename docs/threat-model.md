# Wallet simulation threat model

The app handles synthetic identities and simulated balances. Treat the browser, request body, bearer token, and cookies as untrusted input. PostgreSQL remains the source of truth for identities and wallet records.

- A short PIN has low entropy. Argon2id with a unique salt raises offline guessing cost. Per-phone and per-peer rate limits and persisted lockout limit online guessing. The simulation displays its mock registration code and therefore does not prove phone ownership.
- Refresh tokens are random and stored as digests. Rotation serializes on the family root. Reuse and logout revoke refresh capability and block subsequent spending requests for that family. An issued access token can still authorize reads until it expires. Use HTTPS and keep the access token in browser memory.
- Keep signing keys and database credentials in environment configuration. The local process uses an ephemeral signing key when none is set. Configure a randomly generated base64 key of at least 32 bytes for stable sessions and pending OTP challenges across restarts.
- The API responds with no-store cache policy. The refresh cookie is Secure, HttpOnly, and SameSite Strict. Deploy the frontend and API on a single origin. Configure a trusted proxy boundary before deriving client addresses from forwarding headers.
- Audit metadata excludes PINs, OTPs, refresh tokens, and full phone numbers. Retain database backups and audit data within the deployment's access boundary.
