-- v35: Business + Settings persistence (stage-fix-0425/business-settings).
-- Telegram Supabase iupoiaczrjmuuiqawziy ONLY. Apply AFTER v34, BEFORE
-- shipping a build with FlashBusiness.java (client selects
-- profiles.business / user_settings.business).
-- Additive only; no data deleted.
--
-- profiles.business  = PUBLIC business info shown to a second account
--                      in the original profile screen (work hours,
--                      location, intro).
-- user_settings.business = PRIVATE (greeting/away + recipients, quick
--                      replies, chat links, connected bots/agents,
--                      paused peers). Own-row RLS already covers it.

alter table public.profiles
  add column if not exists business jsonb not null default '{}'::jsonb;
alter table public.user_settings
  add column if not exists business jsonb not null default '{}'::jsonb;

-- Column-level grants (v21/v25 pattern): business is public profile
-- data; owner updates own row under existing profiles RLS.
grant select (business) on public.profiles to anon, authenticated;
grant update (business) on public.profiles to authenticated;

-- Realtime: client already subscribes to profiles/user_settings but
-- profiles was missing from the publication, so profile/business
-- changes never reached a second account live.
do $$
begin
  if not exists (select 1 from pg_publication_tables
                 where pubname = 'supabase_realtime'
                   and schemaname = 'public' and tablename = 'profiles') then
    alter publication supabase_realtime add table public.profiles;
  end if;
end $$;

-- Chat links: other users resolve a slug without reading the owner's
-- private settings row. Returns owner + prefilled message only, and
-- counts the view.
create or replace function public.resolve_business_chat_link(p_slug text)
returns table(owner_id uuid, message text)
language plpgsql security definer set search_path = public as $$
declare
  v_owner uuid;
  v_message text;
begin
  if p_slug is null or length(p_slug) < 8 then
    raise exception 'link_invalid';
  end if;
  select us.user_id, link ->> 'message'
    into v_owner, v_message
    from public.user_settings us,
         jsonb_array_elements(
           coalesce(us.business -> 'chat_links', '[]'::jsonb)) link
   where link ->> 'slug' = p_slug
   limit 1;
  if v_owner is null then
    raise exception 'link_invalid';
  end if;
  update public.user_settings us
     set business = jsonb_set(us.business, '{chat_links}',
           (select jsonb_agg(
              case when l ->> 'slug' = p_slug
                   then jsonb_set(l, '{views}',
                          to_jsonb(coalesce((l ->> 'views')::int, 0) + 1))
                   else l end)
            from jsonb_array_elements(us.business -> 'chat_links') l))
   where us.user_id = v_owner;
  return query select v_owner, coalesce(v_message, '');
end $$;
revoke all on function public.resolve_business_chat_link(text) from public;
grant execute on function public.resolve_business_chat_link(text)
  to authenticated;

-- Greeting / away auto-reply, server-side so it works while the
-- business owner is offline. Fires on a direct-chat message from
-- someone else; inserts the configured quick-reply text as a message
-- from the owner. Guards: owner sending, bot senders, paused peers,
-- recipients filter (existing/new/contacts/non_contacts + explicit
-- list), greeting only after no_activity_days of silence, away by
-- schedule (always / outside work hours in the owner's timezone /
-- custom window), one auto-reply per chat per hour per kind.
create table if not exists public.business_auto_reply_log (
  owner_id uuid not null references public.profiles(id) on delete cascade,
  chat_id uuid not null references public.chats(id) on delete cascade,
  kind text not null check (kind in ('greeting', 'away')),
  sent_at timestamptz not null default now(),
  primary key (owner_id, chat_id, kind)
);
alter table public.business_auto_reply_log enable row level security;
drop policy if exists business_auto_reply_log_own
  on public.business_auto_reply_log;
create policy business_auto_reply_log_own
  on public.business_auto_reply_log for select to authenticated
  using (owner_id = auth.uid());

create or replace function public.business_auto_reply()
returns trigger
language plpgsql security definer set search_path = public as $$
declare
  v_chat public.chats%rowtype;
  v_owner uuid;
  v_priv jsonb;
  v_pub jsonb;
  v_kind text;
  v_cfg jsonb;
  v_text text;
  v_recipients jsonb;
  v_is_contact boolean;
  v_last_owner_msg timestamptz;
  v_tz text;
  v_minute int;
  v_open boolean;
begin
  if new.sender_bot_id is not null then return new; end if;
  select * into v_chat from public.chats where id = new.chat_id;
  if v_chat.type <> 'direct' then return new; end if;
  select user_id into v_owner from public.chat_members
   where chat_id = new.chat_id and user_id <> new.sender_id
   limit 1;
  if v_owner is null or v_owner = new.sender_id then return new; end if;

  select business into v_priv from public.user_settings
   where user_id = v_owner;
  if v_priv is null or v_priv = '{}'::jsonb then return new; end if;
  if coalesce(v_priv -> 'paused_peers', '[]'::jsonb)
       @> to_jsonb(new.sender_id::text) then
    return new;
  end if;

  -- Away takes precedence outside hours; greeting otherwise.
  v_cfg := v_priv -> 'away';
  v_kind := 'away';
  if v_cfg is not null then
    if v_cfg ->> 'schedule' = 'outside_work_hours' then
      select business into v_pub from public.profiles where id = v_owner;
      v_tz := coalesce(v_pub -> 'work_hours' ->> 'timezone_id',
                       'Africa/Cairo');
      v_minute := (extract(isodow from now() at time zone v_tz)::int - 1)
                  * 1440
                  + extract(hour from now() at time zone v_tz)::int * 60
                  + extract(minute from now() at time zone v_tz)::int;
      select exists (
        select 1
          from jsonb_array_elements(
                 coalesce(v_pub -> 'work_hours' -> 'weekly_open',
                          '[]'::jsonb)) pair
         where v_minute >= (pair ->> 0)::int
           and v_minute < (pair ->> 1)::int)
        into v_open;
      if coalesce(v_open, false) then v_cfg := null; end if;
    elsif v_cfg ->> 'schedule' = 'custom' then
      if extract(epoch from now())::bigint
           not between coalesce((v_cfg ->> 'start_date')::bigint, 0)
                   and coalesce((v_cfg ->> 'end_date')::bigint, 0) then
        v_cfg := null;
      end if;
    end if;
  end if;

  if v_cfg is null then
    v_cfg := v_priv -> 'greeting';
    v_kind := 'greeting';
    if v_cfg is not null then
      select max(created_at) into v_last_owner_msg from public.messages
       where chat_id = new.chat_id and sender_id = v_owner
         and id <> new.id;
      if v_last_owner_msg is not null
         and v_last_owner_msg > now() - make_interval(
               days => greatest(coalesce(
                 (v_cfg ->> 'no_activity_days')::int, 14), 0)) then
        return new;
      end if;
    end if;
  end if;
  if v_cfg is null then return new; end if;

  -- Recipients filter.
  v_recipients := coalesce(v_cfg -> 'recipients', '{}'::jsonb);
  select exists (select 1 from public.contacts
                  where owner_id = v_owner
                    and contact_id = new.sender_id)
    into v_is_contact;
  if coalesce(v_recipients -> 'users', '[]'::jsonb)
       @> to_jsonb(new.sender_id::text) then
    if coalesce((v_recipients ->> 'exclude_selected')::boolean, false) then
      return new;
    end if;
  elsif not (
       (coalesce((v_recipients ->> 'contacts')::boolean, false)
          and v_is_contact)
    or (coalesce((v_recipients ->> 'non_contacts')::boolean, false)
          and not v_is_contact)
    or coalesce((v_recipients ->> 'existing_chats')::boolean, false)
    or coalesce((v_recipients ->> 'new_chats')::boolean, false)) then
    return new;
  end if;

  -- Quick-reply text for the configured shortcut.
  select string_agg(msg ->> 'text', E'\n' order by ord)
    into v_text
    from jsonb_array_elements(
           coalesce(v_priv -> 'quick_replies', '[]'::jsonb)) reply,
         jsonb_array_elements(
           coalesce(reply -> 'messages', '[]'::jsonb))
           with ordinality as m(msg, ord)
   where (reply ->> 'id')::int
         = coalesce((v_cfg ->> 'shortcut_id')::int, -1)
     and coalesce(msg ->> 'text', '') <> '';
  if v_text is null or v_text = '' then return new; end if;

  -- Throttle: one auto-reply per kind per chat per hour.
  insert into public.business_auto_reply_log (owner_id, chat_id, kind)
  values (v_owner, new.chat_id, v_kind)
  on conflict (owner_id, chat_id, kind) do update
    set sent_at = now()
    where public.business_auto_reply_log.sent_at
          < now() - interval '1 hour';
  if not found then return new; end if;

  insert into public.messages (chat_id, sender_id, text, kind)
  values (new.chat_id, v_owner, v_text, 'text');
  return new;
end $$;

drop trigger if exists business_auto_reply_trigger on public.messages;
create trigger business_auto_reply_trigger
  after insert on public.messages
  for each row execute function public.business_auto_reply();

-- profile-emoji (same v35, final integration): applied collectible
-- gift style (My Gifts > Apply Style) public on profile/chat.
alter table public.profiles
  add column if not exists collectible_style jsonb;
alter table public.chats
  add column if not exists collectible_style jsonb;
grant select (collectible_style) on public.profiles to authenticated;
grant update (collectible_style) on public.profiles to authenticated;
