-- Archive metadata. Blobs live only in the store; rows here point at them by blob_id.

create table folders (
  id uuid primary key default gen_random_uuid(),
  parent_id uuid references folders (id) on delete restrict,
  name text not null check (char_length(name) between 1 and 255),
  visibility text not null check (visibility in ('public', 'private')),
  owner_sub text not null check (char_length(owner_sub) between 1 and 255),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  constraint folders_not_own_parent check (parent_id is distinct from id)
);

create unique index folders_sibling_name on folders (parent_id, lower(name)) where parent_id is not null;
create unique index folders_one_public_root on folders (visibility) where parent_id is null and visibility = 'public';
create unique index folders_one_private_root_per_owner on folders (owner_sub)
  where parent_id is null and visibility = 'private';

insert into folders (id, parent_id, name, visibility, owner_sub)
values ('00000000-0000-4000-8000-000000000001', null, 'Public', 'public', 'archive:system');

create table assets (
  id uuid primary key default gen_random_uuid(),
  folder_id uuid not null references folders (id) on delete restrict,
  blob_id text not null unique check (blob_id ~ '^[0-9a-f]{32}$'),
  name text not null check (char_length(name) between 1 and 255),
  kind text not null check (kind in ('image', 'video', 'audio', 'pdf')),
  mime text not null check (mime in (
    'application/pdf',
    'image/jpeg', 'image/png', 'image/heic', 'image/heif', 'image/webp',
    'video/mp4', 'video/quicktime',
    'audio/mpeg', 'audio/mp4', 'audio/aac'
  )),
  size bigint not null check (size >= 0),
  -- AssetOrder compares upload times in milliseconds, so the column keeps exactly that.
  uploaded_at timestamptz(3) not null default now(),
  uploader_sub text not null,
  uploader_email text not null,
  captured_year smallint check (captured_year between 1000 and 9999),
  captured_month smallint check (captured_month between 1 and 12),
  captured_day smallint check (captured_day between 1 and 31),
  captured_on_source text check (captured_on_source in ('file', 'user')),
  derivative text not null default 'pending'
    check (derivative in ('not-needed', 'pending', 'ready', 'failed', 'no-transcoder')),
  constraint assets_captured_month_needs_year check (captured_month is null or captured_year is not null),
  constraint assets_captured_day_needs_month check (captured_day is null or captured_month is not null),
  constraint assets_captured_source_with_date check ((captured_year is null) = (captured_on_source is null))
);

-- The listing order of archive.api.assets.Listing: AssetOrder without its name and id ties.
create index assets_folder_order on assets (
  folder_id,
  (captured_year is not null) desc,
  (coalesce(captured_year, 0)) desc,
  (captured_month is not null) desc,
  (coalesce(captured_month, 0)) desc,
  (captured_day is not null) desc,
  (coalesce(captured_day, 0)) desc,
  uploaded_at desc
);

create table people (
  id uuid primary key default gen_random_uuid(),
  name text not null check (char_length(name) between 1 and 80),
  -- PersonNames.key (api contract) and personKey (web): two names with the same key are one person.
  name_key text not null unique,
  created_at timestamptz not null default now()
);

create table asset_people (
  asset_id uuid not null references assets (id) on delete cascade,
  person_id uuid not null references people (id) on delete restrict,
  primary key (asset_id, person_id)
);

create index asset_people_person on asset_people (person_id);

-- An upload the api has granted but not yet completed.
create table uploads (
  id uuid primary key default gen_random_uuid(),
  folder_id uuid not null references folders (id) on delete cascade,
  uploader_sub text not null,
  uploader_email text not null,
  name text not null check (char_length(name) between 1 and 255),
  declared_size bigint not null check (declared_size > 0),
  declared_mime text not null check (declared_mime in (
    'application/pdf',
    'image/jpeg', 'image/png', 'image/heic', 'image/heif', 'image/webp',
    'video/mp4', 'video/quicktime',
    'audio/mpeg', 'audio/mp4', 'audio/aac'
  )),
  status text not null default 'pending' check (status in ('pending', 'completed', 'cancelled')),
  asset_id uuid unique references assets (id) on delete set null,
  created_at timestamptz not null default now(),
  expires_at timestamptz not null,
  completed_at timestamptz,
  -- Set when the api first asks the store to complete the upload. From then on the store may hold a blob for
  -- it that no asset records, if the answer was lost.
  complete_requested_at timestamptz,
  constraint uploads_completed_at_with_status check ((status = 'completed') = (completed_at is not null))
);

create index uploads_pending_expiry on uploads (expires_at) where status = 'pending';
create index uploads_uploader on uploads (uploader_sub);

-- Work the api owes the store, done whenever it reaches the store (archive.api.catchup.CatchUp).

-- Blobs whose asset is gone but the store hasn't confirmed the delete (it may have been off).
create table blob_deletions (
  blob_id text primary key check (blob_id ~ '^[0-9a-f]{32}$'),
  requested_at timestamptz not null default now(),
  attempts integer not null default 0 check (attempts >= 0),
  last_error text,
  last_attempt_at timestamptz
);

-- Least recently tried first, so rows the store keeps refusing don't hold up the rest.
create index blob_deletions_next on blob_deletions (last_attempt_at nulls first, requested_at, blob_id);

-- Uploads dropped (cancelled, expired or in a deleted folder) after their complete was asked for. No foreign
-- key: the upload row may be gone. The api asks the store's complete again and deletes the blob it names.
create table upload_reclaims (
  upload_id uuid primary key,
  requested_at timestamptz not null default now(),
  last_attempt_at timestamptz,
  attempts integer not null default 0 check (attempts >= 0),
  last_error text
);
create index upload_reclaims_next on upload_reclaims (last_attempt_at nulls first, requested_at, upload_id);
