-- Auto-delete (history TTL) made real on our server, 2026-12-25.
-- Before this: messages.getDefaultHistoryTTL always answered 0 and
-- setDefaultHistoryTTL was a fake success; per-chat ttl_period was
-- persisted but nothing ever expired, so messages lived forever.
--
-- Semantics (original Telegram surfaces only):
--  * Privacy & Security -> Auto-Delete Messages sets ONE default
--    period per account (flash_set_default_ttl). It is applied
--    automatically to every NEW chat the user starts: a new direct
--    chat (create_direct_chat insert branch) and a new group /
--    megagroup / forum the user creates (create_chat_with_members
--    when no explicit ttl was passed). Existing chats are never
--    retro-fitted when the default changes, and reopening an old
--    direct chat never re-applies it. Channels and bot chats are
--    excluded, as upstream.
--  * Per-chat override from the original Auto-Delete surface goes
--    through flash_set_chat_ttl: either party in a direct chat,
--    change_info admins in groups/channels. Turning it off is
--    always allowed. A service row (set_messages_ttl) is inserted
--    so both sides see the original "set the auto-delete timer"
--    line; default-applied rows carry auto_setting_from.
--  * Expiry is stamped on the server at send time: a BEFORE INSERT
--    trigger snapshots chats.ttl_period into
--    messages.history_ttl_period and expire_at = send time +
--    period (scheduled messages count from their scheduled send
--    time). Changing the timer later never moves already-sent
--    messages. Self-destruct media ttl_seconds also stamps
--    expire_at (earliest wins), matching the client's existing
--    expire_date = date + ttl rendering. Service rows never expire.
--  * Enforcement: RLS hides expired rows from every direct read
--    (history, search, shared media, attachments), the definer
--    read RPCs purge first, and pg_cron hard-deletes expired rows
--    every minute (attachments/reactions/pins/polls cascade,
--    storage objects removed). Realtime DELETE (replica identity
--    full) removes the bubble on both accounts; a reconnect resync
--    can never resurrect a deleted row.
--  * Platform admin controls the feature and the allowed periods
--    realtime via admin_set_auto_delete_config (app_config is in
--    the realtime publication and publicly readable); every change
--    is written to admin_audit_log. Disabling the feature stops
--    new defaults/overrides and new expiry stamps; messages
--    already stamped still expire, because that deletion was
--    already promised to both sides.

-- ---------- config ----------
insert into public.app_config(key, value)
values ('auto_delete', jsonb_build_object(
  'enabled', true,
  'allowed_periods', jsonb_build_array(86400, 604800, 2678400),
  'allow_custom', true))
on conflict (key) do nothing;

create or replace function public.flash_auto_delete_config()
returns jsonb language sql stable security definer
set search_path to 'public' as $$
  select jsonb_build_object(
    'enabled', coalesce((c.value ->> 'enabled')::boolean, true),
    'allowed_periods', coalesce(c.value -> 'allowed_periods',
                                 '[86400,604800,2678400]'::jsonb),
    'allow_custom', coalesce((c.value ->> 'allow_custom')::boolean, true))
  from (select value from public.app_config where key = 'auto_delete') c
  union all
  select jsonb_build_object('enabled', true,
    'allowed_periods', '[86400,604800,2678400]'::jsonb,
    'allow_custom', true)
  where not exists (select 1 from public.app_config
                    where key = 'auto_delete')
  limit 1;
$$;

create or replace function public.flash_auto_delete_period_allowed(p_period integer)
returns boolean language plpgsql stable security definer
set search_path to 'public' as $$
declare v_cfg jsonb := public.flash_auto_delete_config();
begin
  if p_period is null or p_period < 0 then return false; end if;
  if p_period = 0 then return true; end if;  -- off is always allowed
  if not coalesce((v_cfg ->> 'enabled')::boolean, true) then
    return false;
  end if;
  if exists (select 1
             from jsonb_array_elements_text(
                    coalesce(v_cfg -> 'allowed_periods', '[]'::jsonb)) e
             where e::integer = p_period) then
    return true;
  end if;
  -- Original custom-time picker: any period from 1 minute to 1 year
  -- when the admin left custom times enabled.
  return coalesce((v_cfg ->> 'allow_custom')::boolean, true)
         and p_period between 60 and 31536000;
end $$;

-- ---------- per-account default ----------
create table if not exists public.user_auto_delete (
  user_id uuid primary key references public.profiles(id) on delete cascade,
  default_ttl_period integer not null default 0
    check (default_ttl_period >= 0),
  updated_at timestamptz not null default now()
);
alter table public.user_auto_delete enable row level security;
drop policy if exists user_auto_delete_read_own on public.user_auto_delete;
create policy user_auto_delete_read_own on public.user_auto_delete
  for select using (user_id = auth.uid() or public.is_owner_or_admin());
-- No direct insert/update/delete policies: writes go through
-- flash_set_default_ttl so config validation cannot be bypassed.

create or replace function public.flash_get_default_ttl()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_cfg jsonb := public.flash_auto_delete_config();
        v_period integer := 0;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  select default_ttl_period into v_period
    from public.user_auto_delete where user_id = auth.uid();
  v_period := coalesce(v_period, 0);
  -- Feature off platform-wide: the original screen shows Off; the
  -- stored choice is kept and returns when the admin re-enables.
  if not coalesce((v_cfg ->> 'enabled')::boolean, true) then
    v_period := 0;
  end if;
  return jsonb_build_object('period', v_period, 'config', v_cfg);
end $$;

create or replace function public.flash_set_default_ttl(p_period integer)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_cfg jsonb := public.flash_auto_delete_config();
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  if p_period is null or p_period < 0 then
    raise exception 'AUTO_DELETE_PERIOD_INVALID';
  end if;
  if p_period > 0
     and not coalesce((v_cfg ->> 'enabled')::boolean, true) then
    raise exception 'AUTO_DELETE_DISABLED';
  end if;
  if not public.flash_auto_delete_period_allowed(p_period) then
    raise exception 'AUTO_DELETE_PERIOD_NOT_ALLOWED';
  end if;
  insert into public.user_auto_delete(user_id, default_ttl_period, updated_at)
  values (auth.uid(), p_period, now())
  on conflict (user_id) do update
    set default_ttl_period = excluded.default_ttl_period,
        updated_at = now();
  return jsonb_build_object('period', p_period, 'config', v_cfg);
end $$;

-- Effective default for a chat the given user is starting now.
create or replace function public.flash_effective_default_ttl(p_user uuid)
returns integer language plpgsql stable security definer
set search_path to 'public' as $$
declare v_period integer := 0;
begin
  select default_ttl_period into v_period
    from public.user_auto_delete where user_id = p_user;
  v_period := coalesce(v_period, 0);
  if v_period > 0
     and not public.flash_auto_delete_period_allowed(v_period) then
    return 0;
  end if;
  return v_period;
end $$;

-- ---------- message expiry columns ----------
alter table public.messages
  add column if not exists history_ttl_period integer,
  add column if not exists expire_at timestamptz;
create index if not exists messages_expire_at_idx
  on public.messages(expire_at) where expire_at is not null;

-- Backfill: chats that already carry an explicit timer (set from
-- the per-chat surface before enforcement existed) get their
-- history stamped from each message's send time.
update public.messages m
   set history_ttl_period = c.ttl_period,
       expire_at = m.created_at + make_interval(secs => c.ttl_period)
  from public.chats c
 where c.id = m.chat_id
   and coalesce(c.ttl_period, 0) > 0
   and m.expire_at is null
   and m.deleted_at is null
   and coalesce(m.kind, '') <> 'service';

create or replace function public.flash_stamp_message_expiry()
returns trigger language plpgsql security definer
set search_path to 'public' as $$
declare
  v_period integer := 0;
  v_base timestamptz;
  v_expire timestamptz;
begin
  if coalesce(new.kind, '') = 'service' then
    return new;
  end if;
  select coalesce(ttl_period, 0) into v_period
    from public.chats where id = new.chat_id;
  if v_period > 0
     and not coalesce(
           (public.flash_auto_delete_config() ->> 'enabled')::boolean,
           true) then
    v_period := 0;  -- feature off: no new stamps
  end if;
  v_base := coalesce(new.created_at, now());
  if new.scheduled_at is not null and new.scheduled_at > v_base
     and new.scheduled_at < timestamptz '2038-01-01' then
    v_base := new.scheduled_at;  -- counts from the actual send time
  end if;
  if v_period > 0 then
    new.history_ttl_period := v_period;
    v_expire := v_base + make_interval(secs => v_period);
  end if;
  if coalesce(new.ttl_seconds, 0) > 0 then
    v_expire := least(coalesce(v_expire, 'infinity'::timestamptz),
                      v_base + make_interval(secs => new.ttl_seconds));
  end if;
  if v_expire is not null and v_expire <> 'infinity'::timestamptz then
    new.expire_at := v_expire;
  end if;
  return new;
end $$;

drop trigger if exists trg_flash_stamp_message_expiry on public.messages;
create trigger trg_flash_stamp_message_expiry
  before insert on public.messages
  for each row execute function public.flash_stamp_message_expiry();

-- Direct PostgREST writes to chats.ttl_period must obey the same
-- admin config as the RPCs (turning off always allowed).
create or replace function public.flash_guard_chat_ttl()
returns trigger language plpgsql security definer
set search_path to 'public' as $$
begin
  if coalesce(new.ttl_period, 0) > 0
     and coalesce(new.ttl_period, 0)
         is distinct from coalesce(old.ttl_period, 0)
     and not public.flash_auto_delete_period_allowed(new.ttl_period) then
    raise exception 'AUTO_DELETE_PERIOD_NOT_ALLOWED';
  end if;
  return new;
end $$;

drop trigger if exists trg_flash_guard_chat_ttl on public.chats;
create trigger trg_flash_guard_chat_ttl
  before update of ttl_period on public.chats
  for each row execute function public.flash_guard_chat_ttl();

-- ---------- hard purge ----------
create or replace function public.flash_purge_expired_messages(
  p_chat uuid default null, p_limit integer default 500)
returns integer language plpgsql security definer
set search_path to 'public' as $$
declare v_ids uuid[]; v_count integer := 0;
begin
  select array_agg(id) into v_ids from (
    select id from public.messages
     where expire_at is not null and expire_at <= now()
       and (p_chat is null or chat_id = p_chat)
     order by expire_at
     limit greatest(1, least(coalesce(p_limit, 500), 5000))
  ) due;
  if v_ids is null then return 0; end if;
  -- Supabase storage protect_delete() blocks direct object deletes
  -- unless this transaction-local setting is on (verified live:
  -- without it every purge of a media message failed in cron).
  perform set_config('storage.allow_delete_query', 'true', true);
  -- Remove stored media first (message row cascade only drops the
  -- attachment rows, not the storage objects).
  delete from storage.objects o
   using public.messages m
   where m.id = any(v_ids)
     and o.bucket_id = coalesce(m.media ->> 'bucket', 'media')
     and o.name = m.media ->> 'path'
     and coalesce(m.media ->> 'path', '') <> '';
  delete from storage.objects o
   using public.messages m
   where m.id = any(v_ids)
     and o.bucket_id = coalesce(m.media ->> 'thumb_bucket',
                                m.media ->> 'bucket', 'media')
     and o.name = m.media ->> 'thumb_path'
     and coalesce(m.media ->> 'thumb_path', '') <> '';
  delete from storage.objects o
   using public.message_attachments a
   where a.message_id = any(v_ids)
     and o.bucket_id = a.bucket and o.name = a.path;
  delete from public.messages where id = any(v_ids);
  get diagnostics v_count = row_count;
  return v_count;
end $$;
revoke all on function public.flash_purge_expired_messages(uuid, integer)
  from public, anon, authenticated;

-- ---------- read-path enforcement ----------
-- RLS: expired rows are invisible to every direct read (history
-- selects, global/in-chat search, shared media) even before the
-- cron purge lands.
drop policy if exists messages_read on public.messages;
create policy messages_read on public.messages for select using (
  (expire_at is null or expire_at > now())
  and ((scheduled_at is null) or (scheduled_at <= now())
       or (sender_id = auth.uid()) or public.is_owner())
  and ((sender_id = auth.uid()) or public.is_chat_member(chat_id)
       or public.is_owner()
       or exists (select 1 from public.chats c
                   where c.id = messages.chat_id and c.is_public
                     and c.type = 'channel')
       or (public.is_owner_or_admin() and exists (
             select 1 from public.reports r
              where r.target_message_id = messages.id)))
  and not exists (select 1 from public.message_deletions md
                   where md.message_id = messages.id
                     and md.user_id = auth.uid())
);

drop policy if exists attachments_read on public.message_attachments;
create policy attachments_read on public.message_attachments
  for select using (
    public.can_read_chat(chat_id)
    and not exists (select 1 from public.messages m
                     where m.id = message_attachments.message_id
                       and m.expire_at is not null
                       and m.expire_at <= now()));

-- Definer read RPCs bypass RLS, so each is wrapped: the original
-- body moves to <name>_ad_impl and a volatile wrapper purges
-- expired rows first, then delegates. An expired message can
-- therefore never appear in the dialog preview, history page or
-- media counts, and the purge itself fires the realtime DELETE.
-- Idempotent: a re-run sees the wrapper and leaves it alone. If a
-- later migration redefines one of these RPCs directly, it must
-- re-apply this wrapper (or call the purge) to keep enforcement.
do $$
declare
  v_spec text[];
begin
  foreach v_spec slice 1 in array array[
    array['get_dialogs_full', '', ''],
    array['flash_chat_history',
          'p_chat uuid, p_before_seq bigint, p_limit integer',
          'p_chat, p_before_seq, p_limit'],
    array['flash_history_page',
          'p_chat uuid, p_offset_seq bigint, p_add_offset integer, '
          || 'p_limit integer, p_min_seq bigint, p_max_seq bigint',
          'p_chat, p_offset_seq, p_add_offset, p_limit, '
          || 'p_min_seq, p_max_seq'],
    array['flash_chat_media_counts', 'p_chat uuid', 'p_chat']
  ] loop
    if exists (select 1 from pg_proc pr
                join pg_namespace ns on ns.oid = pr.pronamespace
               where ns.nspname = 'public'
                 and pr.proname = v_spec[1] || '_ad_impl') then
      continue;
    end if;
    if not exists (select 1 from pg_proc pr
                    join pg_namespace ns on ns.oid = pr.pronamespace
                   where ns.nspname = 'public'
                     and pr.proname = v_spec[1]) then
      raise notice 'auto-delete: % not found, skipped', v_spec[1];
      continue;
    end if;
    execute format('alter function public.%I(%s) rename to %I',
                   v_spec[1], v_spec[2], v_spec[1] || '_ad_impl');
    execute format(
      'create function public.%I(%s) returns jsonb '
      || 'language plpgsql security definer '
      || 'set search_path to ''public'' as $w$ '
      || 'begin '
      || 'perform public.flash_purge_expired_messages(null, 500); '
      || 'return public.%I(%s); '
      || 'end $w$',
      v_spec[1], v_spec[2], v_spec[1] || '_ad_impl', v_spec[3]);
    execute format(
      'revoke all on function public.%I(%s) from public, anon',
      v_spec[1], v_spec[2]);
    execute format(
      'grant execute on function public.%I(%s) '
      || 'to authenticated, service_role',
      v_spec[1], v_spec[2]);
    execute format(
      'revoke all on function public.%I(%s) '
      || 'from public, anon, authenticated',
      v_spec[1] || '_ad_impl', v_spec[2]);
  end loop;
end $$;

-- ---------- per-chat override ----------
create or replace function public.flash_set_chat_ttl(
  p_chat uuid, p_period integer)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_chat public.chats;
  v_msg public.messages;
  v_old integer;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  if p_period is null or p_period < 0 then
    raise exception 'AUTO_DELETE_PERIOD_INVALID';
  end if;
  select * into v_chat from public.chats where id = p_chat;
  if v_chat.id is null then raise exception 'chat not found'; end if;
  if v_chat.type = 'direct' then
    if not public.is_chat_member(p_chat) then
      raise exception 'CHAT_ADMIN_REQUIRED';
    end if;
  elsif not public.can_change_chat_info(p_chat) then
    raise exception 'CHAT_ADMIN_REQUIRED';
  end if;
  if p_period > 0 then
    if not coalesce(
         (public.flash_auto_delete_config() ->> 'enabled')::boolean,
         true) then
      raise exception 'AUTO_DELETE_DISABLED';
    end if;
    if not public.flash_auto_delete_period_allowed(p_period) then
      raise exception 'AUTO_DELETE_PERIOD_NOT_ALLOWED';
    end if;
  end if;
  v_old := coalesce(v_chat.ttl_period, 0);
  update public.chats
     set ttl_period = nullif(p_period, 0), updated_at = now()
   where id = p_chat
   returning * into v_chat;
  if v_old <> p_period then
    insert into public.messages(chat_id, sender_id, text, kind, media)
    values (p_chat, auth.uid(), '', 'service',
            jsonb_build_object('type', 'set_messages_ttl',
                               'period', p_period))
    returning * into v_msg;
  end if;
  return jsonb_build_object(
    'ttl_period', p_period,
    'chat', to_jsonb(v_chat),
    'message', case when v_msg.id is null then null
                    else to_jsonb(v_msg) end);
end $$;

-- ---------- apply default to new chats ----------
create or replace function public.create_direct_chat(p_other uuid)
returns uuid language plpgsql security definer
set search_path to 'public' as $$
declare v_chat uuid; v_ttl integer;
begin
  if auth.uid() is null or p_other is null then
    raise exception 'invalid direct chat peer';
  end if;
  perform pg_advisory_xact_lock(hashtextextended(
    'direct:' || least(auth.uid()::text, p_other::text)
              || ':' || greatest(auth.uid()::text, p_other::text), 0));
  if p_other = auth.uid() then
    select c.id into v_chat from public.chats c
     where c.type = 'direct'
       and c.bot_id is null
       and exists (select 1 from public.chat_members m
                    where m.chat_id = c.id and m.user_id = auth.uid())
       and not exists (select 1 from public.chat_members m
                        where m.chat_id = c.id
                          and m.user_id <> auth.uid())
     order by c.created_at asc
     limit 1;
    if v_chat is not null then return v_chat; end if;
    v_ttl := public.flash_effective_default_ttl(auth.uid());
    insert into public.chats(type, owner_id, ttl_period)
    values ('direct', auth.uid(), nullif(v_ttl, 0))
      returning id into v_chat;
    insert into public.chat_members(chat_id, user_id, role)
      values (v_chat, auth.uid(), 'member');
    if v_ttl > 0 then
      insert into public.messages(chat_id, sender_id, text, kind, media)
      values (v_chat, auth.uid(), '', 'service',
              jsonb_build_object('type', 'set_messages_ttl',
                                 'period', v_ttl,
                                 'auto_setting_from', auth.uid()));
    end if;
    return v_chat;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = p_other and blocked_id = auth.uid()) then
    raise exception 'blocked';
  end if;
  select c.id into v_chat from public.chats c
   where c.type = 'direct'
     and c.bot_id is null
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = auth.uid())
     and exists (select 1 from public.chat_members m
                  where m.chat_id = c.id and m.user_id = p_other)
   order by c.created_at asc
   limit 1;
  if v_chat is not null then return v_chat; end if;
  -- Brand-new direct chat started by this user: their default
  -- auto-delete period applies automatically (existing chats above
  -- return untouched).
  v_ttl := public.flash_effective_default_ttl(auth.uid());
  insert into public.chats(type, owner_id, ttl_period)
  values ('direct', auth.uid(), nullif(v_ttl, 0))
    returning id into v_chat;
  insert into public.chat_members(chat_id, user_id, role) values
    (v_chat, auth.uid(), 'member'), (v_chat, p_other, 'member');
  if v_ttl > 0 then
    insert into public.messages(chat_id, sender_id, text, kind, media)
    values (v_chat, auth.uid(), '', 'service',
            jsonb_build_object('type', 'set_messages_ttl',
                               'period', v_ttl,
                               'auto_setting_from', auth.uid()));
  end if;
  return v_chat;
end $$;

create or replace function public.create_chat_with_members(
  p_type text, p_title text, p_about text default ''::text,
  p_username text default null::text, p_is_public boolean default false,
  p_members uuid[] default '{}'::uuid[],
  p_ttl_period integer default null::integer)
returns chats language plpgsql security definer
set search_path to 'public' as $$
declare v_chat public.chats; v_member uuid; v_ttl integer;
begin
  if auth.uid() is null then raise exception 'not authenticated'; end if;
  if p_type not in ('group','channel','megagroup','forum') then
    raise exception 'chat_type_invalid';
  end if;
  if exists(select 1 from public.profiles
             where id = auth.uid() and is_banned) then
    raise exception 'banned';
  end if;
  if p_ttl_period is not null then
    if coalesce(p_ttl_period, 0) > 0
       and not public.flash_auto_delete_period_allowed(p_ttl_period) then
      raise exception 'AUTO_DELETE_PERIOD_NOT_ALLOWED';
    end if;
    v_ttl := nullif(p_ttl_period, 0);
  elsif p_type in ('group','megagroup','forum') then
    -- New group started by this user inherits their default;
    -- channels never do, as upstream.
    v_ttl := nullif(public.flash_effective_default_ttl(auth.uid()), 0);
  end if;
  insert into public.chats(type,title,description,username,is_public,
                           owner_id,ttl_period)
  values(p_type,
         coalesce(nullif(btrim(p_title),''),'Chat'),
         coalesce(p_about,''),
         nullif(p_username,''), coalesce(p_is_public,false),
         auth.uid(), v_ttl)
  returning * into v_chat;
  insert into public.chat_members(chat_id,user_id,role)
  values(v_chat.id,auth.uid(),'owner') on conflict do nothing;
  if p_members is not null then
    foreach v_member in array p_members loop
      if v_member <> auth.uid()
         and exists(select 1 from public.profiles where id = v_member) then
        insert into public.chat_members(chat_id,user_id,role)
        values(v_chat.id,v_member,
               case when p_type = 'channel' then 'subscriber'
                    else 'member' end)
        on conflict do nothing;
      end if;
    end loop;
  end if;
  if coalesce(v_ttl, 0) > 0 and p_ttl_period is null then
    insert into public.messages(chat_id, sender_id, text, kind, media)
    values (v_chat.id, auth.uid(), '', 'service',
            jsonb_build_object('type', 'set_messages_ttl',
                               'period', v_ttl,
                               'auto_setting_from', auth.uid()));
  end if;
  return v_chat;
end $$;

-- ---------- platform admin control ----------
create or replace function public.admin_set_auto_delete_config(
  p_enabled boolean, p_allowed_periods integer[],
  p_allow_custom boolean)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_old jsonb := public.flash_auto_delete_config();
  v_periods jsonb;
  v_new jsonb;
  v_p integer;
begin
  perform public.admin_assert();
  if p_allowed_periods is not null then
    foreach v_p in array p_allowed_periods loop
      if v_p is null or v_p < 60 or v_p > 31536000 then
        raise exception 'AUTO_DELETE_PERIOD_INVALID';
      end if;
    end loop;
  end if;
  select coalesce(jsonb_agg(distinct p order by p), '[]'::jsonb)
    into v_periods
    from unnest(coalesce(p_allowed_periods, '{}'::integer[])) p;
  v_new := jsonb_build_object(
    'enabled', coalesce(p_enabled, true),
    'allowed_periods', v_periods,
    'allow_custom', coalesce(p_allow_custom, true));
  insert into public.app_config(key, value, updated_at)
  values ('auto_delete', v_new, now())
  on conflict (key) do update
    set value = excluded.value, updated_at = now();
  perform public.admin_audit('set_auto_delete_config', 'app_config',
    'auto_delete',
    jsonb_build_object('old', v_old, 'new', v_new));
  return v_new;
end $$;

create or replace function public.admin_auto_delete_overview()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  perform public.admin_assert();
  return jsonb_build_object(
    'config', public.flash_auto_delete_config(),
    'users_with_default', (select count(*) from public.user_auto_delete
                            where default_ttl_period > 0),
    'chats_with_timer', (select count(*) from public.chats
                          where coalesce(ttl_period, 0) > 0),
    'messages_pending_expiry', (select count(*) from public.messages
                                 where expire_at is not null
                                   and expire_at > now()));
end $$;

-- ---------- cron purge ----------
do $$
begin
  begin
    create extension if not exists pg_cron;
  exception when others then
    raise notice 'auto-delete: pg_cron unavailable: %', sqlerrm;
  end;
  if exists (select 1 from pg_extension where extname = 'pg_cron') then
    perform cron.unschedule(jobid) from cron.job
     where jobname = 'flash-auto-delete-purge';
    perform cron.schedule('flash-auto-delete-purge', '* * * * *',
      'select public.flash_purge_expired_messages(null, 1000)');
  end if;
end $$;
