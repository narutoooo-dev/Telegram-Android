-- 202612250007: Telegram Business + Premium completion.
-- Telegram Supabase iupoiaczrjmuuiqawziy ONLY. Additive; no data deleted.
--
-- Fixes proven against the live v35 trigger:
--  * Recipients semantics were inverted: in "all private chats except"
--    mode (exclude_selected=true, the original default) the category
--    flags and the user list are EXCLUSIONS, so the default config
--    (no flags, no users) never sent anything. Existing/new chat and
--    contact/non-contact categories are now evaluated for real.
--  * offline_only was stored by the client but never checked.
--  * No Premium gate on the server: a free account could configure
--    Business through the API and get auto-replies.
--  * Greeting inactivity only looked at the owner's last message, so
--    it could repeat hourly in an active chat the owner never wrote in.
--  * Quick-reply templates with media/entities auto-sent text only.
--  * Connected business bots were stored but never received anything
--    and could not reply; rights/recipients were dropped by the client.
--  * Admin had no Business control or statistics at all.

-- ---------- recipients evaluation (original semantics) ----------
create or replace function public.flash_business_recipients_allow(
  p_owner uuid, p_sender uuid, p_chat uuid, p_message uuid,
  p_recipients jsonb)
returns boolean
language plpgsql stable security definer set search_path = public as $$
declare
  v_rec jsonb := coalesce(p_recipients, '{}'::jsonb);
  v_is_contact boolean;
  v_is_new boolean;
  v_category boolean;
  v_listed boolean;
begin
  if coalesce(v_rec -> 'exclude_users', '[]'::jsonb)
       @> to_jsonb(p_sender::text) then
    return false;
  end if;
  select exists (select 1 from public.contacts
                  where owner_id = p_owner and contact_id = p_sender)
    into v_is_contact;
  select not exists (select 1 from public.messages
                      where chat_id = p_chat
                        and (p_message is null or id <> p_message)
                        and kind <> 'service'
                        and deleted_at is null)
    into v_is_new;
  v_category :=
       (coalesce((v_rec ->> 'existing_chats')::boolean, false)
          and not v_is_new)
    or (coalesce((v_rec ->> 'new_chats')::boolean, false) and v_is_new)
    or (coalesce((v_rec ->> 'contacts')::boolean, false) and v_is_contact)
    or (coalesce((v_rec ->> 'non_contacts')::boolean, false)
          and not v_is_contact);
  v_listed := coalesce(v_rec -> 'users', '[]'::jsonb)
                @> to_jsonb(p_sender::text);
  if coalesce((v_rec ->> 'exclude_selected')::boolean, false) then
    -- "All private chats except": flags + users are exclusions.
    return not (v_category or v_listed);
  end if;
  -- "Only selected": flags + users are inclusions.
  return v_category or v_listed;
end $$;
revoke all on function public.flash_business_recipients_allow(
  uuid, uuid, uuid, uuid, jsonb) from public;

-- ---------- work-hours evaluation in the owner's timezone ----------
-- Returns null when no work hours are configured at all, true when
-- currently inside a weekly_open interval, false when outside.
-- A configured-but-empty weekly_open means "always closed", so
-- outside-work-hours away messages send at any time (original).
create or replace function public.flash_business_is_open(p_owner uuid)
returns boolean
language plpgsql stable security definer set search_path = public as $$
declare
  v_pub jsonb;
  v_hours jsonb;
  v_tz text;
  v_minute int;
  v_open boolean;
begin
  select business into v_pub from public.profiles where id = p_owner;
  v_hours := v_pub -> 'work_hours';
  if v_hours is null then return null; end if;
  v_tz := coalesce(nullif(v_hours ->> 'timezone_id', ''), 'Africa/Cairo');
  if not exists (select 1 from pg_timezone_names where name = v_tz) then
    v_tz := 'Africa/Cairo';
  end if;
  v_minute := (extract(isodow from now() at time zone v_tz)::int - 1) * 1440
              + extract(hour from now() at time zone v_tz)::int * 60
              + extract(minute from now() at time zone v_tz)::int;
  select exists (
    select 1
      from jsonb_array_elements(
             coalesce(v_hours -> 'weekly_open', '[]'::jsonb)) pair
     where jsonb_typeof(pair) = 'array'
       and v_minute >= coalesce((pair ->> 0)::int, 0)
       and v_minute < coalesce((pair ->> 1)::int, 0))
    into v_open;
  return coalesce(v_open, false);
end $$;
revoke all on function public.flash_business_is_open(uuid) from public;
grant execute on function public.flash_business_is_open(uuid)
  to authenticated;

-- ---------- greeting / away auto-reply ----------
create or replace function public.business_auto_reply()
returns trigger
language plpgsql security definer set search_path = public as $$
declare
  v_chat public.chats%rowtype;
  v_owner uuid;
  v_priv jsonb;
  v_kind text;
  v_cfg jsonb;
  v_last_activity timestamptz;
  v_online boolean;
  v_open boolean;
  v_sent boolean;
  v_msg jsonb;
begin
  if new.kind = 'service' then return new; end if;
  if new.scheduled_at is not null and new.scheduled_at > now() then
    return new;
  end if;
  if new.sender_bot_id is not null then return new; end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type <> 'direct' or v_chat.bot_id is not null then
    return new;
  end if;
  select user_id into v_owner from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id
   limit 1;
  if v_owner is null or v_owner = new.sender_id then return new; end if;

  -- Business is a Premium feature, enforced on the server.
  if not public.flash_is_premium(v_owner) then return new; end if;
  if exists (select 1 from public.profiles
              where id = v_owner
                and (is_banned or coalesce(is_frozen, false))) then
    return new;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = v_owner
                and blocked_id = new.sender_id) then
    return new;
  end if;

  select business into v_priv from public.user_settings
   where user_id = v_owner;
  if v_priv is null or v_priv = '{}'::jsonb then return new; end if;
  if coalesce(v_priv -> 'paused_peers', '[]'::jsonb)
       @> to_jsonb(new.sender_id::text) then
    return new;
  end if;

  -- Away first (when its schedule is active), greeting otherwise.
  -- A sender excluded from away may still receive the greeting.
  foreach v_kind in array array['away', 'greeting'] loop
    v_cfg := v_priv -> v_kind;
    if v_cfg is null then continue; end if;

    if v_kind = 'away' then
      if v_cfg ->> 'schedule' = 'outside_work_hours' then
        v_open := public.flash_business_is_open(v_owner);
        -- No hours configured: the original screen hides this
        -- schedule, so it must not degrade into "always".
        if v_open is null or v_open then continue; end if;
      elsif v_cfg ->> 'schedule' = 'custom' then
        if extract(epoch from now())::bigint
             not between coalesce((v_cfg ->> 'start_date')::bigint, 0)
                     and coalesce((v_cfg ->> 'end_date')::bigint, 0) then
          continue;
        end if;
      end if;
      if coalesce((v_cfg ->> 'offline_only')::boolean, false) then
        select coalesce(is_online, false)
                 and coalesce(updated_at, '-infinity'::timestamptz)
                       > now() - interval '150 seconds'
          into v_online
          from public.user_presence where user_id = v_owner;
        if coalesce(v_online, false) then continue; end if;
      end if;
    else
      -- Greeting: first message ever, or after the configured
      -- inactivity window with no chat activity at all.
      select max(created_at) into v_last_activity
        from public.messages
       where chat_id = new.chat_id and id <> new.id
         and kind <> 'service' and deleted_at is null;
      if v_last_activity is not null
         and v_last_activity > now() - make_interval(
               days => greatest(coalesce(
                 (v_cfg ->> 'no_activity_days')::int, 7), 0)) then
        continue;
      end if;
    end if;

    if not public.flash_business_recipients_allow(
         v_owner, new.sender_id, new.chat_id, new.id,
         v_cfg -> 'recipients') then
      continue;
    end if;

    -- The configured quick reply must contain something sendable.
    if not exists (
      select 1
        from jsonb_array_elements(
               coalesce(v_priv -> 'quick_replies', '[]'::jsonb)) reply,
             jsonb_array_elements(
               coalesce(reply -> 'messages', '[]'::jsonb)) msg
       where (reply ->> 'id')::int
             = coalesce((v_cfg ->> 'shortcut_id')::int, -1)
         and (coalesce(msg ->> 'text', '') <> ''
              or msg -> 'media' is not null)) then
      continue;
    end if;

    -- Throttle: one auto-reply per kind per chat per hour.
    insert into public.business_auto_reply_log (owner_id, chat_id, kind)
    values (v_owner, new.chat_id, v_kind)
    on conflict (owner_id, chat_id, kind) do update
      set sent_at = now()
      where public.business_auto_reply_log.sent_at
            < now() - interval '1 hour';
    if not found then continue; end if;

    -- Send every template message as its own message, media and
    -- entities included, exactly as the owner saved it.
    v_sent := false;
    for v_msg in
      select msg
        from jsonb_array_elements(
               coalesce(v_priv -> 'quick_replies', '[]'::jsonb)) reply,
             jsonb_array_elements(
               coalesce(reply -> 'messages', '[]'::jsonb))
               with ordinality as m(msg, ord)
       where (reply ->> 'id')::int
             = coalesce((v_cfg ->> 'shortcut_id')::int, -1)
         and (coalesce(msg ->> 'text', '') <> ''
              or msg -> 'media' is not null)
       order by m.ord
    loop
      insert into public.messages
        (chat_id, sender_id, text, kind, media, entities)
      values (
        new.chat_id, v_owner, coalesce(v_msg ->> 'text', ''),
        coalesce(nullif(v_msg ->> 'kind', ''), 'text'),
        v_msg -> 'media',
        coalesce(v_msg -> 'entities', '[]'::jsonb));
      v_sent := true;
    end loop;
    if v_sent then return new; end if;
  end loop;
  return new;
end $$;

drop trigger if exists business_auto_reply_trigger on public.messages;
create trigger business_auto_reply_trigger
  after insert on public.messages
  for each row execute function public.business_auto_reply();

-- ---------- connected business bots ----------
-- A customer message to a Premium owner with a connected bot is
-- enqueued to that bot as a Bot API business_message update (the
-- same bot_updates queue getUpdates/webhook already drain), when
-- the bot's recipients allow the sender and the peer is not paused.
create or replace function public.flash_business_bot_enqueue()
returns trigger
language plpgsql security definer set search_path = public as $$
declare
  v_chat public.chats%rowtype;
  v_owner uuid;
  v_priv jsonb;
  v_bot_cfg jsonb;
  v_bot public.bots%rowtype;
  v_from public.profiles%rowtype;
  v_owner_row public.profiles%rowtype;
begin
  if new.kind = 'service' or new.sender_bot_id is not null then
    return new;
  end if;
  if new.scheduled_at is not null and new.scheduled_at > now() then
    return new;
  end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type <> 'direct' or v_chat.bot_id is not null then
    return new;
  end if;
  select user_id into v_owner from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id
   limit 1;
  if v_owner is null or v_owner = new.sender_id then return new; end if;
  if not public.flash_is_premium(v_owner) then return new; end if;

  select business into v_priv from public.user_settings
   where user_id = v_owner;
  if v_priv is null then return new; end if;
  if coalesce(v_priv -> 'paused_peers', '[]'::jsonb)
       @> to_jsonb(new.sender_id::text) then
    return new;
  end if;
  if exists (select 1 from public.blocks
              where blocker_id = v_owner
                and blocked_id = new.sender_id) then
    return new;
  end if;

  select * into v_from from public.profiles where id = new.sender_id;
  select * into v_owner_row from public.profiles where id = v_owner;

  for v_bot_cfg in
    select bot from jsonb_array_elements(
      coalesce(v_priv -> 'connected_bots', '[]'::jsonb)) bot
  loop
    if not public.flash_business_recipients_allow(
         v_owner, new.sender_id, new.chat_id, new.id,
         v_bot_cfg -> 'recipients') then
      continue;
    end if;
    select * into v_bot from public.bots
     where id = nullif(v_bot_cfg ->> 'bot_id', '')::uuid
       and is_active and deleted_at is null
       and (suspended_until is null or suspended_until <= now());
    if v_bot.id is null then continue; end if;
    insert into public.bot_updates (bot_id, update, status)
    values (v_bot.id, jsonb_build_object(
      'business_message', jsonb_build_object(
        'message_id', abs(hashtext(new.id::text))::bigint,
        'message_uuid', new.id,
        'business_connection_id',
          coalesce(v_bot_cfg ->> 'connection_id',
                   v_owner::text || ':' || v_bot.id::text),
        'from', jsonb_build_object(
          'id', v_from.numeric_id, 'is_bot', false,
          'first_name',
            coalesce(v_from.first_name, v_from.display_name, ''),
          'username', v_from.username),
        'chat', jsonb_build_object(
          'id', v_from.numeric_id, 'type', 'private',
          'first_name',
            coalesce(v_from.first_name, v_from.display_name, ''),
          'username', v_from.username),
        'date', extract(epoch from new.created_at)::bigint,
        'text', new.text,
        'business_owner', jsonb_build_object(
          'id', v_owner_row.numeric_id,
          'username', v_owner_row.username))),
      'pending');
  end loop;
  return new;
end $$;

drop trigger if exists flash_business_bot_enqueue_trigger
  on public.messages;
create trigger flash_business_bot_enqueue_trigger
  after insert on public.messages
  for each row execute function public.flash_business_bot_enqueue();

-- Bot API sendMessage with business_connection_id: the bot replies
-- on behalf of the owner, only with the reply right, only to a
-- recipient its connection allows, only while the owner is Premium
-- and the peer is not paused. Called by the bot-api edge function
-- with the service role after bot-token authentication.
create or replace function public.flash_business_bot_send(
  p_bot uuid, p_connection_id text, p_chat_numeric bigint, p_text text)
returns jsonb
language plpgsql security definer set search_path = public as $$
declare
  v_owner uuid;
  v_priv jsonb;
  v_bot_cfg jsonb;
  v_peer uuid;
  v_chat uuid;
  v_msg public.messages%rowtype;
begin
  if p_text is null or p_text = '' then
    raise exception 'message_text_empty';
  end if;
  select us.user_id, us.business, bot
    into v_owner, v_priv, v_bot_cfg
    from public.user_settings us,
         jsonb_array_elements(
           coalesce(us.business -> 'connected_bots', '[]'::jsonb)) bot
   where bot ->> 'bot_id' = p_bot::text
     and coalesce(bot ->> 'connection_id',
                  us.user_id::text || ':' || p_bot::text)
           = p_connection_id
   limit 1;
  if v_owner is null then raise exception 'business_connection_invalid'; end if;
  if not public.flash_is_premium(v_owner) then
    raise exception 'premium_required';
  end if;
  if not coalesce((v_bot_cfg -> 'rights' ->> 'reply')::boolean,
                  coalesce((v_bot_cfg ->> 'can_reply')::boolean, true)) then
    raise exception 'business_bot_reply_forbidden';
  end if;
  select id into v_peer from public.profiles
   where numeric_id = abs(p_chat_numeric);
  if v_peer is null then raise exception 'chat_not_found'; end if;
  if coalesce(v_priv -> 'paused_peers', '[]'::jsonb)
       @> to_jsonb(v_peer::text) then
    raise exception 'business_bot_paused';
  end if;
  select c.id into v_chat
    from public.chats c
    join public.chat_members m1
      on m1.chat_id = c.id and m1.user_id = v_owner
    join public.chat_members m2
      on m2.chat_id = c.id and m2.user_id = v_peer
   where c.type = 'direct' and c.bot_id is null
   limit 1;
  if v_chat is null then raise exception 'chat_not_found'; end if;
  if not public.flash_business_recipients_allow(
       v_owner, v_peer, v_chat, null, v_bot_cfg -> 'recipients') then
    raise exception 'business_bot_recipient_forbidden';
  end if;
  insert into public.messages (chat_id, sender_id, sender_bot_id, text, kind)
  values (v_chat, v_owner, p_bot, p_text, 'text')
  returning * into v_msg;
  return jsonb_build_object(
    'message_id', abs(hashtext(v_msg.id::text))::bigint,
    'message_uuid', v_msg.id,
    'chat_id', v_chat,
    'date', extract(epoch from v_msg.created_at)::bigint,
    'text', v_msg.text);
end $$;
revoke all on function public.flash_business_bot_send(
  uuid, text, bigint, text) from public;
grant execute on function public.flash_business_bot_send(
  uuid, text, bigint, text) to service_role;

-- ---------- Premium gate on Business writes ----------
-- Public part (hours/location/intro): only Premium may set it;
-- clearing it is always allowed (expiry must not trap the config).
create or replace function public.flash_save_business_public(
  p_key text, p_value jsonb)
returns boolean
language plpgsql security definer set search_path = public as $$
declare v_uid uuid := auth.uid();
begin
  if v_uid is null then raise exception 'AUTH_KEY_UNREGISTERED'; end if;
  if p_key not in ('intro', 'location', 'work_hours') then
    raise exception 'BAD_KEY';
  end if;
  if p_value is not null and not public.flash_is_premium(v_uid) then
    raise exception 'PREMIUM_REQUIRED';
  end if;
  update public.profiles
     set business = case when p_value is null
                         then coalesce(business, '{}'::jsonb) - p_key
                         else coalesce(business, '{}'::jsonb)
                              || jsonb_build_object(p_key, p_value) end,
         updated_at = now()
   where id = v_uid;
  if not found then raise exception 'PROFILE_NOT_FOUND'; end if;
  return true;
end $$;

-- Private part: a non-Premium account may only shrink/clear its
-- Business config, never create or extend it through the API.
create or replace function public.flash_guard_business_settings()
returns trigger
language plpgsql security definer set search_path = public as $$
begin
  if auth.uid() is not null
     and not public.is_owner_or_admin()
     and coalesce(new.business, '{}'::jsonb)
           is distinct from coalesce(old.business, '{}'::jsonb)
     and coalesce(new.business, '{}'::jsonb) <> '{}'::jsonb
     and not public.flash_is_premium(new.user_id) then
    -- Allow pure removals (disabling away/greeting/bots/links).
    if (coalesce(old.business, '{}'::jsonb) ? 'away'
          and coalesce(new.business, '{}'::jsonb) ? 'away')
       or (coalesce(old.business, '{}'::jsonb) ? 'greeting'
          and coalesce(new.business, '{}'::jsonb) ? 'greeting')
       or jsonb_array_length(coalesce(
            new.business -> 'connected_bots', '[]'::jsonb))
          > jsonb_array_length(coalesce(
            old.business -> 'connected_bots', '[]'::jsonb))
       or jsonb_array_length(coalesce(
            new.business -> 'chat_links', '[]'::jsonb))
          > jsonb_array_length(coalesce(
            old.business -> 'chat_links', '[]'::jsonb))
       or jsonb_array_length(coalesce(
            new.business -> 'quick_replies', '[]'::jsonb))
          > jsonb_array_length(coalesce(
            old.business -> 'quick_replies', '[]'::jsonb)) then
      raise exception 'PREMIUM_REQUIRED';
    end if;
  end if;
  return new;
end $$;
drop trigger if exists flash_guard_business_settings_trigger
  on public.user_settings;
create trigger flash_guard_business_settings_trigger
  before update of business on public.user_settings
  for each row execute function public.flash_guard_business_settings();

-- ---------- Admin: Business statistics and control ----------
create or replace function public.admin_business_stats()
returns jsonb
language plpgsql stable security definer set search_path = public as $$
begin
  perform public.admin_assert();
  return jsonb_build_object(
    'work_hours_profiles',
      (select count(*) from public.profiles where business ? 'work_hours'),
    'location_profiles',
      (select count(*) from public.profiles where business ? 'location'),
    'intro_profiles',
      (select count(*) from public.profiles where business ? 'intro'),
    'away_configs',
      (select count(*) from public.user_settings
        where business ? 'away'),
    'away_outside_work_hours',
      (select count(*) from public.user_settings
        where business -> 'away' ->> 'schedule' = 'outside_work_hours'),
    'away_always',
      (select count(*) from public.user_settings
        where business -> 'away' ->> 'schedule' = 'always'),
    'away_custom',
      (select count(*) from public.user_settings
        where business -> 'away' ->> 'schedule' = 'custom'),
    'away_offline_only',
      (select count(*) from public.user_settings
        where coalesce((business -> 'away' ->> 'offline_only')::boolean,
                       false)),
    'greeting_configs',
      (select count(*) from public.user_settings
        where business ? 'greeting'),
    'quick_reply_users',
      (select count(*) from public.user_settings
        where jsonb_array_length(coalesce(
                business -> 'quick_replies', '[]'::jsonb)) > 0),
    'chat_link_users',
      (select count(*) from public.user_settings
        where jsonb_array_length(coalesce(
                business -> 'chat_links', '[]'::jsonb)) > 0),
    'connected_bot_users',
      (select count(*) from public.user_settings
        where jsonb_array_length(coalesce(
                business -> 'connected_bots', '[]'::jsonb)) > 0),
    'auto_reply_away_chats',
      (select count(*) from public.business_auto_reply_log
        where kind = 'away'),
    'auto_reply_greeting_chats',
      (select count(*) from public.business_auto_reply_log
        where kind = 'greeting'),
    'auto_reply_last_at',
      (select max(sent_at) from public.business_auto_reply_log),
    'premium_users',
      (select count(*) from public.profiles
        where public.flash_is_premium(id)));
end $$;
revoke all on function public.admin_business_stats() from public;
grant execute on function public.admin_business_stats() to authenticated;

-- Per-user Business summary for Admin (no message text, no private
-- quick-reply content: counts and schedule shape only).
create or replace function public.admin_business_users()
returns table (
  user_id uuid, username text, display_name text, is_premium boolean,
  has_work_hours boolean, timezone_id text, away_schedule text,
  away_offline_only boolean, has_greeting boolean,
  quick_replies int, chat_links int, connected_bots int,
  auto_replies bigint)
language plpgsql stable security definer set search_path = public as $$
begin
  perform public.admin_assert();
  return query
  select p.id, p.username, p.display_name,
         public.flash_is_premium(p.id),
         p.business ? 'work_hours',
         p.business -> 'work_hours' ->> 'timezone_id',
         us.business -> 'away' ->> 'schedule',
         coalesce((us.business -> 'away' ->> 'offline_only')::boolean,
                  false),
         us.business ? 'greeting',
         jsonb_array_length(coalesce(
           us.business -> 'quick_replies', '[]'::jsonb)),
         jsonb_array_length(coalesce(
           us.business -> 'chat_links', '[]'::jsonb)),
         jsonb_array_length(coalesce(
           us.business -> 'connected_bots', '[]'::jsonb)),
         (select count(*) from public.business_auto_reply_log l
           where l.owner_id = p.id)
    from public.profiles p
    left join public.user_settings us on us.user_id = p.id
   where p.business <> '{}'::jsonb
      or coalesce(us.business, '{}'::jsonb) <> '{}'::jsonb
   order by p.display_name nulls last
   limit 200;
end $$;
revoke all on function public.admin_business_users() from public;
grant execute on function public.admin_business_users() to authenticated;

-- Admin disable: remove away/greeting (or the whole Business
-- config) for one account, audited, owner protected from others.
create or replace function public.admin_business_disable(
  p_user uuid, p_what text)
returns boolean
language plpgsql security definer set search_path = public as $$
declare v_role text;
begin
  perform public.admin_assert();
  if p_what not in ('away', 'greeting', 'all') then
    raise exception 'bad_what';
  end if;
  select role into v_role from public.profiles where id = p_user;
  if not found then raise exception 'user_not_found'; end if;
  if v_role = 'owner' and auth.uid() <> p_user then
    raise exception 'owner_protected';
  end if;
  if p_what = 'all' then
    update public.user_settings set business = '{}'::jsonb
     where user_id = p_user;
    update public.profiles set business = '{}'::jsonb
     where id = p_user;
  else
    update public.user_settings
       set business = coalesce(business, '{}'::jsonb) - p_what
     where user_id = p_user;
  end if;
  perform public.admin_audit('business_disable', 'user', p_user::text,
    jsonb_build_object('what', p_what));
  return true;
end $$;
revoke all on function public.admin_business_disable(uuid, text)
  from public;
grant execute on function public.admin_business_disable(uuid, text)
  to authenticated;
