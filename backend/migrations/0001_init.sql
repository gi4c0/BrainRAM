-- BrainRAM server schema. Synced entities mirror the PRD data model; every
-- syncable column has its last-write HLC in field_hlc (per-field LWW).

CREATE TABLE app_user (
  id            uuid PRIMARY KEY,
  email         text UNIQUE NOT NULL,
  display_name  text NOT NULL,
  password_hash text NOT NULL,
  created_at    timestamptz NOT NULL
);

-- One row per signed-in device. Holds the rotating refresh token (hashed).
CREATE TABLE device (
  id                 uuid PRIMARY KEY,
  user_id            uuid NOT NULL REFERENCES app_user,
  name               text NOT NULL,
  refresh_hash       bytea NOT NULL,
  prev_refresh_hash  bytea,
  rotated_at         timestamptz NOT NULL,
  created_at         timestamptz NOT NULL,
  last_seen_at       timestamptz NOT NULL,
  revoked_at         timestamptz
);
CREATE INDEX device_user_idx ON device (user_id);
CREATE UNIQUE INDEX device_refresh_idx ON device (refresh_hash);
CREATE INDEX device_prev_refresh_idx ON device (prev_refresh_hash);

CREATE TABLE item_group (
  id           uuid PRIMARY KEY,
  owner_id     uuid NOT NULL REFERENCES app_user,
  name         text NOT NULL,
  name_norm    text NOT NULL,          -- lower(trim(name))
  sort_key     text NOT NULL,
  created_at   timestamptz NOT NULL,
  deleted_at   timestamptz,
  -- Set when a group created offline duplicated an existing (owner, name_norm):
  -- clients remap items from this group to merged_into.
  merged_into  uuid REFERENCES item_group,
  field_hlc    jsonb NOT NULL
);
-- Unique among live groups only, so a deleted name can be reused.
CREATE UNIQUE INDEX item_group_owner_name_idx
  ON item_group (owner_id, name_norm) WHERE deleted_at IS NULL;

CREATE TABLE group_member (
  group_id    uuid REFERENCES item_group,
  user_id     uuid REFERENCES app_user,
  role        text NOT NULL CHECK (role IN ('owner','editor')),
  joined_at   timestamptz NOT NULL,
  PRIMARY KEY (group_id, user_id)
);
CREATE INDEX group_member_user_idx ON group_member (user_id);

CREATE TABLE item (
  id           uuid PRIMARY KEY,
  group_id     uuid REFERENCES item_group,   -- NULL = creator's Inbox
  creator_id   uuid NOT NULL REFERENCES app_user,
  assignee_id  uuid REFERENCES app_user,     -- NULL = notify creator
  kind         text NOT NULL CHECK (kind IN ('text','link','image','file')),
  text         text NOT NULL DEFAULT '',
  description  text NOT NULL DEFAULT '',
  url          text,
  link_meta    jsonb,                        -- title, site, image, reading_min, type
  priority     smallint NOT NULL DEFAULT 0 CHECK (priority BETWEEN 0 AND 3),
  geo_lat      double precision,
  geo_lng      double precision,
  geo_radius_m integer,
  geo_label    text,
  sort_key     text NOT NULL,
  created_at   timestamptz NOT NULL,
  updated_at   timestamptz NOT NULL,
  done_at      timestamptz,
  done_by      uuid REFERENCES app_user,
  deleted_at   timestamptz,
  field_hlc    jsonb NOT NULL
);
CREATE INDEX item_group_idx ON item (group_id);
CREATE INDEX item_creator_idx ON item (creator_id);

CREATE TABLE sub_item (
  id          uuid PRIMARY KEY,
  item_id     uuid NOT NULL REFERENCES item,
  text        text NOT NULL,
  sort_key    text NOT NULL,
  done_at     timestamptz,
  deleted_at  timestamptz,
  field_hlc   jsonb NOT NULL
);
CREATE INDEX sub_item_item_idx ON sub_item (item_id);

CREATE TABLE attachment (
  id          uuid PRIMARY KEY,
  item_id     uuid NOT NULL REFERENCES item,
  blob_hash   text NOT NULL,      -- sha256 hex, content-addressed
  mime        text NOT NULL,
  size_bytes  bigint NOT NULL,
  file_name   text,
  width       integer,
  height      integer,
  thumb_hash  text,
  sort_key    text NOT NULL,
  deleted_at  timestamptz,
  field_hlc   jsonb NOT NULL
);
CREATE INDEX attachment_item_idx ON attachment (item_id);
CREATE INDEX attachment_blob_idx ON attachment (blob_hash);
CREATE INDEX attachment_thumb_idx ON attachment (thumb_hash);

CREATE TABLE reminder (
  id             uuid PRIMARY KEY,
  item_id        uuid NOT NULL REFERENCES item,
  fire_at        timestamptz NOT NULL,
  rrule          text,           -- P2 recurrence (RFC 5545)
  snoozed_until  timestamptz,
  fired_at       timestamptz,
  deleted_at     timestamptz,
  field_hlc      jsonb NOT NULL
);
CREATE INDEX reminder_item_idx ON reminder (item_id);

-- Append-only feed that pull reads. One op can write several rows (an item
-- moving groups is logged for the old and the new group, with its children),
-- so op_id is not unique here; idempotency lives in applied_op.
CREATE TABLE change_log (
  server_seq  bigserial PRIMARY KEY,
  entity      text NOT NULL,
  entity_id   uuid NOT NULL,
  group_id    uuid,              -- for access filtering; NULL = owner's Inbox
  owner_id    uuid,              -- for Inbox items
  op_id       uuid,              -- NULL for server-originated writes
  changed_at  timestamptz NOT NULL
);
CREATE INDEX change_log_group_idx ON change_log (group_id, server_seq);
CREATE INDEX change_log_owner_idx ON change_log (owner_id, server_seq) WHERE group_id IS NULL;

CREATE TABLE applied_op (
  op_id       uuid PRIMARY KEY,
  user_id     uuid NOT NULL REFERENCES app_user,
  applied_at  timestamptz NOT NULL
);
