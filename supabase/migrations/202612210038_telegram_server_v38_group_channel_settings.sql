-- v38: group/channel settings end-to-end (theme/background, colors/icons,
-- emoji status, slow mode, permissions, join requests, history visibility,
-- signatures, reactions, topics/forum, linked discussion, invite links,
-- username/public-private, description, location, admin rights/restrictions).
-- Telegram Supabase project iupoiaczrjmuuiqawziy ONLY. Additive; no data
-- deletion. Apply BEFORE the matching client build: the client calls the
-- flash_* RPCs below and reads the new columns/tables.
--
-- Root causes this fixes:
--  * chats_update RLS allowed only the chat owner / platform admin, so a
--    group/channel admin's every settings write matched ZERO rows.
--    PostgREST answers 200 + [] for that, and the client reported success,
--    so the original screen showed the setting, then it reverted.
--  * chat_members self-update could rewrite own admin/banned rights and
--    custom title (role alone was guarded, silently).
--  * slow mode / default permissions / banned rights / available
--    reactions were stored but never enforced on send/react.
--  * invite links were one permanent token on chats (no expiry, limit,
--    revoke, title, request-needed, importers, join-request queue) and
--    forum topics had no table at all.

alter table public.chats
  add column if not exists signature_profiles boolean not null default false,
  add column if not exists available_reactions jsonb,
  add column if not exists reactions_limit integer not null default 0,
  add column if not exists paid_reactions_enabled boolean not null default false,
  add column if not exists location jsonb,
  add column if not exists antispam boolean not null default false,
  add column if not exists participants_hidden boolean not null default false,
  add column if not exists translations_disabled boolean not null default false,
  add column if not exists view_forum_as_messages boolean not null default false,
  add column if not exists forum_tabs boolean not null default false,
  add column if not exists forum_sidebar boolean not null default false,
  add column if not exists boosts_unrestrict integer not null default 0;

-- ---------- invite links / join requests / forum topics ----------
create table if not exists public.chat_invites (
  id uuid primary key default gen_random_uuid(),
  chat_id uuid not null references public.chats(id) on delete cascade,
  token text not null unique,
  title text not null default '',
  created_by uuid not null,
  expire_at timestamptz,
  usage_limit integer not null default 0,
  used_count integer not null default 0,
  request_needed boolean not null default false,
  revoked boolean not null default false,
  is_primary boolean not null default false,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists chat_invites_chat_idx
  on public.chat_invites(chat_id, revoked, created_at desc);

create table if not exists public.chat_join_requests (
  chat_id uuid not null references public.chats(id) on delete cascade,
  user_id uuid not null,
  invite_id uuid references public.chat_invites(id) on delete set null,
  status text not null default 'pending'
    check (status in ('pending','approved','declined')),
  created_at timestamptz not null default now(),
  decided_by uuid,
  decided_at timestamptz,
  primary key (chat_id, user_id)
);

create table if not exists public.forum_topics (
  id uuid primary key default gen_random_uuid(),
  chat_id uuid not null references public.chats(id) on delete cascade,
  title text not null,
  icon_color integer not null default 0,
  icon_emoji_id text,
  closed boolean not null default false,
  hidden boolean not null default false,
  pinned boolean not null default false,
  is_general boolean not null default false,
  created_by uuid not null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create index if not exists forum_topics_chat_idx
  on public.forum_topics(chat_id, pinned desc, created_at asc);

alter table public.chat_invites enable row level security;
alter table public.chat_join_requests enable row level security;
alter table public.forum_topics enable row level security;

-- Reads: invite management is admin-only (tokens are secrets); a join
-- request is visible to its owner and chat admins; topics to members
-- (and public-chat viewers, like the chat itself).
drop policy if exists chat_invites_read on public.chat_invites;
create policy chat_invites_read on public.chat_invites for select
  using (public.is_chat_admin(chat_id) or public.is_owner_or_admin());
drop policy if exists chat_join_requests_read on public.chat_join_requests;
create policy chat_join_requests_read on public.chat_join_requests for select
  using (user_id = auth.uid() or public.is_chat_admin(chat_id)
         or public.is_owner_or_admin());
drop policy if exists forum_topics_read on public.forum_topics;
create policy forum_topics_read on public.forum_topics for select
  using (public.is_chat_member(chat_id) or public.is_owner_or_admin()
         or exists (select 1 from public.chats c
                    where c.id = chat_id and c.is_public));
-- Writes go through the SECURITY DEFINER RPCs below only.
revoke insert, update, delete on public.chat_invites from anon, authenticated;
revoke insert, update, delete on public.chat_join_requests from anon, authenticated;
revoke insert, update, delete on public.forum_topics from anon, authenticated;

-- Backfill the legacy permanent token as the primary invite (idempotent).
insert into public.chat_invites(chat_id, token, created_by, is_primary)
select c.id, c.invite_link_token, c.owner_id, true
from public.chats c
where c.invite_link_token is not null and c.invite_link_token <> ''
  and c.owner_id is not null
on conflict (token) do nothing;

-- Realtime for the new tables (chats/chat_members already published).
do $$
declare t text;
begin
  foreach t in array array['chat_invites','chat_join_requests','forum_topics'] loop
    if not exists (select 1 from pg_publication_tables
                   where pubname = 'supabase_realtime'
                     and schemaname = 'public' and tablename = t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
  end loop;
end $$;

-- ---------- rights helpers ----------
-- Effective admin right of the caller in a chat. Owner and platform
-- owner/admin hold every right; a chat admin holds exactly the rights
-- stored on their member row (empty jsonb = the historical full set, so
-- admins promoted before granular rights existed keep working).
create or replace function public.flash_admin_right(p_chat uuid, p_right text)
returns boolean language sql stable security definer set search_path = public as $$
  select public.is_owner_or_admin()
      or exists (select 1 from public.chats c
                 where c.id = p_chat and c.owner_id = auth.uid())
      or exists (select 1 from public.chat_members m
                 where m.chat_id = p_chat and m.user_id = auth.uid()
                   and m.role in ('owner','admin')
                   and (m.admin_rights is null
                        or m.admin_rights = '{}'::jsonb
                        or coalesce((m.admin_rights ->> p_right)::boolean, false)));
$$;

create or replace function public.flash_chat_role(p_chat uuid)
returns text language sql stable security definer set search_path = public as $$
  select case
    when public.is_owner_or_admin() then 'owner'
    when exists (select 1 from public.chats c
                 where c.id = p_chat and c.owner_id = auth.uid()) then 'owner'
    else (select m.role from public.chat_members m
          where m.chat_id = p_chat and m.user_id = auth.uid())
  end;
$$;

-- ---------- one guarded settings write ----------
-- p_patch is a whitelist patch over chats columns. Every key is checked
-- against the caller's rights; an unknown key or a missing right raises
-- (never a silent zero-row "success"). Returns the updated chat row.
create or replace function public.flash_chat_settings(p_chat uuid, p_patch jsonb)
returns public.chats language plpgsql security definer set search_path = public as $$
declare
  v_chat public.chats; v_role text; v_key text;
  v_change_info boolean; v_owner boolean;
  v_allowed text[] := array[
    'title','description','avatar_url','username','is_public','ttl_period',
    'slow_mode_seconds','join_to_send','join_request','history_hidden',
    'signatures','signature_profiles','noforwards','permissions',
    'linked_discussion_chat_id','comments_enabled','reactions_enabled',
    'available_reactions','reactions_limit','paid_reactions_enabled',
    'location','antispam','participants_hidden','translations_disabled',
    'view_forum_as_messages','forum_tabs','forum_sidebar','boosts_unrestrict',
    'color_index','profile_color_index','background_emoji_id',
    'profile_background_emoji_id','emoji_status_document_id',
    'emoji_status_until','collectible_style','chat_theme_emoticon',
    'wallpaper','type'];
begin
  if auth.uid() is null then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select * into v_chat from public.chats where id = p_chat for update;
  if not found then raise exception 'CHAT_ID_INVALID'; end if;
  v_role := public.flash_chat_role(p_chat);
  v_owner := v_role = 'owner';
  v_change_info := public.flash_admin_right(p_chat, 'change_info');
  if p_patch is null or p_patch = '{}'::jsonb then
    raise exception 'CHAT_ID_INVALID';
  end if;
  for v_key in select jsonb_object_keys(p_patch) loop
    if not (v_key = any(v_allowed)) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    -- Username / public-private / linked discussion / forum conversion /
    -- boosts are owner-level in the original app.
    if v_key in ('username','is_public','linked_discussion_chat_id',
                 'type','boosts_unrestrict') and not v_owner then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    if not v_change_info then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  end loop;
  if p_patch ? 'username' and nullif(p_patch ->> 'username','') is not null then
    if (p_patch ->> 'username') !~ '^[a-z][a-z0-9_]{4,31}$' then
      raise exception 'USERNAME_INVALID';
    end if;
    if exists (select 1 from public.profiles
               where lower(username) = lower(p_patch ->> 'username'))
       or exists (select 1 from public.chats
                  where lower(username) = lower(p_patch ->> 'username')
                    and id <> p_chat) then
      raise exception 'USERNAME_OCCUPIED';
    end if;
  end if;
  if p_patch ? 'linked_discussion_chat_id'
     and nullif(p_patch ->> 'linked_discussion_chat_id','') is not null then
    if not exists (select 1 from public.chats
                   where id = (p_patch ->> 'linked_discussion_chat_id')::uuid
                     and type in ('megagroup','forum','group')) then
      raise exception 'LINK_NOT_MODIFIED';
    end if;
    if not public.flash_admin_right(
        (p_patch ->> 'linked_discussion_chat_id')::uuid, 'change_info') then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  end if;
  if p_patch ? 'type' then
    -- Forum toggle only: megagroup <-> forum, never a type escape.
    if not ((v_chat.type = 'megagroup' and p_patch ->> 'type' = 'forum')
         or (v_chat.type = 'forum' and p_patch ->> 'type' = 'megagroup')) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  end if;
  if p_patch ? 'slow_mode_seconds'
     and (p_patch ->> 'slow_mode_seconds')::int not in
         (0,10,30,60,300,900,3600,21600,43200,86400) then
    raise exception 'SLOWMODE_WAIT_0';
  end if;
  -- permissions patch merges, so sticker/emoji pack keys stored in the
  -- same jsonb survive a default-banned-rights edit and vice versa.
  if p_patch ? 'permissions' then
    p_patch := jsonb_set(p_patch, '{permissions}',
      coalesce(v_chat.permissions, '{}'::jsonb) || (p_patch -> 'permissions'));
  end if;
  -- A public username means public; clearing it means private.
  if p_patch ? 'username' and not (p_patch ? 'is_public') then
    p_patch := p_patch || jsonb_build_object('is_public',
      nullif(p_patch ->> 'username','') is not null);
  end if;
  update public.chats c set
    title = case when p_patch ? 'title' then p_patch ->> 'title' else c.title end,
    description = case when p_patch ? 'description' then p_patch ->> 'description' else c.description end,
    avatar_url = case when p_patch ? 'avatar_url' then nullif(p_patch ->> 'avatar_url','') else c.avatar_url end,
    username = case when p_patch ? 'username' then nullif(lower(p_patch ->> 'username'),'') else c.username end,
    is_public = case when p_patch ? 'is_public' then (p_patch ->> 'is_public')::boolean else c.is_public end,
    ttl_period = case when p_patch ? 'ttl_period' then (p_patch ->> 'ttl_period')::int else c.ttl_period end,
    slow_mode_seconds = case when p_patch ? 'slow_mode_seconds' then (p_patch ->> 'slow_mode_seconds')::int else c.slow_mode_seconds end,
    join_to_send = case when p_patch ? 'join_to_send' then (p_patch ->> 'join_to_send')::boolean else c.join_to_send end,
    join_request = case when p_patch ? 'join_request' then (p_patch ->> 'join_request')::boolean else c.join_request end,
    history_hidden = case when p_patch ? 'history_hidden' then (p_patch ->> 'history_hidden')::boolean else c.history_hidden end,
    signatures = case when p_patch ? 'signatures' then (p_patch ->> 'signatures')::boolean else c.signatures end,
    signature_profiles = case when p_patch ? 'signature_profiles' then (p_patch ->> 'signature_profiles')::boolean else c.signature_profiles end,
    noforwards = case when p_patch ? 'noforwards' then (p_patch ->> 'noforwards')::boolean else c.noforwards end,
    permissions = case when p_patch ? 'permissions' then p_patch -> 'permissions' else c.permissions end,
    linked_discussion_chat_id = case when p_patch ? 'linked_discussion_chat_id'
      then nullif(p_patch ->> 'linked_discussion_chat_id','')::uuid
      else c.linked_discussion_chat_id end,
    comments_enabled = case when p_patch ? 'comments_enabled' then (p_patch ->> 'comments_enabled')::boolean else c.comments_enabled end,
    reactions_enabled = case when p_patch ? 'reactions_enabled' then (p_patch ->> 'reactions_enabled')::boolean else c.reactions_enabled end,
    available_reactions = case when p_patch ? 'available_reactions' then p_patch -> 'available_reactions' else c.available_reactions end,
    reactions_limit = case when p_patch ? 'reactions_limit' then (p_patch ->> 'reactions_limit')::int else c.reactions_limit end,
    paid_reactions_enabled = case when p_patch ? 'paid_reactions_enabled' then (p_patch ->> 'paid_reactions_enabled')::boolean else c.paid_reactions_enabled end,
    location = case when p_patch ? 'location' then p_patch -> 'location' else c.location end,
    antispam = case when p_patch ? 'antispam' then (p_patch ->> 'antispam')::boolean else c.antispam end,
    participants_hidden = case when p_patch ? 'participants_hidden' then (p_patch ->> 'participants_hidden')::boolean else c.participants_hidden end,
    translations_disabled = case when p_patch ? 'translations_disabled' then (p_patch ->> 'translations_disabled')::boolean else c.translations_disabled end,
    view_forum_as_messages = case when p_patch ? 'view_forum_as_messages' then (p_patch ->> 'view_forum_as_messages')::boolean else c.view_forum_as_messages end,
    forum_tabs = case when p_patch ? 'forum_tabs' then (p_patch ->> 'forum_tabs')::boolean else c.forum_tabs end,
    forum_sidebar = case when p_patch ? 'forum_sidebar' then (p_patch ->> 'forum_sidebar')::boolean else c.forum_sidebar end,
    boosts_unrestrict = case when p_patch ? 'boosts_unrestrict' then (p_patch ->> 'boosts_unrestrict')::int else c.boosts_unrestrict end,
    color_index = case when p_patch ? 'color_index' then nullif(p_patch ->> 'color_index','')::int else c.color_index end,
    profile_color_index = case when p_patch ? 'profile_color_index' then nullif(p_patch ->> 'profile_color_index','')::int else c.profile_color_index end,
    background_emoji_id = case when p_patch ? 'background_emoji_id' then nullif(p_patch ->> 'background_emoji_id','') else c.background_emoji_id end,
    profile_background_emoji_id = case when p_patch ? 'profile_background_emoji_id' then nullif(p_patch ->> 'profile_background_emoji_id','') else c.profile_background_emoji_id end,
    emoji_status_document_id = case when p_patch ? 'emoji_status_document_id' then nullif(p_patch ->> 'emoji_status_document_id','') else c.emoji_status_document_id end,
    emoji_status_until = case when p_patch ? 'emoji_status_until' then nullif(p_patch ->> 'emoji_status_until','')::bigint else c.emoji_status_until end,
    collectible_style = case when p_patch ? 'collectible_style' then p_patch -> 'collectible_style' else c.collectible_style end,
    chat_theme_emoticon = case when p_patch ? 'chat_theme_emoticon' then nullif(p_patch ->> 'chat_theme_emoticon','') else c.chat_theme_emoticon end,
    wallpaper = case when p_patch ? 'wallpaper' then p_patch -> 'wallpaper' else c.wallpaper end,
    type = case when p_patch ? 'type' then p_patch ->> 'type' else c.type end,
    updated_at = now()
  where c.id = p_chat
  returning c.* into v_chat;
  -- Forum on: guarantee the original General topic exists.
  if v_chat.type = 'forum' and not exists (
      select 1 from public.forum_topics
      where chat_id = p_chat and is_general) then
    insert into public.forum_topics(chat_id, title, is_general, created_by)
    values (p_chat, 'General', true, auth.uid());
  end if;
  return v_chat;
end $$;

-- Direct table writes stay possible for the owner (legacy paths), chat
-- admins join them, and the guard trigger below strips sensitive fields
-- from anyone who is not platform owner/admin.
drop policy if exists chats_update on public.chats;
create policy chats_update on public.chats for update
  using (owner_id = auth.uid() or public.is_chat_admin(id)
         or public.is_owner_or_admin())
  with check (owner_id = auth.uid() or public.is_chat_admin(id)
              or public.is_owner_or_admin());

create or replace function public.guard_chat_privileges()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if not public.is_owner_or_admin() then
    new.is_verified := old.is_verified;
    new.is_scam := old.is_scam;
    new.is_fake := old.is_fake;
    new.is_closed := old.is_closed;
    -- Ownership moves only through flash_transfer_ownership (which sets
    -- the transaction-local flag after checking the caller is owner).
    if coalesce(current_setting('flash.transfer_owner', true), '') <> '1' then
      new.owner_id := old.owner_id;
    end if;
  end if;
  new.updated_at := now();
  return new;
end $$;

-- ---------- admin rights / restrictions / rank ----------
create or replace function public.flash_member_settings(
    p_chat uuid, p_user uuid, p_role text default null,
    p_admin_rights jsonb default null, p_banned_rights jsonb default null,
    p_rank text default null)
returns public.chat_members language plpgsql security definer
set search_path = public as $$
declare v_target public.chat_members; v_me text; v_row public.chat_members;
begin
  if auth.uid() is null then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select * into v_target from public.chat_members
   where chat_id = p_chat and user_id = p_user for update;
  if not found then raise exception 'USER_NOT_PARTICIPANT'; end if;
  v_me := public.flash_chat_role(p_chat);
  if v_target.role = 'owner' and v_me <> 'owner' then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if p_role is not null or p_admin_rights is not null then
    if not public.flash_admin_right(p_chat, 'add_admins') then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    if p_role is not null and p_role not in ('admin','member','subscriber') then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    -- A non-owner admin cannot grant a right they do not hold.
    if v_me <> 'owner' and p_admin_rights is not null and exists (
        select 1 from jsonb_each(p_admin_rights) kv
        where kv.value = 'true'::jsonb
          and not public.flash_admin_right(p_chat, kv.key)) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  end if;
  if p_banned_rights is not null
     and not public.flash_admin_right(p_chat, 'ban_users') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if p_rank is not null and p_user <> auth.uid()
     and not public.flash_admin_right(p_chat, 'add_admins') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.chat_members m set
    role = case
      when v_target.role = 'owner' then 'owner'
      when p_banned_rights is not null
           and coalesce((p_banned_rights ->> 'view_messages')::boolean, false)
        then 'banned'
      when p_role is not null then p_role
      when v_target.role = 'banned' and p_banned_rights is not null
        then case when exists (select 1 from public.chats c
                               where c.id = p_chat and c.type = 'channel')
                  then 'subscriber' else 'member' end
      else m.role end,
    admin_rights = coalesce(p_admin_rights, m.admin_rights),
    banned_rights = coalesce(p_banned_rights, m.banned_rights),
    custom_title = coalesce(p_rank, m.custom_title)
  where m.chat_id = p_chat and m.user_id = p_user
  returning m.* into v_row;
  return v_row;
end $$;

-- Self-service member updates (pin/mute/draft/folder/notify) stay, but
-- role/rights/title can no longer be self-granted; an admin editing
-- someone else is held to the same rights as the RPC above.
create or replace function public.guard_member_role()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if (new.role is distinct from old.role
      or new.admin_rights is distinct from old.admin_rights
      or new.banned_rights is distinct from old.banned_rights
      or (new.custom_title is distinct from old.custom_title
          and old.user_id <> auth.uid()))
     and not public.is_chat_admin(old.chat_id)
     and not public.is_owner_or_admin() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if old.role = 'owner' and new.role <> 'owner'
     and coalesce(current_setting('flash.transfer_owner', true), '') <> '1' then
    new.role := 'owner';
  end if;
  return new;
end $$;

-- Ownership transfer (channels.editCreator): owner only, target must
-- already be a member; old owner stays as admin with full rights.
create or replace function public.flash_transfer_ownership(
    p_chat uuid, p_user uuid)
returns public.chats language plpgsql security definer
set search_path = public as $$
declare v_chat public.chats;
begin
  if public.flash_chat_role(p_chat) <> 'owner' then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if not exists (select 1 from public.chat_members
                 where chat_id = p_chat and user_id = p_user) then
    raise exception 'USER_NOT_PARTICIPANT';
  end if;
  perform set_config('flash.transfer_owner', '1', true);
  update public.chat_members set role = 'admin',
    admin_rights = '{"change_info":true,"post_messages":true,
      "edit_messages":true,"delete_messages":true,"ban_users":true,
      "invite_users":true,"pin_messages":true,"add_admins":true,
      "manage_call":true,"other":true,"manage_topics":true}'::jsonb
   where chat_id = p_chat and role = 'owner' and user_id <> p_user;
  update public.chat_members set role = 'owner'
   where chat_id = p_chat and user_id = p_user;
  update public.chats set owner_id = p_user where id = p_chat
   returning * into v_chat;
  return v_chat;
end $$;

-- ---------- invite links ----------
create or replace function public.flash_invite_create(
    p_chat uuid, p_title text default '', p_expire_at timestamptz default null,
    p_usage_limit int default 0, p_request_needed boolean default false,
    p_primary boolean default false)
returns public.chat_invites language plpgsql security definer
set search_path = public as $$
declare v_row public.chat_invites;
begin
  if not public.flash_admin_right(p_chat, 'invite_users') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if p_primary then
    select * into v_row from public.chat_invites
     where chat_id = p_chat and is_primary and not revoked
     order by created_at asc limit 1;
    if found then return v_row; end if;
  end if;
  insert into public.chat_invites(chat_id, token, title, created_by,
      expire_at, usage_limit, request_needed, is_primary)
  values (p_chat, replace(gen_random_uuid()::text, '-', ''),
          coalesce(p_title, ''), auth.uid(), p_expire_at,
          greatest(coalesce(p_usage_limit, 0), 0),
          coalesce(p_request_needed, false), coalesce(p_primary, false))
  returning * into v_row;
  if v_row.is_primary then
    update public.chats set invite_link_token = v_row.token where id = p_chat;
  end if;
  return v_row;
end $$;

create or replace function public.flash_invite_edit(
    p_chat uuid, p_token text, p_title text default null,
    p_expire_at timestamptz default null, p_usage_limit int default null,
    p_request_needed boolean default null, p_revoked boolean default null)
returns public.chat_invites language plpgsql security definer
set search_path = public as $$
declare v_row public.chat_invites;
begin
  if not public.flash_admin_right(p_chat, 'invite_users') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.chat_invites set
    title = coalesce(p_title, title),
    expire_at = case when p_expire_at is null then expire_at
                     when p_expire_at = 'epoch'::timestamptz then null
                     else p_expire_at end,
    usage_limit = coalesce(p_usage_limit, usage_limit),
    request_needed = coalesce(p_request_needed, request_needed),
    revoked = coalesce(p_revoked, revoked),
    updated_at = now()
  where chat_id = p_chat and token = p_token
  returning * into v_row;
  if not found then raise exception 'INVITE_HASH_INVALID'; end if;
  return v_row;
end $$;

-- Join (or request to join) through an invite token. Returns
-- {chat_id, status: joined|requested|already_member}.
create or replace function public.flash_invite_join(p_token text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_inv public.chat_invites; v_chat public.chats; v_role text;
begin
  if auth.uid() is null then raise exception 'INVITE_HASH_INVALID'; end if;
  select * into v_inv from public.chat_invites
   where token = p_token and not revoked for update;
  if not found then
    -- Legacy permanent token that predates the backfill.
    select * into v_chat from public.chats where invite_link_token = p_token;
    if not found then raise exception 'INVITE_HASH_INVALID'; end if;
    insert into public.chat_invites(chat_id, token, created_by, is_primary)
    values (v_chat.id, p_token, v_chat.owner_id, true)
    returning * into v_inv;
  end if;
  if v_inv.expire_at is not null and v_inv.expire_at <= now() then
    raise exception 'INVITE_HASH_EXPIRED';
  end if;
  if v_inv.usage_limit > 0 and v_inv.used_count >= v_inv.usage_limit then
    raise exception 'INVITE_HASH_EXPIRED';
  end if;
  select * into v_chat from public.chats where id = v_inv.chat_id;
  if exists (select 1 from public.chat_members
             where chat_id = v_chat.id and user_id = auth.uid()
               and role <> 'banned') then
    return jsonb_build_object('chat_id', v_chat.id, 'status', 'already_member');
  end if;
  if exists (select 1 from public.chat_members
             where chat_id = v_chat.id and user_id = auth.uid()
               and role = 'banned') then
    raise exception 'USER_BANNED_IN_CHANNEL';
  end if;
  if v_inv.request_needed or v_chat.join_request then
    insert into public.chat_join_requests(chat_id, user_id, invite_id)
    values (v_chat.id, auth.uid(), v_inv.id)
    on conflict (chat_id, user_id) do update
      set status = 'pending', invite_id = excluded.invite_id,
          created_at = now(), decided_by = null, decided_at = null;
    return jsonb_build_object('chat_id', v_chat.id, 'status', 'requested');
  end if;
  v_role := case when v_chat.type = 'channel' then 'subscriber' else 'member' end;
  insert into public.chat_members(chat_id, user_id, role)
  values (v_chat.id, auth.uid(), v_role)
  on conflict (chat_id, user_id) do nothing;
  update public.chat_invites set used_count = used_count + 1, updated_at = now()
   where id = v_inv.id;
  return jsonb_build_object('chat_id', v_chat.id, 'status', 'joined');
end $$;

create or replace function public.flash_join_request_decide(
    p_chat uuid, p_user uuid, p_approved boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_req public.chat_join_requests; v_chat public.chats;
begin
  if not public.flash_admin_right(p_chat, 'invite_users') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.chat_join_requests set
    status = case when p_approved then 'approved' else 'declined' end,
    decided_by = auth.uid(), decided_at = now()
  where chat_id = p_chat
    and (p_user is null or user_id = p_user)
    and status = 'pending'
  returning * into v_req;
  if p_approved then
    select * into v_chat from public.chats where id = p_chat;
    insert into public.chat_members(chat_id, user_id, role)
    select p_chat, r.user_id,
           case when v_chat.type = 'channel' then 'subscriber' else 'member' end
    from public.chat_join_requests r
    where r.chat_id = p_chat and r.status = 'approved'
      and r.decided_by = auth.uid()
      and (p_user is null or r.user_id = p_user)
    on conflict (chat_id, user_id) do nothing;
  end if;
  return jsonb_build_object('chat_id', p_chat, 'approved', p_approved);
end $$;

-- Invite preview for a non-member (checkChatInvite): identity only.
create or replace function public.flash_invite_preview(p_token text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_chat public.chats; v_count int;
begin
  select c.* into v_chat from public.chats c
   join public.chat_invites i on i.chat_id = c.id
   where i.token = p_token and not i.revoked
     and (i.expire_at is null or i.expire_at > now());
  if not found then
    select * into v_chat from public.chats where invite_link_token = p_token;
    if not found then raise exception 'INVITE_HASH_INVALID'; end if;
  end if;
  select count(*) into v_count from public.chat_members
   where chat_id = v_chat.id and role <> 'banned';
  return jsonb_build_object('id', v_chat.id, 'type', v_chat.type,
    'title', v_chat.title, 'description', v_chat.description,
    'avatar_url', v_chat.avatar_url, 'participants_count', v_count,
    'join_request', v_chat.join_request);
end $$;

-- ---------- forum topics ----------
create or replace function public.flash_topic_upsert(
    p_chat uuid, p_topic uuid default null, p_title text default null,
    p_icon_color int default null, p_icon_emoji_id text default null,
    p_closed boolean default null, p_hidden boolean default null,
    p_pinned boolean default null)
returns public.forum_topics language plpgsql security definer
set search_path = public as $$
declare v_row public.forum_topics; v_manage boolean;
begin
  if not public.is_chat_member(p_chat) and not public.is_owner_or_admin() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if not exists (select 1 from public.chats
                 where id = p_chat and type = 'forum') then
    raise exception 'CHANNEL_INVALID';
  end if;
  -- Creating a topic follows the group's manage_topics permission;
  -- editing/closing/pinning needs the admin right (original rules).
  v_manage := public.flash_admin_right(p_chat, 'manage_topics')
    or not coalesce((select (permissions ->> 'manage_topics')::boolean
                     from public.chats where id = p_chat), false);
  if p_topic is null then
    if not v_manage then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
    insert into public.forum_topics(chat_id, title, icon_color,
        icon_emoji_id, created_by)
    values (p_chat, coalesce(nullif(p_title, ''), 'Topic'),
            coalesce(p_icon_color, 0), nullif(p_icon_emoji_id, ''), auth.uid())
    returning * into v_row;
    return v_row;
  end if;
  select * into v_row from public.forum_topics
   where id = p_topic and chat_id = p_chat for update;
  if not found then raise exception 'TOPIC_DELETED'; end if;
  if not public.flash_admin_right(p_chat, 'manage_topics')
     and v_row.created_by <> auth.uid() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if (p_pinned is not null or p_hidden is not null)
     and not public.flash_admin_right(p_chat, 'manage_topics') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.forum_topics set
    title = case when v_row.is_general then title
                 else coalesce(nullif(p_title, ''), title) end,
    icon_color = coalesce(p_icon_color, icon_color),
    icon_emoji_id = case when p_icon_emoji_id is null then icon_emoji_id
                         else nullif(p_icon_emoji_id, '') end,
    closed = coalesce(p_closed, closed),
    hidden = coalesce(p_hidden, hidden),
    pinned = coalesce(p_pinned, pinned),
    updated_at = now()
  where id = p_topic
  returning * into v_row;
  return v_row;
end $$;

-- ---------- enforcement: permissions / slow mode / banned ----------
create or replace function public.flash_guard_message_settings()
returns trigger language plpgsql security definer set search_path = public as $$
declare
  v_chat public.chats; v_member public.chat_members;
  v_perm jsonb; v_banned jsonb; v_last timestamptz; v_wait int;
begin
  select * into v_chat from public.chats where id = new.chat_id;
  if not found or v_chat.type = 'direct' then return new; end if;
  select * into v_member from public.chat_members
   where chat_id = new.chat_id and user_id = new.sender_id;
  if not found then return new; end if; -- membership checked elsewhere
  if v_member.role in ('owner','admin') then return new; end if;
  if v_member.role = 'banned' then raise exception 'USER_BANNED_IN_CHANNEL'; end if;
  v_banned := coalesce(v_member.banned_rights, '{}'::jsonb);
  v_perm := coalesce(v_chat.permissions, '{}'::jsonb);
  if coalesce((v_banned ->> 'view_messages')::boolean, false)
     or coalesce((v_banned ->> 'send_messages')::boolean, false)
     or coalesce((v_perm ->> 'send_messages')::boolean, false) then
    raise exception 'CHAT_WRITE_FORBIDDEN';
  end if;
  if new.kind in ('photo','video','document','audio','voice','sticker','gif')
     and (coalesce((v_banned ->> 'send_media')::boolean, false)
          or coalesce((v_perm ->> 'send_media')::boolean, false)) then
    raise exception 'CHAT_SEND_MEDIA_FORBIDDEN';
  end if;
  if new.kind = 'sticker'
     and (coalesce((v_banned ->> 'send_stickers')::boolean, false)
          or coalesce((v_perm ->> 'send_stickers')::boolean, false)) then
    raise exception 'CHAT_SEND_STICKERS_FORBIDDEN';
  end if;
  if new.kind = 'poll'
     and (coalesce((v_banned ->> 'send_polls')::boolean, false)
          or coalesce((v_perm ->> 'send_polls')::boolean, false)) then
    raise exception 'CHAT_SEND_POLLS_FORBIDDEN';
  end if;
  if v_chat.slow_mode_seconds > 0 then
    select max(created_at) into v_last from public.messages
     where chat_id = new.chat_id and sender_id = new.sender_id
       and deleted_at is null;
    if v_last is not null then
      v_wait := v_chat.slow_mode_seconds
        - floor(extract(epoch from (now() - v_last)))::int;
      if v_wait > 0 then
        raise exception 'SLOWMODE_WAIT_%', v_wait;
      end if;
    end if;
  end if;
  return new;
end $$;

drop trigger if exists flash_guard_message_settings on public.messages;
create trigger flash_guard_message_settings
  before insert on public.messages
  for each row execute function public.flash_guard_message_settings();

-- Available reactions + per-chat limit, enforced where reactions land.
create or replace function public.set_reaction(p_chat uuid, p_message uuid, p_emoji text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_limit int; v_count int; v_avail jsonb; v_chat_limit int;
begin
  if auth.uid() is null or not public.is_chat_member(p_chat) then
    raise exception 'not_a_member';
  end if;
  if p_emoji is null or p_emoji='' then
    delete from public.message_reactions
     where message_id=p_message and user_id=auth.uid();
    return jsonb_build_object('cleared',true);
  end if;
  select available_reactions, reactions_limit
    into v_avail, v_chat_limit from public.chats where id = p_chat;
  if v_avail is not null and v_avail ->> 'mode' = 'none' then
    raise exception 'REACTION_INVALID';
  end if;
  if v_avail is not null and v_avail ->> 'mode' = 'some'
     and not (v_avail -> 'reactions' @> jsonb_build_array(p_emoji)) then
    raise exception 'REACTION_INVALID';
  end if;
  v_limit := case when public.is_premium_active(auth.uid()) then 3 else 1 end;
  if coalesce(v_chat_limit, 0) > 0 then
    v_limit := least(v_limit, v_chat_limit);
  end if;
  select count(*) into v_count from public.message_reactions
   where message_id=p_message and user_id=auth.uid() and emoji<>p_emoji;
  if v_count>=v_limit then
    if v_limit=1 then
      delete from public.message_reactions
       where message_id=p_message and user_id=auth.uid();
    else raise exception 'reaction_limit'; end if;
  end if;
  insert into public.message_reactions(chat_id,message_id,user_id,emoji)
  values(p_chat,p_message,auth.uid(),p_emoji) on conflict do nothing;
  select count(*) into v_count from public.message_reactions
   where message_id=p_message and user_id=auth.uid();
  return jsonb_build_object('count',v_count,'limit',v_limit);
end $$;

-- Dialogs carry the viewer's own role/rights so the original edit
-- screens gate on the real stored rights, not all-or-nothing.
create or replace function public.get_dialogs_full()
returns jsonb language sql stable security definer set search_path = public as $$
  select coalesce(
           jsonb_agg(d order by (d->>'is_pinned')::boolean desc,
                                d->>'last_message_at' desc nulls last),
           '[]'::jsonb)
  from (
    select jsonb_build_object(
      'chat', to_jsonb(c),
      'members', coalesce((select jsonb_agg(jsonb_build_object(
          'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
          'is_muted', m.is_muted, 'is_pinned', m.is_pinned,
          'is_archived', m.is_archived,
          'admin_rights', m.admin_rights, 'banned_rights', m.banned_rights,
          'custom_title', m.custom_title,
          'folder_id', m.folder_id, 'draft_text', m.draft_text,
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id = m.user_id)))
        from public.chat_members m where m.chat_id = c.id), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id = c.id and lm.deleted_at is null
        order by lm.created_at desc limit 1),
      'unread_count', (select count(*) from public.messages m
        where m.chat_id = c.id and m.sender_id <> auth.uid()
          and m.deleted_at is null
          and (cm.last_read_at is null or m.created_at > cm.last_read_at)),
      'is_pinned', cm.is_pinned, 'is_archived', cm.is_archived,
      'is_muted', cm.is_muted,
      'folder_id', cm.folder_id, 'draft_text', cm.draft_text,
      'is_unread_marked', cm.is_unread_marked,
      'last_read_message_id', cm.last_read_message_id,
      'last_message_at', coalesce(
        c.last_message_at,
        (select max(m.created_at) from public.messages m
          where m.chat_id = c.id and m.deleted_at is null),
        c.created_at)
    ) as d
    from public.chat_members cm
    join public.chats c on c.id = cm.chat_id
    where cm.user_id = auth.uid()
      and (c.type <> 'direct'
           or cm.is_pinned
           or cm.is_archived
           or cm.is_unread_marked
           or coalesce(cm.draft_text, '') <> ''
           or exists (select 1 from public.messages m
                       where m.chat_id = c.id and m.deleted_at is null))
  ) s
$$;

revoke all on function public.flash_admin_right(uuid, text) from public, anon;
revoke all on function public.flash_chat_role(uuid) from public, anon;
revoke all on function public.flash_chat_settings(uuid, jsonb) from public, anon;
revoke all on function public.flash_member_settings(uuid, uuid, text, jsonb, jsonb, text) from public, anon;
revoke all on function public.flash_transfer_ownership(uuid, uuid) from public, anon;
revoke all on function public.flash_invite_create(uuid, text, timestamptz, int, boolean, boolean) from public, anon;
revoke all on function public.flash_invite_edit(uuid, text, text, timestamptz, int, boolean, boolean) from public, anon;
revoke all on function public.flash_invite_join(text) from public, anon;
revoke all on function public.flash_join_request_decide(uuid, uuid, boolean) from public, anon;
revoke all on function public.flash_invite_preview(text) from public, anon;
revoke all on function public.flash_topic_upsert(uuid, uuid, text, int, text, boolean, boolean, boolean) from public, anon;
grant execute on function public.flash_admin_right(uuid, text) to authenticated;
grant execute on function public.flash_chat_role(uuid) to authenticated;
grant execute on function public.flash_chat_settings(uuid, jsonb) to authenticated;
grant execute on function public.flash_member_settings(uuid, uuid, text, jsonb, jsonb, text) to authenticated;
grant execute on function public.flash_transfer_ownership(uuid, uuid) to authenticated;
grant execute on function public.flash_invite_create(uuid, text, timestamptz, int, boolean, boolean) to authenticated;
grant execute on function public.flash_invite_edit(uuid, text, text, timestamptz, int, boolean, boolean) to authenticated;
grant execute on function public.flash_invite_join(text) to authenticated;
grant execute on function public.flash_join_request_decide(uuid, uuid, boolean) to authenticated;
grant execute on function public.flash_invite_preview(text) to authenticated;
grant execute on function public.flash_topic_upsert(uuid, uuid, text, int, text, boolean, boolean, boolean) to authenticated;


-- Direct join-request (public chat with join_request on, no invite).
create or replace function public.flash_join_request_create(p_chat uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_chat public.chats;
begin
  if auth.uid() is null then raise exception 'CHANNEL_PRIVATE'; end if;
  select * into v_chat from public.chats where id = p_chat;
  if not found or not v_chat.is_public then
    raise exception 'CHANNEL_PRIVATE';
  end if;
  if exists (select 1 from public.chat_members
             where chat_id = p_chat and user_id = auth.uid()
               and role = 'banned') then
    raise exception 'USER_BANNED_IN_CHANNEL';
  end if;
  insert into public.chat_join_requests(chat_id, user_id)
  values (p_chat, auth.uid())
  on conflict (chat_id, user_id) do update
    set status = 'pending', created_at = now(),
        decided_by = null, decided_at = null;
  return jsonb_build_object('chat_id', p_chat, 'status', 'requested');
end $$;
revoke all on function public.flash_join_request_create(uuid) from public, anon;
grant execute on function public.flash_join_request_create(uuid) to authenticated;

-- Verify after applying (expect the new columns, 3 tables with RLS,
-- and every flash_* function above):
--   select column_name from information_schema.columns
--    where table_schema='public' and table_name='chats'
--      and column_name in ('available_reactions','location','antispam',
--        'participants_hidden','translations_disabled','signature_profiles');
--   select proname from pg_proc where pronamespace='public'::regnamespace
--     and proname like 'flash_%' order by 1;

-- Pinned forum topic order + revoked-invite cleanup (original screens).
alter table public.forum_topics
  add column if not exists pinned_order int not null default 0;

create or replace function public.flash_topic_reorder(p_chat uuid, p_topics uuid[])
returns boolean language plpgsql security definer set search_path = public as $$
declare i int;
begin
  if not public.flash_admin_right(p_chat, 'manage_topics') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  for i in 1 .. coalesce(array_length(p_topics, 1), 0) loop
    update public.forum_topics set pinned_order = i, pinned = true,
           updated_at = now()
     where id = p_topics[i] and chat_id = p_chat;
  end loop;
  return true;
end $$;
revoke all on function public.flash_topic_reorder(uuid, uuid[]) from public, anon;
grant execute on function public.flash_topic_reorder(uuid, uuid[]) to authenticated;

create or replace function public.flash_invites_delete_revoked(p_chat uuid, p_admin uuid)
returns boolean language plpgsql security definer set search_path = public as $$
begin
  if not public.flash_admin_right(p_chat, 'invite_users') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  delete from public.chat_invites
   where chat_id = p_chat and revoked and not is_primary
     and (p_admin is null or created_by = p_admin);
  return true;
end $$;
revoke all on function public.flash_invites_delete_revoked(uuid, uuid) from public, anon;
grant execute on function public.flash_invites_delete_revoked(uuid, uuid) to authenticated;
