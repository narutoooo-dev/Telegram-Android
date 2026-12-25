-- Login alert + real device sessions (2026-12-25)
-- Original Telegram behaviour on our own server:
--  * a fresh sign-in on another device posts a service message in the
--    official chat (realtime + push), naming device/platform/time and
--    the device timezone (never a fake location, never phone/code/token);
--  * the first device is NOT signed out;
--  * Settings > Devices lists real sessions and can terminate one or
--    all other sessions (auth session + refresh tokens deleted).
-- Alert dedupe: one alert per (user, auth session), only when the auth
-- session was minted recently (fresh login, not an app update over an
-- old session) and another active session already exists.

create sequence if not exists public.user_sessions_hash_seq;

create table if not exists public.user_sessions (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  auth_session_id uuid not null,
  device_key_hash text,
  device_model text,
  manufacturer text,
  platform text,
  system_version text,
  app_name text,
  app_version text,
  package_name text,
  timezone text,
  locale text,
  hash bigint not null default nextval('public.user_sessions_hash_seq'),
  confirmed boolean not null default true,
  created_at timestamptz not null default now(),
  last_active_at timestamptz not null default now(),
  revoked_at timestamptz,
  alert_message_id uuid references public.messages(id) on delete set null,
  alert_chat_id uuid references public.chats(id) on delete set null,
  unique (user_id, auth_session_id),
  unique (user_id, hash)
);
create index if not exists user_sessions_user_active_idx
  on public.user_sessions (user_id, last_active_at desc)
  where revoked_at is null;

create table if not exists public.login_audit_log (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  user_session_id uuid references public.user_sessions(id) on delete set null,
  event text not null,
  device_model text,
  platform text,
  created_at timestamptz not null default now()
);
create index if not exists login_audit_log_user_idx
  on public.login_audit_log (user_id, created_at desc);

alter table public.user_sessions enable row level security;
alter table public.login_audit_log enable row level security;
drop policy if exists user_sessions_select_own on public.user_sessions;
create policy user_sessions_select_own on public.user_sessions
  for select to authenticated using (user_id = auth.uid());
drop policy if exists login_audit_log_select_own on public.login_audit_log;
create policy login_audit_log_select_own on public.login_audit_log
  for select to authenticated using (user_id = auth.uid());
grant select on public.user_sessions to authenticated;
grant select on public.login_audit_log to authenticated;

-- Push tokens learn which install they belong to (hash only), so a
-- login alert push can skip the device that just signed in and a
-- terminated session stops receiving pushes.
alter table public.device_tokens
  add column if not exists device_key_hash text;

-- Official service chat identity (original "Telegram" service chat,
-- our branding). Not is_system: BotFather handling is username-bound
-- below so replies here never trigger BotFather.
alter table public.bots drop constraint if exists bots_username_check;
alter table public.bots add constraint bots_username_check check (
  username = any (array['botfather','gif','flashmessenger'])
  or username ~ '^[a-z][a-z0-9_]{3,28}bot$');
insert into public.bots (username, display_name, description, is_active,
    is_verified, is_official, is_system, numeric_id)
select 'flashmessenger', 'Flash Messenger',
  'Official service notifications from Flash Messenger.',
  true, true, true, false,
  (select coalesce(max(numeric_id), 0) + 1 from public.bots)
where not exists (select 1 from public.bots where username = 'flashmessenger');

-- BotFather trigger: only the botfather bot, not every system bot.
create or replace function public.botfather_on_message()
returns trigger language plpgsql security definer
set search_path to 'public'
as $function$
declare v_bf_id uuid;
begin if new.scheduled_at is not null and new.scheduled_at > now() then return new; end if;
  if new.sender_id is null or new.sender_bot_id is not null
     or new.deleted_at is not null or new.scheduled_at is not null then
    return new;
  end if;
  select b.id into v_bf_id from public.bots b
    join public.chats c on c.bot_id = b.id
   where c.id = new.chat_id and b.username = 'botfather';
  if v_bf_id is null then return new; end if;
  begin
    perform public.botfather_handle_for(new.sender_id, new.chat_id, new.id,
      new.text, new.kind, coalesce(new.media, '{}'::jsonb));
  exception when others then
    begin
      perform public.botfather_send(new.chat_id, v_bf_id,
        'Sorry, something went wrong. Please try again or send /cancel.');
    exception when others then null;
    end;
  end;
  return new;
end $function$;

create or replace function public.flash_current_auth_session()
returns uuid language sql stable
as $$ select nullif(current_setting('request.jwt.claims', true)::jsonb
        ->> 'session_id', '')::uuid $$;

create or replace function public.flash_official_chat(p_user uuid)
returns uuid language plpgsql security definer
set search_path to 'public'
as $$
declare v_bot uuid; v_chat uuid;
begin
  select id into v_bot from public.bots where username = 'flashmessenger';
  if v_bot is null then return null; end if;
  select c.id into v_chat from public.chats c
    join public.chat_members m on m.chat_id = c.id and m.user_id = p_user
   where c.bot_id = v_bot and c.type = 'direct'
   order by c.created_at limit 1;
  if v_chat is not null then return v_chat; end if;
  insert into public.chats (type, title, is_public, owner_id, bot_id)
  values ('direct', 'Flash Messenger', false, p_user, v_bot)
  returning id into v_chat;
  insert into public.chat_members (chat_id, user_id, role)
  values (v_chat, p_user, 'member')
  on conflict do nothing;
  return v_chat;
end $$;
revoke all on function public.flash_official_chat(uuid) from public, anon, authenticated;

create or replace function public.register_my_session(
  p_device_key_hash text default null,
  p_device_model text default null,
  p_manufacturer text default null,
  p_platform text default null,
  p_system_version text default null,
  p_app_name text default null,
  p_app_version text default null,
  p_package_name text default null,
  p_timezone text default null,
  p_locale text default null)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_uid uuid := auth.uid();
  v_sid uuid := public.flash_current_auth_session();
  v_row public.user_sessions%rowtype;
  v_is_new boolean := false;
  v_auth_created timestamptz;
  v_other_active boolean := false;
  v_chat uuid; v_msg uuid; v_bot uuid; v_text text; v_when text;
begin
  if v_uid is null then raise exception 'not_authenticated'; end if;
  if v_sid is null then
    return jsonb_build_object('ok', false, 'reason', 'no_session_claim');
  end if;

  select * into v_row from public.user_sessions
   where user_id = v_uid and auth_session_id = v_sid;
  if found then
    if v_row.revoked_at is not null then
      return jsonb_build_object('ok', true, 'revoked', true,
        'hash', v_row.hash);
    end if;
    update public.user_sessions set
      last_active_at = now(),
      device_key_hash = coalesce(p_device_key_hash, device_key_hash),
      device_model = coalesce(nullif(p_device_model,''), device_model),
      manufacturer = coalesce(nullif(p_manufacturer,''), manufacturer),
      platform = coalesce(nullif(p_platform,''), platform),
      system_version = coalesce(nullif(p_system_version,''), system_version),
      app_name = coalesce(nullif(p_app_name,''), app_name),
      app_version = coalesce(nullif(p_app_version,''), app_version),
      package_name = coalesce(nullif(p_package_name,''), package_name),
      timezone = coalesce(nullif(p_timezone,''), timezone),
      locale = coalesce(nullif(p_locale,''), locale)
     where id = v_row.id returning * into v_row;
    return jsonb_build_object('ok', true, 'is_new', false,
      'revoked', false, 'hash', v_row.hash,
      'alert_message_id', v_row.alert_message_id,
      'alert_chat_id', v_row.alert_chat_id);
  end if;

  insert into public.user_sessions (user_id, auth_session_id,
      device_key_hash, device_model, manufacturer, platform,
      system_version, app_name, app_version, package_name, timezone, locale)
  values (v_uid, v_sid, p_device_key_hash,
      nullif(left(coalesce(p_device_model,''),120),''),
      nullif(left(coalesce(p_manufacturer,''),80),''),
      nullif(left(coalesce(p_platform,''),40),''),
      nullif(left(coalesce(p_system_version,''),40),''),
      nullif(left(coalesce(p_app_name,''),80),''),
      nullif(left(coalesce(p_app_version,''),40),''),
      nullif(left(coalesce(p_package_name,''),120),''),
      nullif(left(coalesce(p_timezone,''),80),''),
      nullif(left(coalesce(p_locale,''),20),''))
  returning * into v_row;
  v_is_new := true;

  insert into public.login_audit_log (user_id, user_session_id, event,
      device_model, platform)
  values (v_uid, v_row.id, 'session_registered',
      v_row.device_model, v_row.platform);

  -- Fresh login only: an app update re-registering an old auth session
  -- must not raise a false "new login" warning.
  select created_at into v_auth_created from auth.sessions
   where id = v_sid and user_id = v_uid;
  if v_auth_created is null or v_auth_created < now() - interval '30 minutes' then
    return jsonb_build_object('ok', true, 'is_new', true,
      'revoked', false, 'hash', v_row.hash, 'alert', false);
  end if;

  select exists (
    select 1 from public.user_sessions s
     where s.user_id = v_uid and s.id <> v_row.id
       and s.revoked_at is null
       and s.last_active_at > now() - interval '180 days'
  ) or exists (
    select 1 from auth.sessions a
     where a.user_id = v_uid and a.id <> v_sid
       and a.created_at < v_auth_created
       and coalesce(a.refreshed_at, a.created_at) > now() - interval '180 days'
       and (a.not_after is null or a.not_after > now())
  ) into v_other_active;

  if not v_other_active then
    return jsonb_build_object('ok', true, 'is_new', true,
      'revoked', false, 'hash', v_row.hash, 'alert', false);
  end if;

  v_chat := public.flash_official_chat(v_uid);
  select id into v_bot from public.bots where username = 'flashmessenger';
  if v_chat is null or v_bot is null then
    return jsonb_build_object('ok', true, 'is_new', true,
      'revoked', false, 'hash', v_row.hash, 'alert', false);
  end if;

  v_when := to_char(now() at time zone coalesce(nullif(p_timezone,''),
      'Africa/Cairo'), 'YYYY-MM-DD HH24:MI');
  if coalesce(p_locale,'') like 'ar%' then
    v_text := 'تم تسجيل دخول جديد إلى حسابك من جهاز آخر.' || chr(10) || chr(10)
      || 'الجهاز: ' || coalesce(v_row.device_model, 'جهاز غير معروف')
      || case when v_row.platform is not null
           then ' (' || v_row.platform
             || case when v_row.system_version is not null
                  then ' ' || v_row.system_version else '' end || ')'
           else '' end || chr(10)
      || 'التطبيق: ' || coalesce(v_row.app_name, 'Flash Messenger') || chr(10)
      || 'الوقت: ' || v_when
      || case when v_row.timezone is not null
           then ' (' || v_row.timezone || ')' else '' end || chr(10) || chr(10)
      || 'إذا كنت أنت من سجّل الدخول، فلا حاجة إلى أي إجراء. '
      || 'وإذا لم تكن أنت، فأنهِ هذه الجلسة فورًا من الإعدادات ← الأجهزة، '
      || 'ثم غيّر وسيلة الدخول إلى حسابك.';
  else
    v_text := 'A new login to your account was detected from another device.'
      || chr(10) || chr(10)
      || 'Device: ' || coalesce(v_row.device_model, 'Unknown device')
      || case when v_row.platform is not null
           then ' (' || v_row.platform
             || case when v_row.system_version is not null
                  then ' ' || v_row.system_version else '' end || ')'
           else '' end || chr(10)
      || 'App: ' || coalesce(v_row.app_name, 'Flash Messenger') || chr(10)
      || 'Time: ' || v_when
      || case when v_row.timezone is not null
           then ' (' || v_row.timezone || ')' else '' end || chr(10) || chr(10)
      || 'If this was you, no action is needed. If this was not you, '
      || 'terminate this session immediately in Settings > Devices.';
  end if;

  insert into public.messages (chat_id, sender_id, sender_bot_id, text,
      kind, media)
  values (v_chat, null, v_bot, v_text, 'text',
      jsonb_build_object('flash_kind', 'login_alert',
        'session_hash', v_row.hash))
  returning id into v_msg;

  update public.user_sessions
     set alert_message_id = v_msg, alert_chat_id = v_chat
   where id = v_row.id;
  insert into public.login_audit_log (user_id, user_session_id, event,
      device_model, platform)
  values (v_uid, v_row.id, 'login_alert_sent',
      v_row.device_model, v_row.platform);

  return jsonb_build_object('ok', true, 'is_new', true, 'revoked', false,
    'hash', v_row.hash, 'alert', true,
    'alert_message_id', v_msg, 'alert_chat_id', v_chat);
end $$;

create or replace function public.list_my_sessions()
returns jsonb language plpgsql security definer
set search_path to 'public'
as $$
declare v_uid uuid := auth.uid(); v_sid uuid := public.flash_current_auth_session();
begin
  if v_uid is null then raise exception 'not_authenticated'; end if;
  return coalesce((
    select jsonb_agg(row order by (row->>'current')::boolean desc,
             (row->>'date_active')::bigint desc)
    from (
      select jsonb_build_object(
        'hash', s.hash,
        'current', s.auth_session_id = v_sid,
        'device_model', coalesce(s.device_model, 'Unknown device'),
        'platform', coalesce(s.platform, 'Android'),
        'system_version', coalesce(s.system_version, ''),
        'app_name', coalesce(s.app_name, 'Flash Messenger'),
        'app_version', coalesce(s.app_version, ''),
        'date_created', extract(epoch from s.created_at)::bigint,
        'date_active', extract(epoch from s.last_active_at)::bigint,
        'timezone', coalesce(s.timezone, ''),
        'confirmed', s.confirmed,
        'registered', true) as row
      from public.user_sessions s
      where s.user_id = v_uid and s.revoked_at is null
      union all
      -- Auth sessions from builds that never registered a device row
      -- still appear (and can be terminated) instead of hiding.
      select jsonb_build_object(
        'hash', (hashtext(a.id::text)::bigint & 9223372036854775807),
        'current', a.id = v_sid,
        'device_model', 'Unknown device',
        'platform', case when coalesce(a.user_agent,'') ilike '%android%'
                      then 'Android' else '' end,
        'system_version', '',
        'app_name', 'Flash Messenger',
        'app_version', '',
        'date_created', extract(epoch from a.created_at)::bigint,
        'date_active', extract(epoch from
          coalesce(a.refreshed_at, a.created_at))::bigint,
        'timezone', '',
        'confirmed', true,
        'registered', false)
      from auth.sessions a
      where a.user_id = v_uid
        and coalesce(a.refreshed_at, a.created_at) > now() - interval '180 days'
        and (a.not_after is null or a.not_after > now())
        and not exists (select 1 from public.user_sessions s
                         where s.user_id = v_uid
                           and s.auth_session_id = a.id)
    ) rows
  ), '[]'::jsonb);
end $$;

create or replace function public.revoke_my_session(p_hash bigint)
returns jsonb language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_uid uuid := auth.uid(); v_sid uuid := public.flash_current_auth_session();
  v_row public.user_sessions%rowtype; v_auth uuid;
begin
  if v_uid is null then raise exception 'not_authenticated'; end if;
  select * into v_row from public.user_sessions
   where user_id = v_uid and hash = p_hash and revoked_at is null;
  if found then
    if v_row.auth_session_id = v_sid then
      return jsonb_build_object('ok', false, 'reason', 'current_session');
    end if;
    update public.user_sessions set revoked_at = now() where id = v_row.id;
    delete from auth.refresh_tokens where session_id = v_row.auth_session_id;
    delete from auth.sessions where id = v_row.auth_session_id
      and user_id = v_uid;
    if v_row.device_key_hash is not null then
      delete from public.device_tokens
       where user_id = v_uid and device_key_hash = v_row.device_key_hash;
    end if;
    insert into public.login_audit_log (user_id, user_session_id, event,
        device_model, platform)
    values (v_uid, v_row.id, 'session_revoked',
        v_row.device_model, v_row.platform);
    return jsonb_build_object('ok', true, 'revoked', 1);
  end if;
  select a.id into v_auth from auth.sessions a
   where a.user_id = v_uid and a.id <> v_sid
     and (hashtext(a.id::text)::bigint & 9223372036854775807) = p_hash;
  if v_auth is null then
    return jsonb_build_object('ok', false, 'reason', 'not_found');
  end if;
  delete from auth.refresh_tokens where session_id = v_auth;
  delete from auth.sessions where id = v_auth and user_id = v_uid;
  insert into public.login_audit_log (user_id, event)
  values (v_uid, 'session_revoked_unregistered');
  return jsonb_build_object('ok', true, 'revoked', 1);
end $$;

create or replace function public.revoke_other_sessions()
returns jsonb language plpgsql security definer
set search_path to 'public'
as $$
declare
  v_uid uuid := auth.uid(); v_sid uuid := public.flash_current_auth_session();
  v_count int := 0; v_auth_count int := 0; v_device_key text;
begin
  if v_uid is null then raise exception 'not_authenticated'; end if;
  if v_sid is null then
    return jsonb_build_object('ok', false, 'reason', 'no_session_claim');
  end if;
  select device_key_hash into v_device_key from public.user_sessions
   where user_id = v_uid and auth_session_id = v_sid;
  with gone as (
    update public.user_sessions set revoked_at = now()
     where user_id = v_uid and auth_session_id <> v_sid
       and revoked_at is null
    returning id, auth_session_id, device_key_hash, device_model, platform)
  insert into public.login_audit_log (user_id, user_session_id, event,
      device_model, platform)
  select v_uid, id, 'session_revoked', device_model, platform from gone;
  get diagnostics v_count = row_count;
  delete from auth.refresh_tokens
   where user_id = v_uid::text and session_id is distinct from v_sid;
  delete from auth.sessions where user_id = v_uid and id <> v_sid;
  get diagnostics v_auth_count = row_count;
  if v_device_key is not null then
    delete from public.device_tokens
     where user_id = v_uid
       and device_key_hash is distinct from v_device_key;
  end if;
  insert into public.login_audit_log (user_id, event)
  values (v_uid, 'other_sessions_revoked');
  return jsonb_build_object('ok', true, 'revoked', v_count,
    'auth_sessions_revoked', v_auth_count);
end $$;

revoke all on function public.register_my_session(text,text,text,text,text,text,text,text,text,text) from public, anon;
revoke all on function public.list_my_sessions() from public, anon;
revoke all on function public.revoke_my_session(bigint) from public, anon;
revoke all on function public.revoke_other_sessions() from public, anon;
grant execute on function public.register_my_session(text,text,text,text,text,text,text,text,text,text) to authenticated;
grant execute on function public.list_my_sessions() to authenticated;
grant execute on function public.revoke_my_session(bigint) to authenticated;
grant execute on function public.revoke_other_sessions() to authenticated;
