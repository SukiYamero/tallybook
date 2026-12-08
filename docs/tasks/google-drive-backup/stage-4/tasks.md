# Stage 4 — Access setting and erasure

Gated like stage 3. Product rules: [Access, association and backup](../../../business-logic.md#access-association-and-backup).

Planned tasks:

- **Local access after sign-out** — device setting (default disabled; stage 2's sign-out already
  behaves as disabled). Enabled: the retained Google dataset stays open and editable after sign-out,
  owner unchanged, backup stopped until the same account signs in. Explicit signed-out state persisted
  separately from SDK credential presence; startup honors it before any token request.
- **Account replacement** — signing in as B while A's data is retained: offer reconnecting A or an
  explicit replacement, allowed only when A's data is protected by a verified backup.
- **Guest erasure** — offline, confirmation only; deletes the guest database and guest-owned local
  artifacts.
- **Google erasure** — fresh owner authentication, Drive access and connectivity; stops the
  coordinator, deletes every Tallybook file of the account (bases, protection bases and changes),
  verifies the listing is empty, then deletes the local dataset and retained record and revokes
  access. Partial failure stays visibly pending and blocks re-upload; other devices pause with
  `backups_missing` and show the D3 choice.
- **Final independent review of B** (Sonnet, adversarial), then user acceptance on the Xiaomi.

Play readiness (production project, branding verification, public privacy/deletion pages, Play
signing client, Data safety) is a separate increment; see the [README](../README.md#google-cloud-platform-configuration-and-play-readiness).
