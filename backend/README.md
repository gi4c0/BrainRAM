# BrainRAM server

Rust (axum + sqlx) sync server for BrainRAM: auth, push/pull sync with per-field
last-writer-wins, content-addressed blobs with thumbnails, link previews, and a
WebSocket nudge. Postgres is the source of truth.

## Run locally

```sh
createdb brainram
DATABASE_URL=postgres://localhost/brainram JWT_SECRET=$(openssl rand -hex 32) cargo run
```

Migrations run on startup. Tests need a Postgres the user can create databases on:

```sh
DATABASE_URL=postgres://localhost/postgres cargo test
```

| Env | Default | |
| --- | --- | --- |
| `DATABASE_URL` | required | |
| `JWT_SECRET` | required | at least 32 bytes |
| `BIND_ADDR` | `0.0.0.0:8080` | |
| `DATA_DIR` | `./data` | blobs live in `blobs/`, uploads in flight in `tmp/` |
| `REGISTRATION_OPEN` | `false` | when false, only the first account can register |
| `MAX_BLOB_BYTES` | `104857600` | |
| `LINK_ENRICHMENT` | `true` | fetch link metadata for items with a URL |

## Deploy

```sh
cp .env.example .env   # set DOMAIN, POSTGRES_PASSWORD, JWT_SECRET
docker compose up -d
```

Caddy terminates TLS for `DOMAIN`.

NixOS: `flake.nix` exports the package and `nixosModules.default` (`services.brainram`):
a systemd service on the local Postgres (peer auth over the Unix socket). Set
`environmentFile` to a file with `JWT_SECRET=…`; other env vars go in `settings`.
`dataDir` must also be backed up. Nightly backups: `deploy/backup.sh <dir>` from cron
(Postgres custom-format dump plus a tarball of the blob volume, 14 days kept).
Restore: `docker compose exec -T db pg_restore -U brainram -d brainram --clean < db-….dump`,
then untar the blob archive into the `blobs` volume.

## API

All endpoints except register/login/refresh need `Authorization: Bearer <access_token>`.
Errors are `{"error": "<code>", "message": "…"}`.

| Method | Path | |
| --- | --- | --- |
| POST | `/auth/register` | `{email, password, display_name, device_name}` → tokens (201) |
| POST | `/auth/login` | `{email, password, device_name}` → tokens |
| POST | `/auth/refresh` | `{refresh_token}` → tokens; the refresh token rotates on every call |
| POST | `/auth/logout` | revokes this device |
| GET | `/me` | |
| GET / DELETE | `/devices`, `/devices/{id}` | list or revoke devices |
| POST | `/sync/push` | see below |
| GET | `/sync/pull?cursor=&limit=` | see below |
| GET | `/sync/ws` | WebSocket; server sends the text frame `changes` |
| PUT / GET / HEAD | `/blobs/{sha256}` | upload, download, exists |
| GET | `/links/preview?url=` | `{title, site, image, reading_min, type}` |

Tokens: `{access_token, access_expires_in, refresh_token, user_id, device_id}`. Access
tokens last 15 minutes. A rotated refresh token stays valid for 2 minutes so a lost
response can be retried; reuse after that revokes the device.

### Sync protocol

`/sync/*` requests must send `X-BrainRAM-Protocol: 1`. Versions below the supported
minimum get `426 Upgrade Required`.

**Entities** (wire name → table): `group` → `item_group`, `item`, `sub_item`,
`attachment`, `reminder`. Columns as in `migrations/0001_init.sql`. Clients generate
UUIDv7 ids.

**HLC** strings are `{wall_ms:015}-{counter:05}-{device_id}`; compare them as plain
strings. The node must be the pushing device's `device_id`. HLCs more than an hour
ahead of the server clock are rejected (`clock_skew`). The server writes with node
`00000000-0000-0000-0000-000000000000`.

**Push** `POST /sync/push`, up to 500 ops:

```json
{"ops": [{"op_id": "<uuid>", "entity": "item", "id": "<uuid>",
          "fields": {"text": {"value": "milk", "hlc": "…"}}}]}
```

→ `{"accepted": [op_id…], "rejected": [{"op_id", "reason"}]}`. Each field is applied
only if its HLC beats the stored one. Retrying an applied `op_id` is accepted again
with no effect. Reasons: `invalid`, `forbidden`, `parent_missing`, `conflict`
(rename onto an existing group name), `clock_skew`. Revert rejected ops locally.
Send ops in outbox order: a group before items filed into it, an item before its
children. Delete is `deleted_at`; nothing is hard-deleted.

Client-writable fields:

- group: `name`, `sort_key`, `created_at`, `deleted_at` (owner only)
- item: `group_id`, `assignee_id`, `kind` (`text|link|image|file`), `text`,
  `description`, `url`, `link_meta`, `priority` (0–3), `geo_lat`, `geo_lng`,
  `geo_radius_m`, `geo_label`, `sort_key`, `created_at`, `updated_at`, `done_at`,
  `done_by` (must be yourself), `deleted_at`
- sub_item: `item_id` (create only), `text`, `sort_key`, `done_at`, `deleted_at`
- attachment: `item_id` (create only), `blob_hash`, `mime`, `size_bytes`,
  `file_name`, `width`, `height`, `thumb_hash`, `sort_key`, `deleted_at`
- reminder: `item_id` (create only), `fire_at`, `rrule`, `snoozed_until`,
  `fired_at`, `deleted_at`

Server-set: `owner_id`, `name_norm`, `merged_into`, `creator_id`, `field_hlc`.

**Pull** `GET /sync/pull?cursor=<n>` (start at 0, page size up to 1000) →
`{"changes": [{"entity", "id", "data", "revoked"}], "cursor", "has_more"}`. `data`
is the entity's full current row with `field_hlc`; merge it field by field with the
same HLC rule. `revoked: true` means the user can no longer see it: purge it
locally. Repeat while `has_more`. Pull after every push, since the server may
adjust what you pushed (below).

**Server-side adjustments**, each written with a newer server HLC:

- A new group whose name matches a live group of the same owner gets
  `deleted_at` and `merged_into`: remap its items to `merged_into`. Items pushed
  into it later are remapped by the server.
- Deleting a group moves its items to their creators' Inboxes (`group_id` null).
  Items filed into a deleted group land in the Inbox.
- Moving an item where its assignee isn't a member clears `assignee_id`.
- Changing `url` clears `link_meta`; the server fills it in shortly after.
- Image attachments get `thumb_hash`, `width` and `height` once the blob is uploaded.

**Blobs**: push the attachment row first, then `PUT /blobs/{sha256}` with the raw
bytes (200 if already stored, 201 when stored). Only users who can see an
attachment referencing the hash can upload or read it.

## Not built yet

- Sharing (M4): invites, member management, group snapshot on join, `group_revoked`
  events, assignment push (FCM/UnifiedPush). Membership is already enforced for
  access; group owners are members.
- Tombstone and change-log garbage collection (the PRD's 90 days). Until then the
  log is kept whole, so pulling from cursor 0 is always a full resync.
- Resumable (chunked) blob uploads; uploads restart from zero.
- OpenAPI spec for client codegen.
