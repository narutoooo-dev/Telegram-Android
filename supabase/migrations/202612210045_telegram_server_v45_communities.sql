-- v45 Communities: original Telegram Communities UI/TL (TL_communities,
-- CommunitySheet/Edit/Create/PendingRequests) wired to Naruto's server.
-- A community is a chats row of type 'community' (owner/admins/members in
-- chat_members, title/description/avatar/permissions on the row) so the
-- original edit/admin/banned/photo/report surfaces keep working through
-- the existing guarded paths. Linked peers, link requests, community bans
-- and the per-user collapsed-in-dialogs choice get their own tables.
-- Writes go through SECURITY DEFINER RPCs only; RLS is read-only for
-- clients. Nothing here deletes or rewrites existing user data.

-- ---------- schema ----------
alter table public.chats drop constraint if exists chats_type_check;
alter table public.chats add constraint chats_type_check
  check (type = any (array['direct','group','channel','megagroup','forum','community']));

-- Community bans store a 'banned' member row (original removed-users
-- list); the role check never allowed it, which also broke the existing
-- group/channel ban path in flash_member_settings. Additive widening.
alter table public.chat_members drop constraint if exists chat_members_role_check;
alter table public.chat_members add constraint chat_members_role_check
  check (role = any (array['owner','admin','member','subscriber','banned']));

create table if not exists public.community_peers (
  community_id uuid not null references public.chats(id) on delete cascade,
  peer_chat_id uuid references public.chats(id) on delete cascade,
  peer_bot_id uuid references public.bots(id) on delete cascade,
  peer_user_id uuid references public.profiles(id) on delete cascade,
  visible boolean not null default true,
  can_view_history boolean not null default false,
  linked_by uuid references public.profiles(id) on delete set null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check ((peer_chat_id is not null)::int + (peer_bot_id is not null)::int
       + (peer_user_id is not null)::int = 1)
);
-- A peer belongs to at most one community (upstream CHANNEL_ALREADY_LINKED).
create unique index if not exists community_peers_peer_chat_key
  on public.community_peers(peer_chat_id) where peer_chat_id is not null;
create unique index if not exists community_peers_peer_bot_key
  on public.community_peers(peer_bot_id) where peer_bot_id is not null;
create unique index if not exists community_peers_peer_user_key
  on public.community_peers(peer_user_id) where peer_user_id is not null;
create index if not exists community_peers_community_idx
  on public.community_peers(community_id, created_at);
-- No PK (three nullable peer columns): realtime publishes deletes, so
-- without a replica identity every unlink DELETE fails on the server
-- (found by rollback simulation).
alter table public.community_peers replica identity full;

create table if not exists public.community_peer_requests (
  id uuid primary key default gen_random_uuid(),
  community_id uuid not null references public.chats(id) on delete cascade,
  peer_chat_id uuid references public.chats(id) on delete cascade,
  peer_bot_id uuid references public.bots(id) on delete cascade,
  peer_user_id uuid references public.profiles(id) on delete cascade,
  visible boolean not null default true,
  requested_by uuid not null references public.profiles(id) on delete cascade,
  status text not null default 'pending'
    check (status in ('pending','approved','rejected')),
  decided_by uuid references public.profiles(id) on delete set null,
  decided_at timestamptz,
  created_at timestamptz not null default now(),
  check ((peer_chat_id is not null)::int + (peer_bot_id is not null)::int
       + (peer_user_id is not null)::int = 1)
);
create unique index if not exists community_peer_requests_pending_chat_key
  on public.community_peer_requests(community_id, peer_chat_id)
  where status = 'pending' and peer_chat_id is not null;
create unique index if not exists community_peer_requests_pending_bot_key
  on public.community_peer_requests(community_id, peer_bot_id)
  where status = 'pending' and peer_bot_id is not null;
create unique index if not exists community_peer_requests_pending_user_key
  on public.community_peer_requests(community_id, peer_user_id)
  where status = 'pending' and peer_user_id is not null;
create index if not exists community_peer_requests_community_idx
  on public.community_peer_requests(community_id, status, created_at desc);

create table if not exists public.community_bans (
  community_id uuid not null references public.chats(id) on delete cascade,
  user_id uuid not null references public.profiles(id) on delete cascade,
  banned_by uuid references public.profiles(id) on delete set null,
  created_at timestamptz not null default now(),
  primary key (community_id, user_id)
);

create table if not exists public.community_collapsed (
  community_id uuid not null references public.chats(id) on delete cascade,
  user_id uuid not null references public.profiles(id) on delete cascade,
  collapsed boolean not null default false,
  updated_at timestamptz not null default now(),
  primary key (community_id, user_id)
);

-- Limits (Admin-editable in the existing limits screen) + rollout flag.
insert into public.app_limits(key, free_value, premium_value, note) values
  ('community_peers', 100, 100, 'Linked chats per community'),
  ('community_bot_peers', 100, 100, 'Linked bots per community'),
  ('communities_created', 100, 200, 'Communities a user can create'),
  ('communities_joined', 500, 1000, 'Communities a user can join')
on conflict (key) do nothing;

insert into public.feature_flags(key, description, is_enabled, audience,
                                 rollout_percent)
values ('communities', 'Telegram Communities (create/link/requests)',
        true, 'all', 100)
on conflict (key) do nothing;

-- ---------- helpers ----------
create or replace function public.community_is_participant(p_community uuid,
                                                            p_user uuid)
returns boolean language sql stable security definer set search_path = public as $$
  select p_user is not null and (
    exists (select 1 from public.chats c
             where c.id = p_community and c.type = 'community'
               and c.owner_id = p_user)
    or exists (select 1 from public.chat_members m
                where m.chat_id = p_community and m.user_id = p_user
                  and m.role in ('owner','admin','member','subscriber'))
    or exists (select 1 from public.community_peers cp
                join public.chat_members m on m.chat_id = cp.peer_chat_id
                 and m.user_id = p_user and m.role <> 'banned'
                where cp.community_id = p_community)
    or exists (select 1 from public.community_peers cp
                join public.chats pc on pc.id = cp.peer_chat_id
                where cp.community_id = p_community and pc.owner_id = p_user)
    or exists (select 1 from public.community_peers cp
                join public.bots b on b.id = cp.peer_bot_id
                where cp.community_id = p_community and b.owner_id = p_user)
    or exists (select 1 from public.community_peers cp
                where cp.community_id = p_community
                  and cp.peer_user_id = p_user))
$$;

create or replace function public.community_can_view(p_community uuid,
                                                      p_user uuid)
returns boolean language sql stable security definer set search_path = public as $$
  select exists (select 1 from public.chats c
                  where c.id = p_community and c.type = 'community')
     and not exists (select 1 from public.community_bans b
                      where b.community_id = p_community
                        and b.user_id = p_user)
     and (public.community_is_participant(p_community, p_user)
       or exists (select 1 from public.profiles p
                   where p.id = p_user and p.role in ('owner','admin')
                     and not p.is_banned)
       -- A visible public linked chat / visible bot makes the community
       -- itself viewable (title, photo, visible peers) to a second
       -- account; hidden peers stay participant-only below.
       or exists (select 1 from public.community_peers cp
                   join public.chats pc on pc.id = cp.peer_chat_id
                   where cp.community_id = p_community and cp.visible
                     and pc.is_public and not pc.is_closed)
       or exists (select 1 from public.community_peers cp
                   join public.bots b on b.id = cp.peer_bot_id
                   where cp.community_id = p_community and cp.visible
                     and b.is_active and b.deleted_at is null))
$$;

create or replace function public.community_manage_right(p_community uuid)
returns boolean language sql stable security definer set search_path = public as $$
  select public.flash_admin_right(p_community, 'manage_linked_peers')
$$;

create or replace function public.community_assert_actor()
returns uuid language plpgsql stable security definer set search_path = public as $$
declare v_me uuid := auth.uid();
begin
  if v_me is null then raise exception 'AUTH_KEY_UNREGISTERED'; end if;
  if exists (select 1 from public.profiles
              where id = v_me and (is_banned or deleted_at is not null)) then
    raise exception 'USER_BANNED_IN_CHANNEL';
  end if;
  return v_me;
end $$;

-- Peer ownership: only the creator of a chat / owner of a bot / the user
-- themself may offer that peer to a community (original Add-to-community
-- entry points are creator/owner-only). Returns the peer kind.
create or replace function public.community_is_peer_owner(
    p_kind text, p_peer uuid, p_me uuid)
returns boolean language sql stable security definer set search_path = public as $$
  select p_peer is not null and p_me is not null and (
    (p_kind = 'chat' and exists (select 1 from public.chats c
        where c.id = p_peer and c.owner_id = p_me
          and c.type in ('group','channel','megagroup','forum')))
    or (p_kind = 'bot' and exists (select 1 from public.bots b
        where b.id = p_peer and b.owner_id = p_me))
    or (p_kind = 'user' and p_peer = p_me))
$$;

create or replace function public.community_assert_peer_owner(
    p_kind text, p_peer uuid, p_me uuid)
returns void language plpgsql stable security definer set search_path = public as $$
declare v_chat public.chats; v_bot public.bots;
begin
  if p_peer is null then raise exception 'PEER_ID_INVALID'; end if;
  if p_kind = 'chat' then
    select * into v_chat from public.chats where id = p_peer;
    if not found or v_chat.type not in ('group','channel','megagroup','forum')
       or v_chat.is_closed then
      raise exception 'PEER_ID_INVALID';
    end if;
    if v_chat.owner_id is distinct from p_me
       and not public.is_owner_or_admin() then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  elsif p_kind = 'bot' then
    select * into v_bot from public.bots where id = p_peer;
    if not found or not v_bot.is_active or v_bot.deleted_at is not null
       or v_bot.is_system then
      raise exception 'PEER_ID_INVALID';
    end if;
    if v_bot.owner_id is distinct from p_me
       and not public.is_owner_or_admin() then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  elsif p_kind = 'user' then
    if p_peer is distinct from p_me and not public.is_owner_or_admin() then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    if not exists (select 1 from public.profiles
                    where id = p_peer and deleted_at is null) then
      raise exception 'PEER_ID_INVALID';
    end if;
  else
    raise exception 'PEER_ID_INVALID';
  end if;
end $$;

create or replace function public.community_peer_community(
    p_kind text, p_peer uuid)
returns uuid language sql stable security definer set search_path = public as $$
  select community_id from public.community_peers
   where (p_kind = 'chat' and peer_chat_id = p_peer)
      or (p_kind = 'bot' and peer_bot_id = p_peer)
      or (p_kind = 'user' and peer_user_id = p_peer)
   limit 1
$$;

create or replace function public.community_assert_limits(
    p_community uuid, p_kind text, p_me uuid)
returns void language plpgsql stable security definer set search_path = public as $$
declare v_limit bigint; v_count bigint;
begin
  if p_kind = 'bot' then
    v_limit := coalesce(public.limit_for('community_bot_peers', p_me), 100);
    select count(*) into v_count from public.community_peers
     where community_id = p_community and peer_bot_id is not null;
  else
    v_limit := coalesce(public.limit_for('community_peers', p_me), 100);
    select count(*) into v_count from public.community_peers
     where community_id = p_community and peer_bot_id is null;
  end if;
  if v_limit is not null and v_count >= v_limit then
    raise exception 'CHANNELS_TOO_MUCH';
  end if;
end $$;

-- communities_joined: distinct communities the user already participates
-- in (excluding the target when they are already in it).
create or replace function public.community_assert_joined_limit(
    p_user uuid, p_exclude uuid)
returns void language plpgsql stable security definer
set search_path = public as $$
declare v_limit bigint; v_count bigint;
begin
  if p_exclude is not null
     and public.community_is_participant(p_exclude, p_user) then
    return;
  end if;
  v_limit := coalesce(public.limit_for('communities_joined', p_user), 500);
  select count(*) into v_count from public.chats c
   where c.type = 'community' and not c.is_closed
     and (p_exclude is null or c.id <> p_exclude)
     and public.community_is_participant(c.id, p_user)
     and not exists (select 1 from public.community_bans b
                      where b.community_id = c.id and b.user_id = p_user);
  if v_limit is not null and v_count >= v_limit then
    raise exception 'CHANNELS_TOO_MUCH';
  end if;
end $$;

create or replace function public.community_insert_peer(
    p_community uuid, p_kind text, p_peer uuid, p_visible boolean, p_me uuid)
returns void language plpgsql security definer set search_path = public as $$
declare v_history boolean := false;
begin
  if p_kind = 'chat' then
    select is_public into v_history from public.chats where id = p_peer;
  end if;
  insert into public.community_peers(community_id, peer_chat_id, peer_bot_id,
      peer_user_id, visible, can_view_history, linked_by)
  values (p_community,
          case when p_kind = 'chat' then p_peer end,
          case when p_kind = 'bot' then p_peer end,
          case when p_kind = 'user' then p_peer end,
          coalesce(p_visible, true), coalesce(v_history, false), p_me)
  on conflict do nothing;
  -- The peer owner becomes a community member (dialog + sheet access);
  -- an existing owner/admin row is never demoted.
  insert into public.chat_members(chat_id, user_id, role)
  values (p_community, p_me, 'member')
  on conflict (chat_id, user_id) do nothing;
end $$;

-- ---------- RLS (read-only; writes via RPC) ----------
alter table public.community_peers enable row level security;
alter table public.community_peer_requests enable row level security;
alter table public.community_bans enable row level security;
alter table public.community_collapsed enable row level security;

drop policy if exists community_peers_read on public.community_peers;
create policy community_peers_read on public.community_peers for select
  using (public.is_owner_or_admin()
      or (visible and public.community_can_view(community_id, auth.uid()))
      or public.community_is_participant(community_id, auth.uid()));

drop policy if exists community_peer_requests_read
  on public.community_peer_requests;
create policy community_peer_requests_read
  on public.community_peer_requests for select
  using (requested_by = auth.uid() or public.is_owner_or_admin()
      or public.community_manage_right(community_id));

drop policy if exists community_bans_read on public.community_bans;
create policy community_bans_read on public.community_bans for select
  using (user_id = auth.uid() or public.is_owner_or_admin()
      or public.flash_admin_right(community_id, 'ban_users'));

drop policy if exists community_collapsed_read on public.community_collapsed;
create policy community_collapsed_read on public.community_collapsed
  for select using (user_id = auth.uid());

-- A second account that can view a community (member of a linked chat,
-- or a visible public peer) must be able to read its chats row; the base
-- chats_read policy only covers owner/public/member/platform-admin.
drop policy if exists chats_read_community on public.chats;
create policy chats_read_community on public.chats for select
  using (type = 'community'
         and public.community_can_view(id, auth.uid()));

-- ---------- guards ----------
-- No messages inside a community, no username/public flip, no type escape,
-- no direct self-join as a community member outside the RPCs.
create or replace function public.guard_community()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if tg_table_name = 'messages' then
    if exists (select 1 from public.chats
                where id = new.chat_id and type = 'community') then
      raise exception 'CHAT_WRITE_FORBIDDEN';
    end if;
    return new;
  end if;
  if tg_table_name = 'chat_members' then
    if coalesce(current_setting('flash.community_rpc', true), '') <> '1'
       and not public.is_owner_or_admin()
       and exists (select 1 from public.chats
                    where id = new.chat_id and type = 'community')
       and not exists (select 1 from public.chats
                        where id = new.chat_id and owner_id = auth.uid()) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    return new;
  end if;
  -- chats update
  if old.type = 'community' and new.type <> 'community'
     and not public.is_owner_or_admin() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if new.type = 'community' and old.type <> 'community'
     and coalesce(current_setting('flash.community_rpc', true), '') <> '1'
     and not public.is_owner_or_admin() then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if new.type = 'community' and not public.is_owner_or_admin() then
    new.username := null;
    new.is_public := false;
  end if;
  return new;
end $$;

drop trigger if exists messages_guard_community on public.messages;
create trigger messages_guard_community before insert on public.messages
  for each row execute function public.guard_community();
drop trigger if exists chat_members_guard_community on public.chat_members;
create trigger chat_members_guard_community before insert
  on public.chat_members
  for each row execute function public.guard_community();
drop trigger if exists chats_guard_community on public.chats;
create trigger chats_guard_community before update on public.chats
  for each row execute function public.guard_community();

-- flash_member_settings: adding a community admin must work for a
-- community admin with add_admins even when the target has no member row
-- yet (the generic invite insert is RLS-blocked for non-owners). Only the
-- community branch changes; every other chat keeps the exact v38 rules.
create or replace function public.flash_member_settings(
    p_chat uuid, p_user uuid, p_role text default null,
    p_admin_rights jsonb default null, p_banned_rights jsonb default null,
    p_rank text default null)
returns public.chat_members language plpgsql security definer
set search_path = public as $$
declare v_target public.chat_members; v_me text; v_row public.chat_members;
        v_type text;
begin
  if auth.uid() is null then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  select type into v_type from public.chats where id = p_chat;
  select * into v_target from public.chat_members
   where chat_id = p_chat and user_id = p_user for update;
  if not found then
    if v_type = 'community' and p_role in ('admin','member')
       and public.flash_admin_right(p_chat, 'add_admins') then
      perform set_config('flash.community_rpc', '1', true);
      insert into public.chat_members(chat_id, user_id, role, admin_rights,
                                      custom_title)
      values (p_chat, p_user, p_role, coalesce(p_admin_rights, '{}'::jsonb),
              p_rank)
      returning * into v_row;
      return v_row;
    end if;
    raise exception 'USER_NOT_PARTICIPANT';
  end if;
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

-- ---------- RPCs ----------
create or replace function public.community_create(
    p_title text, p_about text, p_peer_kind text, p_peer uuid,
    p_hidden boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid; v_community public.chats; v_existing uuid;
        v_limit bigint; v_count bigint;
begin
  v_me := public.community_assert_actor();
  if not public.evaluate_feature_flag('communities') then
    raise exception 'FEATURE_DISABLED';
  end if;
  if coalesce(trim(p_title), '') = '' then
    raise exception 'CHAT_TITLE_EMPTY';
  end if;
  perform public.community_assert_peer_owner(p_peer_kind, p_peer, v_me);
  v_existing := public.community_peer_community(p_peer_kind, p_peer);
  if v_existing is not null then raise exception 'CHANNEL_ALREADY_LINKED'; end if;
  v_limit := coalesce(public.limit_for('communities_created', v_me), 100);
  select count(*) into v_count from public.chats
   where type = 'community' and owner_id = v_me;
  if v_limit is not null and v_count >= v_limit then
    raise exception 'CHANNELS_TOO_MUCH';
  end if;
  perform public.community_assert_joined_limit(v_me, null);
  perform set_config('flash.community_rpc', '1', true);
  insert into public.chats(type, title, description, is_public, owner_id,
                           permissions)
  values ('community', left(trim(p_title), 255),
          left(coalesce(p_about, ''), 255), false, v_me,
          jsonb_build_object('manage_linked_peers', false))
  returning * into v_community;
  insert into public.chat_members(chat_id, user_id, role)
  values (v_community.id, v_me, 'owner');
  perform public.community_insert_peer(v_community.id, p_peer_kind, p_peer,
                                       not coalesce(p_hidden, false), v_me);
  return jsonb_build_object('status', 'created',
    'community', to_jsonb(v_community) - 'invite_link_token');
end $$;

create or replace function public.community_toggle_peer_link(
    p_community uuid, p_peer_kind text, p_peer uuid,
    p_visible boolean, p_hidden boolean, p_deleted boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid; v_chat public.chats; v_existing uuid;
        v_manage boolean; v_all_members boolean; v_participant boolean;
begin
  v_me := public.community_assert_actor();
  select * into v_chat from public.chats
   where id = p_community and type = 'community' for update;
  if not found or v_chat.is_closed then raise exception 'CHANNEL_INVALID'; end if;
  if exists (select 1 from public.community_bans
              where community_id = p_community and user_id = v_me) then
    raise exception 'USER_BANNED_IN_CHANNEL';
  end if;
  v_manage := public.community_manage_right(p_community);
  v_existing := public.community_peer_community(p_peer_kind, p_peer);

  if coalesce(p_deleted, false) then
    -- Unlink: peer owner OR manage-linked-peers admin (original
    -- canRemoveChatFromCommunity). Asserting peer ownership first
    -- blocked every admin removing someone else's chat.
    if not v_manage
       and not public.community_is_peer_owner(p_peer_kind, p_peer, v_me) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
    if v_existing is distinct from p_community then
      return jsonb_build_object('status', 'unlinked');
    end if;
    -- Peer owner or a manage-linked-peers admin may unlink.
    delete from public.community_peers
     where community_id = p_community
       and ((p_peer_kind = 'chat' and peer_chat_id = p_peer)
         or (p_peer_kind = 'bot' and peer_bot_id = p_peer)
         or (p_peer_kind = 'user' and peer_user_id = p_peer));
    return jsonb_build_object('status', 'unlinked');
  end if;

  perform public.community_assert_peer_owner(p_peer_kind, p_peer, v_me);
  if not public.evaluate_feature_flag('communities') then
    raise exception 'FEATURE_DISABLED';
  end if;
  if v_existing is not null and v_existing <> p_community then
    raise exception 'CHANNEL_ALREADY_LINKED';
  end if;
  if v_existing = p_community then
    update public.community_peers
       set visible = not coalesce(p_hidden, not coalesce(p_visible, true)),
           updated_at = now()
     where community_id = p_community
       and ((p_peer_kind = 'chat' and peer_chat_id = p_peer)
         or (p_peer_kind = 'bot' and peer_bot_id = p_peer)
         or (p_peer_kind = 'user' and peer_user_id = p_peer));
    return jsonb_build_object('status', 'linked');
  end if;

  v_all_members := not coalesce(
    (v_chat.permissions ->> 'manage_linked_peers')::boolean, false);
  v_participant := public.community_is_participant(p_community, v_me);
  perform set_config('flash.community_rpc', '1', true);
  if v_manage or (v_all_members and v_participant) then
    perform public.community_assert_limits(p_community, p_peer_kind, v_me);
    perform public.community_assert_joined_limit(v_me, p_community);
    perform public.community_insert_peer(p_community, p_peer_kind, p_peer,
        not coalesce(p_hidden, not coalesce(p_visible, true)), v_me);
    delete from public.community_peer_requests
     where community_id = p_community and status = 'pending'
       and ((p_peer_kind = 'chat' and peer_chat_id = p_peer)
         or (p_peer_kind = 'bot' and peer_bot_id = p_peer)
         or (p_peer_kind = 'user' and peer_user_id = p_peer));
    return jsonb_build_object('status', 'linked');
  end if;
  if not v_participant then raise exception 'CHAT_ADMIN_REQUIRED'; end if;
  -- Only-admins mode: a member's chat needs admin approval (original
  -- pending-requests surface), visible or hidden alike.
  insert into public.community_peer_requests(community_id, peer_chat_id,
      peer_bot_id, peer_user_id, visible, requested_by)
  values (p_community,
          case when p_peer_kind = 'chat' then p_peer end,
          case when p_peer_kind = 'bot' then p_peer end,
          case when p_peer_kind = 'user' then p_peer end,
          not coalesce(p_hidden, not coalesce(p_visible, true)), v_me)
  on conflict do nothing;
  return jsonb_build_object('status', 'pending');
end $$;

create or replace function public.community_peer_requests(
    p_community uuid, p_offset text, p_limit integer)
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_me uuid; v_limit integer := least(greatest(coalesce(p_limit, 100), 1), 100);
        v_offset integer := 0; v_total bigint; v_rows jsonb;
begin
  v_me := public.community_assert_actor();
  if not public.community_manage_right(p_community) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  begin v_offset := coalesce(nullif(p_offset, '')::integer, 0);
  exception when others then v_offset := 0; end;
  select count(*) into v_total from public.community_peer_requests
   where community_id = p_community and status = 'pending';
  select coalesce(jsonb_agg(r order by r.created_at desc), '[]'::jsonb)
    into v_rows
    from (select req.id, req.peer_chat_id, req.peer_bot_id, req.peer_user_id,
                 req.visible, req.requested_by, req.created_at,
                 (select to_jsonb(c) - 'invite_link_token' from public.chats c
                   where c.id = req.peer_chat_id) as peer_chat,
                 (select to_jsonb(b) - 'webhook_secret_hash'
                         - 'payments_token_hash'
                    from public.bots b where b.id = req.peer_bot_id) as peer_bot,
                 (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                    from public.profiles p
                   where p.id = coalesce(req.peer_user_id, req.requested_by))
                   as peer_user,
                 (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                    from public.profiles p where p.id = req.requested_by)
                   as requester
            from public.community_peer_requests req
           where req.community_id = p_community and req.status = 'pending'
           order by req.created_at desc
           limit v_limit offset v_offset) r;
  return jsonb_build_object('total_count', v_total, 'requests', v_rows,
    'next_offset', case when v_offset + v_limit < v_total
                        then (v_offset + v_limit)::text end);
end $$;

create or replace function public.community_resolve_request(
    p_community uuid, p_peer_kind text, p_peer uuid, p_reject boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid; v_req public.community_peer_requests;
begin
  v_me := public.community_assert_actor();
  if not public.community_manage_right(p_community) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  select * into v_req from public.community_peer_requests
   where community_id = p_community and status = 'pending'
     and ((p_peer_kind = 'chat' and peer_chat_id = p_peer)
       or (p_peer_kind = 'bot' and peer_bot_id = p_peer)
       or (p_peer_kind = 'user' and peer_user_id = p_peer))
   for update;
  if not found then return jsonb_build_object('status', 'missing'); end if;
  if coalesce(p_reject, false) then
    update public.community_peer_requests
       set status = 'rejected', decided_by = v_me, decided_at = now()
     where id = v_req.id;
    return jsonb_build_object('status', 'rejected');
  end if;
  if public.community_peer_community(p_peer_kind, p_peer) is not null then
    raise exception 'CHANNEL_ALREADY_LINKED';
  end if;
  perform public.community_assert_limits(p_community, p_peer_kind, v_me);
  perform public.community_assert_joined_limit(v_req.requested_by,
                                               p_community);
  perform set_config('flash.community_rpc', '1', true);
  perform public.community_insert_peer(p_community, p_peer_kind, p_peer,
                                       v_req.visible, v_req.requested_by);
  update public.community_peer_requests
     set status = 'approved', decided_by = v_me, decided_at = now()
   where id = v_req.id;
  return jsonb_build_object('status', 'approved');
end $$;

create or replace function public.community_resolve_all_requests(
    p_community uuid, p_reject boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid; v_req record; v_done integer := 0;
begin
  v_me := public.community_assert_actor();
  if not public.community_manage_right(p_community) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  for v_req in select * from public.community_peer_requests
                where community_id = p_community and status = 'pending'
                order by created_at loop
    if coalesce(p_reject, false) then
      update public.community_peer_requests
         set status = 'rejected', decided_by = v_me, decided_at = now()
       where id = v_req.id;
      v_done := v_done + 1;
    elsif public.community_peer_community(
            case when v_req.peer_chat_id is not null then 'chat'
                 when v_req.peer_bot_id is not null then 'bot'
                 else 'user' end,
            coalesce(v_req.peer_chat_id, v_req.peer_bot_id,
                     v_req.peer_user_id)) is null then
      begin
        perform public.community_assert_limits(p_community,
          case when v_req.peer_bot_id is not null then 'bot' else 'chat' end,
          v_me);
        perform public.community_assert_joined_limit(v_req.requested_by,
                                                     p_community);
      exception when others then
        if sqlerrm = 'CHANNELS_TOO_MUCH' then
          -- Peer/joined limit reached: leave this and the remaining
          -- requests pending instead of aborting the whole approve-all.
          return jsonb_build_object('status', 'done', 'count', v_done,
                                    'limit_reached', true);
        end if;
        raise;
      end;
      perform set_config('flash.community_rpc', '1', true);
      perform public.community_insert_peer(p_community,
        case when v_req.peer_chat_id is not null then 'chat'
             when v_req.peer_bot_id is not null then 'bot' else 'user' end,
        coalesce(v_req.peer_chat_id, v_req.peer_bot_id, v_req.peer_user_id),
        v_req.visible, v_req.requested_by);
      update public.community_peer_requests
         set status = 'approved', decided_by = v_me, decided_at = now()
       where id = v_req.id;
      v_done := v_done + 1;
    end if;
  end loop;
  return jsonb_build_object('status', 'done', 'count', v_done);
end $$;

create or replace function public.community_toggle_ban(
    p_community uuid, p_user uuid, p_unban boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  if not public.flash_admin_right(p_community, 'ban_users') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if p_user is null or p_user = v_me then raise exception 'PEER_ID_INVALID'; end if;
  if exists (select 1 from public.chats
              where id = p_community and owner_id = p_user)
     or exists (select 1 from public.profiles
                 where id = p_user and role = 'owner') then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  perform set_config('flash.community_rpc', '1', true);
  if coalesce(p_unban, false) then
    delete from public.community_bans
     where community_id = p_community and user_id = p_user;
    delete from public.chat_members
     where chat_id = p_community and user_id = p_user and role = 'banned';
    return jsonb_build_object('status', 'unbanned');
  end if;
  insert into public.community_bans(community_id, user_id, banned_by)
  values (p_community, p_user, v_me)
  on conflict (community_id, user_id) do nothing;
  -- Original ban: removed from every linked chat they do not own; a
  -- linked chat they own is unlinked from the community.
  delete from public.chat_members m
   using public.community_peers cp
   where cp.community_id = p_community and cp.peer_chat_id = m.chat_id
     and m.user_id = p_user and m.role <> 'owner';
  delete from public.community_peers cp
   using public.chats pc
   where cp.community_id = p_community and pc.id = cp.peer_chat_id
     and pc.owner_id = p_user;
  delete from public.community_peers
   where community_id = p_community and peer_user_id = p_user;
  delete from public.community_peers cp
   using public.bots b
   where cp.community_id = p_community and b.id = cp.peer_bot_id
     and b.owner_id = p_user;
  update public.community_peer_requests
     set status = 'rejected', decided_by = v_me, decided_at = now()
   where community_id = p_community and requested_by = p_user
     and status = 'pending';
  insert into public.chat_members(chat_id, user_id, role, banned_rights)
  values (p_community, p_user, 'banned',
          jsonb_build_object('view_messages', true))
  on conflict (chat_id, user_id) do update
    set role = 'banned',
        banned_rights = jsonb_build_object('view_messages', true);
  return jsonb_build_object('status', 'banned');
end $$;

create or replace function public.community_participant_joined(
    p_community uuid, p_user uuid)
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  if not public.community_can_view(p_community, v_me) then
    raise exception 'CHANNEL_PRIVATE';
  end if;
  return jsonb_build_object(
    'creator_chat_ids', coalesce((select jsonb_agg(cp.peer_chat_id)
      from public.community_peers cp
      join public.chats pc on pc.id = cp.peer_chat_id
      where cp.community_id = p_community and pc.owner_id = p_user
        and (cp.visible
             or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb),
    'joined_chat_ids', coalesce((select jsonb_agg(cp.peer_chat_id)
      from public.community_peers cp
      join public.chat_members m on m.chat_id = cp.peer_chat_id
       and m.user_id = p_user and m.role <> 'banned'
      where cp.community_id = p_community
        and (cp.visible or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb),
    'chats', coalesce((select jsonb_agg(to_jsonb(pc) - 'invite_link_token')
      from public.community_peers cp
      join public.chats pc on pc.id = cp.peer_chat_id
      where cp.community_id = p_community
        and (pc.owner_id = p_user or exists (
              select 1 from public.chat_members m
               where m.chat_id = pc.id and m.user_id = p_user))
        and (cp.visible or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb),
    'users', coalesce((select jsonb_agg(
        to_jsonb(p) - 'phone_hash' - 'recovery_email')
      from public.profiles p where p.id = p_user), '[]'::jsonb));
end $$;

create or replace function public.community_toggle_collapsed(
    p_community uuid, p_collapsed boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  if not public.community_can_view(p_community, v_me) then
    raise exception 'CHANNEL_PRIVATE';
  end if;
  insert into public.community_collapsed(community_id, user_id, collapsed)
  values (p_community, v_me, coalesce(p_collapsed, false))
  on conflict (community_id, user_id) do update
    set collapsed = excluded.collapsed, updated_at = now();
  return jsonb_build_object('collapsed', coalesce(p_collapsed, false));
end $$;

-- Community row as the client consumes it (role/rights/collapsed/counts).
create or replace function public.community_chat_json(p_community uuid,
                                                      p_user uuid)
returns jsonb language sql stable security definer set search_path = public as $$
  select (to_jsonb(c) - 'invite_link_token') || jsonb_build_object(
    '_role', coalesce((select m.role from public.chat_members m
                        where m.chat_id = c.id and m.user_id = p_user), ''),
    '_admin_rights', coalesce((select m.admin_rights
                                 from public.chat_members m
                                where m.chat_id = c.id
                                  and m.user_id = p_user), '{}'::jsonb),
    '_banned_rights', coalesce((select m.banned_rights
                                  from public.chat_members m
                                 where m.chat_id = c.id
                                   and m.user_id = p_user), '{}'::jsonb),
    '_collapsed', coalesce((select cc.collapsed
                              from public.community_collapsed cc
                             where cc.community_id = c.id
                               and cc.user_id = p_user), false),
    '_participants_count', (select count(*) from public.chat_members m
                             where m.chat_id = c.id and m.role <> 'banned'),
    '_admins_count', (select count(*) from public.chat_members m
                       where m.chat_id = c.id
                         and m.role in ('owner','admin')),
    '_kicked_count', (select count(*) from public.community_bans b
                       where b.community_id = c.id),
    '_requests_pending', case
      when public.community_manage_right(c.id) then
        (select count(*) from public.community_peer_requests r
          where r.community_id = c.id and r.status = 'pending')
      else 0 end)
    from public.chats c where c.id = p_community and c.type = 'community'
$$;

create or replace function public.community_joined()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  return coalesce((select jsonb_agg(
      public.community_chat_json(c.id, v_me) order by c.created_at)
    from public.chats c
    where c.type = 'community' and not c.is_closed
      and public.community_is_participant(c.id, v_me)
      and not exists (select 1 from public.community_bans b
                       where b.community_id = c.id and b.user_id = v_me)),
    '[]'::jsonb);
end $$;

-- Everything the client needs to paint linked_community_id, the sheet,
-- search and profiles for a second account, in one call.
create or replace function public.community_state()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  return jsonb_build_object(
    'communities', coalesce((select jsonb_agg(
        public.community_chat_json(c.id, v_me) order by c.created_at)
      from public.chats c
      where c.type = 'community'
        and public.community_can_view(c.id, v_me)), '[]'::jsonb),
    'links', coalesce((select jsonb_agg(jsonb_build_object(
        'community_id', cp.community_id,
        'peer_kind', case when cp.peer_chat_id is not null then 'chat'
                          when cp.peer_bot_id is not null then 'bot'
                          else 'user' end,
        'peer_id', coalesce(cp.peer_chat_id, cp.peer_bot_id,
                            cp.peer_user_id),
        'visible', cp.visible,
        'can_view_history', cp.can_view_history)
        order by cp.created_at)
      from public.community_peers cp
      where public.community_can_view(cp.community_id, v_me)
        and (cp.visible
             or public.community_is_participant(cp.community_id, v_me))),
      '[]'::jsonb),
    'peer_chats', coalesce((select jsonb_agg(distinct
        (to_jsonb(pc) - 'invite_link_token') || jsonb_build_object(
          '_linked_community_id', cp.community_id,
          '_role', coalesce((select m.role from public.chat_members m
                              where m.chat_id = pc.id
                                and m.user_id = v_me), ''),
          '_admin_rights', coalesce((select m.admin_rights
                                       from public.chat_members m
                                      where m.chat_id = pc.id
                                        and m.user_id = v_me),
                                    '{}'::jsonb),
          '_participants_count', (select count(*)
                                    from public.chat_members m
                                   where m.chat_id = pc.id
                                     and m.role <> 'banned')))
      from public.community_peers cp
      join public.chats pc on pc.id = cp.peer_chat_id
      where public.community_can_view(cp.community_id, v_me)
        and (cp.visible
             or public.community_is_participant(cp.community_id, v_me))),
      '[]'::jsonb),
    'peer_bots', coalesce((select jsonb_agg(distinct
        (to_jsonb(b) - 'webhook_secret_hash' - 'payments_token_hash')
        || jsonb_build_object('_linked_community_id', cp.community_id))
      from public.community_peers cp
      join public.bots b on b.id = cp.peer_bot_id
      where public.community_can_view(cp.community_id, v_me)
        and (cp.visible
             or public.community_is_participant(cp.community_id, v_me))),
      '[]'::jsonb),
    'peer_users', coalesce((select jsonb_agg(distinct
        (to_jsonb(p) - 'phone_hash' - 'recovery_email')
        || jsonb_build_object('_linked_community_id', cp.community_id))
      from public.community_peers cp
      join public.profiles p on p.id = cp.peer_user_id
      where public.community_can_view(cp.community_id, v_me)
        and (cp.visible
             or public.community_is_participant(cp.community_id, v_me))),
      '[]'::jsonb));
end $$;

create or replace function public.community_full(p_community uuid)
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_me uuid; v_chat public.chats;
begin
  v_me := public.community_assert_actor();
  select * into v_chat from public.chats where id = p_community;
  if not found or v_chat.type <> 'community' then return null; end if;
  if not public.community_can_view(p_community, v_me) then
    return jsonb_build_object('forbidden', true,
      'community', jsonb_build_object('id', v_chat.id, 'type', 'community',
                                      'title', v_chat.title));
  end if;
  return (select jsonb_build_object(
    'forbidden', false,
    'community', public.community_chat_json(p_community, v_me),
    'members', coalesce((select jsonb_agg(jsonb_build_object(
        'user_id', m.user_id, 'role', m.role,
        'admin_rights', m.admin_rights, 'banned_rights', m.banned_rights,
        'custom_title', m.custom_title, 'joined_at', m.joined_at)
        order by m.joined_at)
      from public.chat_members m where m.chat_id = p_community),
      '[]'::jsonb),
    'member_users', coalesce((select jsonb_agg(distinct
        to_jsonb(p) - 'phone_hash' - 'recovery_email')
      from public.chat_members m
      join public.profiles p on p.id = m.user_id
      where m.chat_id = p_community), '[]'::jsonb),
    'links', coalesce((select jsonb_agg(jsonb_build_object(
        'peer_kind', case when cp.peer_chat_id is not null then 'chat'
                          when cp.peer_bot_id is not null then 'bot'
                          else 'user' end,
        'peer_id', coalesce(cp.peer_chat_id, cp.peer_bot_id,
                            cp.peer_user_id),
        'visible', cp.visible,
        'can_view_history', cp.can_view_history)
        order by cp.created_at)
      from public.community_peers cp
      where cp.community_id = p_community
        and (cp.visible
             or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb),
    'peer_chats', coalesce((select jsonb_agg(
        (to_jsonb(pc) - 'invite_link_token') || jsonb_build_object(
          '_linked_community_id', p_community,
          '_role', coalesce((select m.role from public.chat_members m
                              where m.chat_id = pc.id
                                and m.user_id = v_me), ''),
          '_admin_rights', coalesce((select m.admin_rights
                                       from public.chat_members m
                                      where m.chat_id = pc.id
                                        and m.user_id = v_me),
                                    '{}'::jsonb),
          '_participants_count', (select count(*)
                                    from public.chat_members m
                                   where m.chat_id = pc.id
                                     and m.role <> 'banned'))
        order by cp.created_at)
      from public.community_peers cp
      join public.chats pc on pc.id = cp.peer_chat_id
      where cp.community_id = p_community
        and (cp.visible
             or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb),
    'peer_bots', coalesce((select jsonb_agg(
        (to_jsonb(b) - 'webhook_secret_hash' - 'payments_token_hash')
        || jsonb_build_object('_linked_community_id', p_community)
        order by cp.created_at)
      from public.community_peers cp
      join public.bots b on b.id = cp.peer_bot_id
      where cp.community_id = p_community
        and (cp.visible
             or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb),
    'peer_users', coalesce((select jsonb_agg(
        (to_jsonb(p) - 'phone_hash' - 'recovery_email')
        || jsonb_build_object('_linked_community_id', p_community)
        order by cp.created_at)
      from public.community_peers cp
      join public.profiles p on p.id = cp.peer_user_id
      where cp.community_id = p_community
        and (cp.visible
             or public.community_is_participant(p_community, v_me))),
      '[]'::jsonb)));
end $$;

-- Chats the caller created and may offer to a community (original
-- fetchChatsToAddToCommunity filters creator client-side too).
create or replace function public.community_admined_chats()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  return coalesce((select jsonb_agg(
      (to_jsonb(c) - 'invite_link_token') || jsonb_build_object(
        '_role', 'owner',
        '_linked_community_id', public.community_peer_community('chat', c.id),
        '_participants_count', (select count(*) from public.chat_members m
                                 where m.chat_id = c.id
                                   and m.role <> 'banned'))
      order by c.created_at desc)
    from public.chats c
    where c.owner_id = v_me
      and c.type in ('group','channel','megagroup','forum')
      and not c.is_closed), '[]'::jsonb);
end $$;

-- Basic group -> megagroup in place (original convert before linking;
-- same uuid, so history/members/links survive).
create or replace function public.community_convert_group(p_chat uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid; v_chat public.chats;
begin
  v_me := public.community_assert_actor();
  select * into v_chat from public.chats where id = p_chat for update;
  if not found then raise exception 'CHAT_ID_INVALID'; end if;
  if v_chat.type in ('megagroup','forum','channel') then
    return jsonb_build_object('chat',
      to_jsonb(v_chat) - 'invite_link_token', 'converted', false);
  end if;
  if v_chat.type <> 'group' or v_chat.owner_id is distinct from v_me then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  update public.chats set type = 'megagroup' where id = p_chat
  returning * into v_chat;
  return jsonb_build_object('chat',
    to_jsonb(v_chat) - 'invite_link_token', 'converted', true);
end $$;

create or replace function public.community_leave(p_community uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  if exists (select 1 from public.chats
              where id = p_community and owner_id = v_me) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  delete from public.chat_members
   where chat_id = p_community and user_id = v_me;
  delete from public.community_collapsed
   where community_id = p_community and user_id = v_me;
  return jsonb_build_object('status', 'left');
end $$;

create or replace function public.community_delete(p_community uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_me uuid;
begin
  v_me := public.community_assert_actor();
  if not exists (select 1 from public.chats
                  where id = p_community and type = 'community'
                    and (owner_id = v_me or public.is_owner_or_admin())) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  delete from public.chats where id = p_community;
  return jsonb_build_object('status', 'deleted');
end $$;

-- ---------- Admin moderation ----------
create or replace function public.admin_communities()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
begin
  perform public.admin_assert();
  return coalesce((select jsonb_agg(jsonb_build_object(
      'id', c.id, 'title', c.title, 'description', c.description,
      'avatar_url', c.avatar_url, 'owner_id', c.owner_id,
      'owner_name', coalesce((select p.display_name from public.profiles p
                               where p.id = c.owner_id), ''),
      'is_verified', c.is_verified, 'is_official', c.is_official,
      'is_scam', c.is_scam, 'is_fake', c.is_fake, 'is_closed', c.is_closed,
      'created_at', c.created_at,
      'peers_count', (select count(*) from public.community_peers cp
                       where cp.community_id = c.id),
      'members_count', (select count(*) from public.chat_members m
                         where m.chat_id = c.id and m.role <> 'banned'),
      'admins_count', (select count(*) from public.chat_members m
                        where m.chat_id = c.id
                          and m.role in ('owner','admin')),
      'banned_count', (select count(*) from public.community_bans b
                        where b.community_id = c.id),
      'requests_pending', (select count(*)
                             from public.community_peer_requests r
                            where r.community_id = c.id
                              and r.status = 'pending'),
      'open_reports', (select count(*) from public.reports r
                        where r.target_chat_id = c.id
                          and r.status in ('open','reviewing')))
      order by c.created_at desc)
    from public.chats c where c.type = 'community'), '[]'::jsonb);
end $$;

create or replace function public.admin_community_action(
    p_community uuid, p_action text, p_value boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_chat public.chats;
begin
  perform public.admin_assert();
  select * into v_chat from public.chats
   where id = p_community and type = 'community' for update;
  if not found then raise exception 'no_target_chat'; end if;
  if p_action = 'delete' then
    delete from public.chats where id = p_community;
  elsif p_action = 'unlink_all' then
    delete from public.community_peers where community_id = p_community;
    update public.community_peer_requests
       set status = 'rejected', decided_by = auth.uid(), decided_at = now()
     where community_id = p_community and status = 'pending';
  elsif p_action in ('is_verified','is_official','is_scam','is_fake',
                     'is_closed') then
    execute format('update public.chats set %I = $1 where id = $2', p_action)
      using coalesce(p_value, false), p_community;
  else
    raise exception 'bad_action';
  end if;
  perform public.admin_audit('community_' || p_action, 'community',
    p_community::text, jsonb_build_object('value', p_value,
                                          'title', v_chat.title));
  return jsonb_build_object('status', 'done');
end $$;

-- ---------- dialogs: linked community + collapsed, no banned dialogs ----------
create or replace function public.get_dialogs_full()
returns jsonb language sql stable security definer set search_path = public as $$
  select coalesce(
           jsonb_agg(d order by (d->>'is_pinned')::boolean desc,
                                d->>'last_message_at' desc nulls last),
           '[]'::jsonb)
  from (
    select jsonb_build_object(
      'chat', to_jsonb(c) || jsonb_build_object(
        '_linked_community_id',
          public.community_peer_community('chat', c.id),
        '_collapsed', coalesce((select cc.collapsed
                                  from public.community_collapsed cc
                                 where cc.community_id = c.id
                                   and cc.user_id = auth.uid()), false),
        '_participants_count', (select count(*)
                                  from public.chat_members m
                                 where m.chat_id = c.id
                                   and m.role <> 'banned')),
      'linked_community', case
        when public.community_peer_community('chat', c.id) is not null
          then public.community_chat_json(
                 public.community_peer_community('chat', c.id), auth.uid())
        when c.bot_id is not null
         and public.community_peer_community('bot', c.bot_id) is not null
          then public.community_chat_json(
                 public.community_peer_community('bot', c.bot_id), auth.uid())
        end,
      'bot_linked_community_id', case when c.bot_id is not null
        then public.community_peer_community('bot', c.bot_id) end,
      'members', coalesce((select jsonb_agg(jsonb_build_object(
          'user_id', m.user_id, 'role', m.role, 'in_news', m.in_news,
          'is_muted', m.is_muted, 'is_pinned', m.is_pinned,
          'is_archived', m.is_archived,
          'folder_id', m.folder_id, 'draft_text', m.draft_text,
          'custom_title', m.custom_title,
          'admin_rights', coalesce(m.admin_rights, '{}'::jsonb),
          'banned_rights', coalesce(m.banned_rights, '{}'::jsonb),
          'last_read_message_id', m.last_read_message_id,
          'last_read_seq', (select lm.seq from public.messages lm
                             where lm.id = m.last_read_message_id),
          'profile', (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
                      from public.profiles p where p.id = m.user_id)))
        from public.chat_members m where m.chat_id = c.id
          and (c.type <> 'community' or m.user_id = auth.uid()
               or m.role in ('owner','admin'))), '[]'::jsonb),
      'last_message', (select to_jsonb(lm) from public.messages lm
        where lm.chat_id = c.id and lm.deleted_at is null
          and (lm.scheduled_at is null or lm.scheduled_at <= now())
        order by lm.seq desc limit 1),
      'unread_count', (select count(*) from public.messages m
        where m.chat_id = c.id and m.sender_id <> auth.uid()
          and m.deleted_at is null
          and (m.scheduled_at is null or m.scheduled_at <= now())
          and (cm.last_read_at is null or m.created_at > cm.last_read_at)),
      'is_pinned', cm.is_pinned, 'is_archived', cm.is_archived,
      'is_muted', cm.is_muted,
      'folder_id', cm.folder_id, 'draft_text', cm.draft_text,
      'is_unread_marked', cm.is_unread_marked,
      'last_read_message_id', cm.last_read_message_id,
      'last_read_seq', (select lm.seq from public.messages lm
                         where lm.id = cm.last_read_message_id),
      'read_outbox_seq', greatest(
        coalesce((select max(lm.seq)
                    from public.chat_members om
                    join public.messages lm
                      on lm.id = om.last_read_message_id
                   where om.chat_id = c.id
                     and om.user_id <> auth.uid()
                     and not (c.type = 'direct'
                              and public.flash_hide_read_marks(om.user_id))),
                 0),
        coalesce((select max(m.seq)
                    from public.messages m
                   where c.bot_id is not null
                     and m.chat_id = c.id
                     and m.sender_id = auth.uid()
                     and exists (select 1 from public.messages b
                                  where b.chat_id = c.id
                                    and b.sender_bot_id is not null
                                    and b.seq > m.seq)),
                 0)),
      'last_message_at', coalesce(
        (select max(m.created_at) from public.messages m
          where m.chat_id = c.id and m.deleted_at is null
            and (m.scheduled_at is null or m.scheduled_at <= now())),
        c.last_message_at,
        c.created_at)
    ) as d
    from public.chat_members cm
    join public.chats c on c.id = cm.chat_id
    where cm.user_id = auth.uid()
      and cm.role <> 'banned'
      and (c.type <> 'direct'
           or cm.is_pinned
           or cm.is_archived
           or cm.is_unread_marked
           or coalesce(cm.draft_text, '') <> ''
           or exists (select 1 from public.messages m
                       where m.chat_id = c.id and m.deleted_at is null
                         and (m.scheduled_at is null
                              or m.scheduled_at <= now())))
  ) s
$$;

-- ---------- realtime ----------
do $$
declare t text;
begin
  foreach t in array array['community_peers','community_peer_requests',
                           'community_bans','community_collapsed'] loop
    if not exists (select 1 from pg_publication_tables
                    where pubname = 'supabase_realtime'
                      and schemaname = 'public' and tablename = t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
  end loop;
end $$;

-- ---------- grants ----------
revoke all on public.community_peers, public.community_peer_requests,
  public.community_bans, public.community_collapsed
  from anon, authenticated;
grant select on public.community_peers, public.community_peer_requests,
  public.community_bans, public.community_collapsed to authenticated;

revoke execute on function
  public.community_create(text, text, text, uuid, boolean),
  public.community_toggle_peer_link(uuid, text, uuid, boolean, boolean, boolean),
  public.community_peer_requests(uuid, text, integer),
  public.community_resolve_request(uuid, text, uuid, boolean),
  public.community_resolve_all_requests(uuid, boolean),
  public.community_toggle_ban(uuid, uuid, boolean),
  public.community_participant_joined(uuid, uuid),
  public.community_toggle_collapsed(uuid, boolean),
  public.community_joined(), public.community_state(),
  public.community_full(uuid), public.community_admined_chats(),
  public.community_convert_group(uuid), public.community_leave(uuid),
  public.community_delete(uuid), public.admin_communities(),
  public.admin_community_action(uuid, text, boolean)
  from public, anon;
grant execute on function
  public.community_create(text, text, text, uuid, boolean),
  public.community_toggle_peer_link(uuid, text, uuid, boolean, boolean, boolean),
  public.community_peer_requests(uuid, text, integer),
  public.community_resolve_request(uuid, text, uuid, boolean),
  public.community_resolve_all_requests(uuid, boolean),
  public.community_toggle_ban(uuid, uuid, boolean),
  public.community_participant_joined(uuid, uuid),
  public.community_toggle_collapsed(uuid, boolean),
  public.community_joined(), public.community_state(),
  public.community_full(uuid), public.community_admined_chats(),
  public.community_convert_group(uuid), public.community_leave(uuid),
  public.community_delete(uuid), public.admin_communities(),
  public.admin_community_action(uuid, text, boolean)
  to authenticated;
