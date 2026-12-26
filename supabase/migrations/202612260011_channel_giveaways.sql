-- 202612260011: Channel Giveaways (Flash X, Naruto ordered execution
-- 2026-12-26). Premium prizes only, single channel, prepaid from the
-- channel admin's internal Stars balance (escrow), server lazy draw,
-- winner-bound one-time Premium prize codes (shareable code on
-- request), only-new-subscribers option, original channel-tools
-- screens. No Stars prizes / extra channels / countries / prepaid
-- giveaways in v1 (client config hides those rows; handler rejects).
-- Project: Telegram only (iupoiaczrjmuuiqawziy).
-- Adapted from prepared v67 (extra-features-server) + amendments
-- A2-A5/A7-A10; marketplace sections excluded (separate scope).

begin;

-- 0. Config + feature flag (enabled: Naruto ordered it live now;
--    Admin can disable globally or per channel at any time).
insert into public.app_config(key, value) values
  ('extra_features', jsonb_build_object(
     'giveaways_enabled', true,
     'giveaway_max_winners', 100,
     'giveaway_max_days_ahead', 30,
     'giveaway_prize_expiry_days', 90))
on conflict (key) do update
  set value = public.app_config.value || excluded.value,
      updated_at = now();

insert into public.feature_flags(key, description, is_enabled,
                                 audience, rollout_percent) values
  ('channel_giveaways',
   'Channel Giveaways (original channel tools screens)', true, 'all', 100)
on conflict (key) do update
  set is_enabled = true, audience = 'all', rollout_percent = 100;

-- 1. Ledger kinds for giveaways (current kinds preserved verbatim).
alter table public.stars_ledger
  drop constraint if exists stars_ledger_kind_check;
alter table public.stars_ledger
  add constraint stars_ledger_kind_check check (kind = any (array[
    'purchase','gift_send','gift_receive','auction_bid','auction_refund',
    'premium','transfer_in','transfer_out','admin_adjust','refund',
    'paid_reaction','paid_reaction_revenue','direct_message',
    'direct_message_revenue','rating_adjust','paid_message','paid_post',
    'suggested_post','stars_refund',
    'giveaway_escrow','giveaway_refund','giveaway_revenue',
    'marketplace_buy','marketplace_sale','marketplace_commission',
    'marketplace_bid_hold','marketplace_bid_refund']));

-- ------------------------------------------------------------------
-- 2. Append-only economy audit (Admin read only)
-- ------------------------------------------------------------------
create table if not exists public.flash_economy_events (
  id          uuid primary key default gen_random_uuid(),
  actor_id    uuid references public.profiles(id) on delete set null,
  action      text not null check (char_length(action) between 1 and 64),
  target_type text not null check (char_length(target_type) between 1 and 32),
  target_id   text not null check (char_length(target_id) between 1 and 128),
  details     jsonb not null default '{}'::jsonb,
  created_at  timestamptz not null default now()
);
create index if not exists flash_economy_events_target_idx
  on public.flash_economy_events(target_type, target_id, created_at desc);
create index if not exists flash_economy_events_actor_idx
  on public.flash_economy_events(actor_id, created_at desc);
alter table public.flash_economy_events enable row level security;
drop policy if exists flash_economy_events_admin_read
  on public.flash_economy_events;
create policy flash_economy_events_admin_read
  on public.flash_economy_events for select to authenticated
  using (public.is_owner_or_admin());
revoke insert, update, delete on public.flash_economy_events
  from anon, authenticated;
drop trigger if exists flash_economy_events_append_only
  on public.flash_economy_events;
create trigger flash_economy_events_append_only
  before update or delete on public.flash_economy_events
  for each row execute function public.forbid_mutation();

-- ------------------------------------------------------------------
-- 3. Internal helpers (not client-callable)
-- ------------------------------------------------------------------

create or replace function public.flash_economy_event(
  p_action text, p_target_type text, p_target_id text, p_details jsonb)
returns void language sql security definer
set search_path to 'public' as $$
  insert into public.flash_economy_events(actor_id, action, target_type,
                                          target_id, details)
  values (auth.uid(), p_action, p_target_type, p_target_id,
          coalesce(p_details, '{}'::jsonb));
$$;

-- Raises when the user may not spend/participate. Credits stay allowed.
create or replace function public.flash_assert_can_spend(p_user uuid)
returns void language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if p_user is null then raise exception 'not_authenticated'; end if;
  if exists (select 1 from public.profiles
              where id = p_user and (is_banned or deleted_at is not null))
  then raise exception 'account_banned'; end if;
  if public.account_frozen(p_user) then
    raise exception 'account_frozen'; end if;
  if public.economy_frozen(p_user) then
    raise exception 'economy_frozen'; end if;
end $$;

-- Lock balance rows in uuid order (deadlock avoidance across trades).
create or replace function public.flash_lock_balances(p_users uuid[])
returns void language plpgsql security definer
set search_path to 'public' as $$
declare v_user uuid;
begin
  foreach v_user in array coalesce(p_users, '{}'::uuid[]) loop
    if v_user is not null then
      insert into public.stars_balances(user_id) values (v_user)
      on conflict (user_id) do nothing;
    end if;
  end loop;
  perform 1 from public.stars_balances
   where user_id = any (p_users) order by user_id for update;
end $$;

-- Signed balance move + ledger row. Caller holds the balance lock and
-- has already checked idempotency. Raises insufficient_stars.
create or replace function public.flash_stars_move(
  p_user uuid, p_delta bigint, p_kind text, p_ref_type text,
  p_ref_id text, p_idempotency_key text, p_note text)
returns bigint language plpgsql security definer
set search_path to 'public' as $$
declare v_bal bigint;
begin
  if p_delta = 0 then
    select balance into v_bal from public.stars_balances
     where user_id = p_user;
    return coalesce(v_bal, 0);
  end if;
  insert into public.stars_balances(user_id) values (p_user)
  on conflict (user_id) do nothing;
  update public.stars_balances
     set balance = balance + p_delta, updated_at = now()
   where user_id = p_user and balance + p_delta >= 0
  returning balance into v_bal;
  if v_bal is null then raise exception 'insufficient_stars'; end if;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      ref_type, ref_id, idempotency_key, actor_id, note)
  values (p_user, p_delta, v_bal, p_kind, p_ref_type, p_ref_id,
          left(p_idempotency_key, 128), auth.uid(), left(p_note, 500));
  return v_bal;
end $$;

create or replace function public.flash_platform_owner()
returns uuid language sql stable security definer
set search_path to 'public' as $$
  select id from public.profiles
   where role = 'owner' and not is_banned and deleted_at is null
   order by created_at limit 1;
$$;

revoke execute on function public.flash_economy_event(text, text, text, jsonb),
  public.flash_assert_can_spend(uuid),
  public.flash_lock_balances(uuid[]),
  public.flash_stars_move(uuid, bigint, text, text, text, text, text),
  public.flash_platform_owner()
  from public, anon, authenticated;

-- ------------------------------------------------------------------
-- 4. Channel Giveaways tables
-- ------------------------------------------------------------------
create table if not exists public.channel_giveaways (
  id                  uuid primary key default gen_random_uuid(),
  chat_id             uuid not null references public.chats(id)
                        on delete cascade,
  created_by          uuid not null references public.profiles(id),
  winners_count       integer not null check (winners_count between 1 and 1000),
  winners_drawn       integer not null default 0 check (winners_drawn >= 0),
  premium_days        integer not null check (premium_days between 1 and 3650),
  stars_per_slot      bigint not null check (stars_per_slot > 0),
  stars_total         bigint not null check (stars_total > 0),
  stars_escrowed      bigint not null default 0 check (stars_escrowed >= 0),
  only_new_subscribers boolean not null default false,
  winners_are_visible boolean not null default true,
  prize_description text check (prize_description is null
                                or char_length(prize_description) <= 500),
  status              text not null default 'active'
                        check (status in ('active','drawing','completed',
                                          'cancelled')),
  ends_at             timestamptz not null,
  drawn_at            timestamptz,
  draw_seed           text,
  cancelled_by        uuid references public.profiles(id),
  cancelled_at        timestamptz,
  cancel_reason       text check (cancel_reason is null
                                  or char_length(cancel_reason) <= 500),
  message_id          uuid references public.messages(id)
                        on delete set null,
  results_message_id  uuid references public.messages(id)
                        on delete set null,
  idempotency_key     text not null unique
                        check (char_length(idempotency_key) between 8 and 160),
  created_at          timestamptz not null default now(),
  updated_at          timestamptz not null default now(),
  check (stars_total = stars_per_slot * winners_count),
  check (stars_escrowed <= stars_total)
);
create index if not exists channel_giveaways_chat_idx
  on public.channel_giveaways(chat_id, status, ends_at);
create index if not exists channel_giveaways_due_idx
  on public.channel_giveaways(ends_at) where status = 'active';

create table if not exists public.giveaway_participants (
  giveaway_id      uuid not null references public.channel_giveaways(id)
                     on delete cascade,
  user_id          uuid not null references public.profiles(id)
                     on delete cascade,
  status           text not null default 'entered'
                     check (status in ('entered','withdrawn',
                                       'disqualified','won','lost')),
  joined_channel_at timestamptz,
  entered_at       timestamptz not null default now(),
  withdrawn_at     timestamptz,
  primary key (giveaway_id, user_id)
);
create index if not exists giveaway_participants_user_idx
  on public.giveaway_participants(user_id, status);

create table if not exists public.giveaway_prize_codes (
  id           uuid primary key default gen_random_uuid(),
  giveaway_id  uuid not null references public.channel_giveaways(id)
                 on delete cascade,
  winner_id    uuid not null references public.profiles(id)
                 on delete cascade,
  premium_days integer not null check (premium_days between 1 and 3650),
  code_hash    text unique,
  code_hint    text check (code_hint is null or char_length(code_hint) = 4),
  status       text not null default 'issued'
                 check (status in ('issued','code_issued','redeemed',
                                   'expired','revoked')),
  issued_at    timestamptz not null default now(),
  expires_at   timestamptz not null,
  redeemed_at  timestamptz,
  redeemed_by  uuid references public.profiles(id),
  unique (giveaway_id, winner_id)
);
create index if not exists giveaway_prize_codes_winner_idx
  on public.giveaway_prize_codes(winner_id, status);

-- Per-channel Admin kill switch (absence of a row = allowed).
create table if not exists public.giveaway_channel_settings (
  chat_id          uuid primary key references public.chats(id)
                     on delete cascade,
  giveaways_enabled boolean not null default true,
  updated_by       uuid references public.profiles(id),
  updated_at       timestamptz not null default now()
);

alter table public.channel_giveaways enable row level security;
alter table public.giveaway_participants enable row level security;
alter table public.giveaway_prize_codes enable row level security;
alter table public.giveaway_channel_settings enable row level security;

drop policy if exists channel_giveaways_read on public.channel_giveaways;
create policy channel_giveaways_read on public.channel_giveaways
  for select to authenticated using (true);
drop policy if exists giveaway_participants_read
  on public.giveaway_participants;
create policy giveaway_participants_read on public.giveaway_participants
  for select to authenticated using (
    user_id = auth.uid() or public.is_owner_or_admin()
    or exists (select 1 from public.channel_giveaways g
                where g.id = giveaway_id
                  and public.is_chat_admin(g.chat_id)));
drop policy if exists giveaway_prize_codes_read
  on public.giveaway_prize_codes;
create policy giveaway_prize_codes_read on public.giveaway_prize_codes
  for select to authenticated using (
    winner_id = auth.uid() or public.is_owner_or_admin());
drop policy if exists giveaway_channel_settings_read
  on public.giveaway_channel_settings;
create policy giveaway_channel_settings_read
  on public.giveaway_channel_settings
  for select to authenticated using (true);

revoke insert, update, delete on public.channel_giveaways,
  public.giveaway_participants, public.giveaway_prize_codes,
  public.giveaway_channel_settings from anon, authenticated;

-- Leaving / being banned from the channel withdraws the entry.
create or replace function public.flash_giveaway_member_left()
returns trigger language plpgsql security definer
set search_path to 'public' as $$
begin
  if tg_op = 'DELETE'
     or (tg_op = 'UPDATE' and new.role = 'banned'
         and old.role <> 'banned') then
    update public.giveaway_participants p
       set status = 'withdrawn', withdrawn_at = now()
      from public.channel_giveaways g
     where p.giveaway_id = g.id and g.chat_id = old.chat_id
       and g.status = 'active' and p.user_id = old.user_id
       and p.status = 'entered';
  end if;
  if tg_op = 'DELETE' then return old; end if;
  return new;
end $$;
drop trigger if exists chat_members_giveaway_withdraw
  on public.chat_members;
create trigger chat_members_giveaway_withdraw
  after update of role or delete on public.chat_members
  for each row execute function public.flash_giveaway_member_left();


-- Prize redemption extends Premium for a normal winner: narrow
-- transaction-local bypass in the CURRENT guard (is_support kept).
create or replace function public.guard_profile_privileges()
returns trigger language plpgsql security definer
set search_path to 'public' as $function$
begin
  if coalesce(current_setting('flash.applying_owner_claim', true), '') <> '1'
     and coalesce(current_setting('flash.giveaway_redeem', true), '') <> '1'
     and auth.uid() is not null and not public.is_owner_or_admin() then
    new.is_verified := old.is_verified;
    new.is_official := old.is_official;
    new.is_support := old.is_support;
    new.is_scam := old.is_scam;
    new.is_fake := old.is_fake;
    new.is_premium := old.is_premium;
    new.premium_until := old.premium_until;
    new.role := old.role;
    new.is_banned := old.is_banned;
    new.restricted_until := old.restricted_until;
    new.restriction_reason := old.restriction_reason;
    new.restrict_can_send := old.restrict_can_send;
    new.restrict_can_create := old.restrict_can_create;
    new.deleted_at := old.deleted_at;
    new.numeric_id := old.numeric_id;
  end if;
  new.updated_at := now();
  return new;
end $function$;

-- A9/A10 helpers: post the original giveaway / results channel
-- messages (media JSON mapped by the client to
-- TL_messageMediaGiveaway / TL_messageMediaGiveawayResults) and
-- auto-enter subscribers. Message kind stays 'service' (existing
-- kind constraint); media.kind carries the giveaway type.
create or replace function public.flash_giveaway_post_message(
  p_giveaway public.channel_giveaways, p_results boolean,
  p_winners uuid[], p_refunded boolean)
returns uuid language plpgsql security definer
set search_path to 'public' as $$
declare
  v_id uuid := gen_random_uuid();
  v_media jsonb;
  v_launch_seq bigint;
begin
  if p_results then
    select seq into v_launch_seq from public.messages
     where id = p_giveaway.message_id;
    v_media := jsonb_build_object(
      'kind', 'giveaway_results', 'type', 'giveaway_results',
      'giveaway_id', p_giveaway.id,
      'launch_message_id', p_giveaway.message_id,
      'launch_msg_seq', coalesce(v_launch_seq, 0),
      'winners', case when p_giveaway.winners_are_visible
                      then to_jsonb(coalesce(p_winners, '{}'::uuid[]))
                      else '[]'::jsonb end,
      'winners_count', coalesce(array_length(p_winners, 1), 0),
      'unclaimed_count', greatest(p_giveaway.winners_count
        - coalesce(array_length(p_winners, 1), 0), 0),
      'months', greatest(round(p_giveaway.premium_days / 30.0)::int, 1),
      'premium_days', p_giveaway.premium_days,
      'prize_description', p_giveaway.prize_description,
      'only_new_subscribers', p_giveaway.only_new_subscribers,
      'refunded', coalesce(p_refunded, false),
      'channel_id', p_giveaway.chat_id,
      'until_date', extract(epoch from p_giveaway.ends_at)::bigint);
  else
    v_media := jsonb_build_object(
      'kind', 'giveaway', 'type', 'giveaway',
      'giveaway_id', p_giveaway.id,
      'quantity', p_giveaway.winners_count,
      'months', greatest(round(p_giveaway.premium_days / 30.0)::int, 1),
      'premium_days', p_giveaway.premium_days,
      'only_new_subscribers', p_giveaway.only_new_subscribers,
      'winners_are_visible', p_giveaway.winners_are_visible,
      'prize_description', p_giveaway.prize_description,
      'channels', jsonb_build_array(p_giveaway.chat_id),
      'until_date', extract(epoch from p_giveaway.ends_at)::bigint);
  end if;
  insert into public.messages(id, chat_id, sender_id, text, kind, media)
  values (v_id, p_giveaway.chat_id, p_giveaway.created_by, '',
          'service', v_media);
  return v_id;
end $$;
revoke execute on function
  public.flash_giveaway_post_message(public.channel_giveaways,
                                      boolean, uuid[], boolean)
  from public, anon, authenticated;

-- A10: subscribing = participating (original semantics). New member
-- rows auto-enter active giveaways of that channel, subject to the
-- only-new rule; creator / banned / frozen never enter.
create or replace function public.flash_giveaway_member_joined()
returns trigger language plpgsql security definer
set search_path to 'public' as $$
begin
  if new.role <> 'banned' then
    insert into public.giveaway_participants(giveaway_id, user_id,
        status, joined_channel_at)
    select g.id, new.user_id, 'entered', coalesce(new.joined_at, now())
      from public.channel_giveaways g
     where g.chat_id = new.chat_id and g.status = 'active'
       and now() < g.ends_at and g.created_by <> new.user_id
       and (not g.only_new_subscribers
            or coalesce(new.joined_at, now()) >= g.created_at)
       and not exists (select 1 from public.profiles p
                        where p.id = new.user_id
                          and (p.is_banned or p.deleted_at is not null))
       and not public.account_frozen(new.user_id)
       and not public.economy_frozen(new.user_id)
    on conflict (giveaway_id, user_id) do update
      set status = 'entered', withdrawn_at = null,
          joined_channel_at = excluded.joined_channel_at
      where public.giveaway_participants.status = 'withdrawn';
  end if;
  return new;
end $$;
drop trigger if exists chat_members_giveaway_auto_enter
  on public.chat_members;
create trigger chat_members_giveaway_auto_enter
  after insert or update of role on public.chat_members
  for each row execute function public.flash_giveaway_member_joined();
-- ------------------------------------------------------------------
-- 5. Giveaway RPCs
-- ------------------------------------------------------------------
create or replace function public.flash_giveaway_create(
  p_chat uuid, p_winners integer, p_premium_days integer,
  p_ends_at timestamptz, p_only_new_subscribers boolean,
  p_idempotency_key text,
  p_winners_are_visible boolean default true,
  p_prize_description text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_cfg jsonb := public.flash_extra_config();
  v_key text := 'giveaway-create:' || auth.uid()::text || ':'
    || coalesce(nullif(left(trim(p_idempotency_key), 64), ''),
                gen_random_uuid()::text);
  v_existing public.channel_giveaways%rowtype;
  v_price bigint; v_total bigint; v_id uuid; v_bal bigint;
  v_row public.channel_giveaways%rowtype; v_msg uuid;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(auth.uid());
  if not coalesce((v_cfg->>'giveaways_enabled')::boolean, false) then
    raise exception 'giveaways_disabled'; end if;
  if not exists (select 1 from public.chats
                  where id = p_chat and type = 'channel'
                    and not is_closed) then
    raise exception 'channel_not_found'; end if;
  if not public.is_chat_admin(p_chat) then
    raise exception 'channel_admin_only'; end if;
  if exists (select 1 from public.giveaway_channel_settings
              where chat_id = p_chat and not giveaways_enabled) then
    raise exception 'giveaways_disabled_for_channel'; end if;
  if p_winners is null or p_winners < 1
     or p_winners > coalesce((v_cfg->>'giveaway_max_winners')::int, 100)
  then raise exception 'bad_winners_count'; end if;
  if p_ends_at is null or p_ends_at <= now() + interval '1 minute'
     or p_ends_at > now() + make_interval(days =>
          coalesce((v_cfg->>'giveaway_max_days_ahead')::int, 30))
  then raise exception 'bad_end_time'; end if;
  select (plan->>'stars')::bigint into v_price
    from jsonb_array_elements(coalesce(
      (select value from public.app_config where key = 'premium_plans'),
      '[]'::jsonb)) plan
   where (plan->>'days')::int = p_premium_days limit 1;
  if v_price is null or v_price <= 0 then
    raise exception 'bad_premium_plan'; end if;
  v_total := v_price * p_winners;

  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select * into v_existing from public.channel_giveaways
   where idempotency_key = v_key;
  if found then
    return jsonb_build_object('giveaway_id', v_existing.id,
      'status', v_existing.status, 'message_id', v_existing.message_id,
      'duplicate', true);
  end if;

  v_id := gen_random_uuid();
  perform public.flash_lock_balances(array[auth.uid()]);
  -- Escrow: spendable balance -> held_balance, in the same transaction
  -- as the giveaway row. Refund/revenue release it at cancel/draw.
  v_bal := public.flash_stars_move(auth.uid(), -v_total,
    'giveaway_escrow', 'channel_giveaway', v_id::text,
    v_key || ':escrow', 'giveaway premium escrow');
  update public.stars_balances
     set held_balance = held_balance + v_total, updated_at = now()
   where user_id = auth.uid();
  insert into public.channel_giveaways(id, chat_id, created_by,
      winners_count, premium_days, stars_per_slot, stars_total,
      stars_escrowed, only_new_subscribers, winners_are_visible,
      prize_description, ends_at, idempotency_key)
  values (v_id, p_chat, auth.uid(), p_winners, p_premium_days, v_price,
          v_total, v_total, coalesce(p_only_new_subscribers, false),
          coalesce(p_winners_are_visible, true),
          nullif(left(trim(coalesce(p_prize_description, '')), 500), ''),
          p_ends_at, v_key)
  returning * into v_row;
  -- Original semantics: existing subscribers participate when the
  -- giveaway is not new-subscribers-only (creator/banned/frozen out).
  if not coalesce(p_only_new_subscribers, false) then
    insert into public.giveaway_participants(giveaway_id, user_id,
        status, joined_channel_at)
    select v_id, m.user_id, 'entered', m.joined_at
      from public.chat_members m
     where m.chat_id = p_chat and m.role <> 'banned'
       and m.user_id <> auth.uid()
       and not exists (select 1 from public.profiles p
                        where p.id = m.user_id
                          and (p.is_banned or p.deleted_at is not null))
       and not public.account_frozen(m.user_id)
       and not public.economy_frozen(m.user_id)
    on conflict (giveaway_id, user_id) do nothing;
  end if;
  v_msg := public.flash_giveaway_post_message(v_row, false, null, false);
  update public.channel_giveaways set message_id = v_msg
   where id = v_id;
  perform public.flash_economy_event('giveaway_created',
    'channel_giveaway', v_id::text, jsonb_build_object(
      'chat_id', p_chat, 'winners', p_winners,
      'premium_days', p_premium_days, 'stars_total', v_total,
      'only_new_subscribers', coalesce(p_only_new_subscribers, false),
      'ends_at', p_ends_at));
  return jsonb_build_object('giveaway_id', v_id, 'status', 'active',
    'stars_total', v_total, 'balance', v_bal, 'message_id', v_msg,
    'duplicate', false);
end $$;

create or replace function public.flash_giveaway_enter(p_giveaway uuid)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_g public.channel_giveaways%rowtype;
  v_joined timestamptz; v_role text;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(auth.uid());
  select * into v_g from public.channel_giveaways
   where id = p_giveaway for update;
  if not found then raise exception 'giveaway_not_found'; end if;
  if v_g.status <> 'active' or now() >= v_g.ends_at then
    raise exception 'giveaway_closed'; end if;
  select role, joined_at into v_role, v_joined
    from public.chat_members
   where chat_id = v_g.chat_id and user_id = auth.uid();
  if not found or v_role = 'banned' then
    raise exception 'not_subscribed'; end if;
  if v_g.created_by = auth.uid() then
    raise exception 'creator_cannot_enter'; end if;
  if v_g.only_new_subscribers and v_joined < v_g.created_at then
    raise exception 'new_subscribers_only'; end if;
  insert into public.giveaway_participants(giveaway_id, user_id,
      status, joined_channel_at)
  values (p_giveaway, auth.uid(), 'entered', v_joined)
  on conflict (giveaway_id, user_id) do update
    set status = 'entered', joined_channel_at = excluded.joined_channel_at,
        entered_at = now(), withdrawn_at = null
    where public.giveaway_participants.status = 'withdrawn';
  if not found then
    return jsonb_build_object('ok', true, 'entered', true,
                              'duplicate', true);
  end if;
  return jsonb_build_object('ok', true, 'entered', true,
                            'duplicate', false);
end $$;

create or replace function public.flash_giveaway_get(p_giveaway uuid)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_g public.channel_giveaways%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_g from public.channel_giveaways where id = p_giveaway;
  if not found then raise exception 'giveaway_not_found'; end if;
  return to_jsonb(v_g) - 'idempotency_key' - 'draw_seed'
    || jsonb_build_object(
      'participants_count', (select count(*) from
        public.giveaway_participants
        where giveaway_id = p_giveaway and status in ('entered','won','lost')),
      'my_status', (select status from public.giveaway_participants
                     where giveaway_id = p_giveaway
                       and user_id = auth.uid()),
      'winners', coalesce((select jsonb_agg(jsonb_build_object(
            'user_id', p.id, 'username', p.username,
            'display_name', p.display_name) order by gp.entered_at)
          from public.giveaway_participants gp
          join public.profiles p on p.id = gp.user_id
         where gp.giveaway_id = p_giveaway and gp.status = 'won'),
        '[]'::jsonb));
end $$;

create or replace function public.flash_giveaway_list_for_chat(
  p_chat uuid, p_limit integer default 20)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(x order by x.created_at desc)
    from (select g.id, g.chat_id, g.winners_count, g.winners_drawn,
                 g.premium_days, g.only_new_subscribers, g.status,
                 g.ends_at, g.created_at,
                 (select count(*) from public.giveaway_participants gp
                   where gp.giveaway_id = g.id
                     and gp.status = 'entered') as participants_count,
                 (select gp.status from public.giveaway_participants gp
                   where gp.giveaway_id = g.id
                     and gp.user_id = auth.uid()) as my_status
            from public.channel_giveaways g
           where g.chat_id = p_chat
           order by g.created_at desc
           limit least(greatest(coalesce(p_limit, 20), 1), 100)) x),
    '[]'::jsonb);
end $$;

-- Shared escrow release: unused slots refund the creator, used slots
-- are platform revenue to the owner account. Caller holds giveaway lock.
create or replace function public.flash_giveaway_release_escrow(
  p_giveaway public.channel_giveaways, p_used_slots integer,
  p_key text)
returns void language plpgsql security definer
set search_path to 'public' as $$
declare
  v_used bigint := p_giveaway.stars_per_slot * p_used_slots;
  v_refund bigint := p_giveaway.stars_escrowed - v_used;
  v_owner uuid := public.flash_platform_owner();
begin
  if p_giveaway.stars_escrowed <= 0 then return; end if;
  perform public.flash_lock_balances(
    array[p_giveaway.created_by, v_owner]);
  update public.stars_balances
     set held_balance = held_balance - p_giveaway.stars_escrowed,
         updated_at = now()
   where user_id = p_giveaway.created_by
     and held_balance >= p_giveaway.stars_escrowed;
  if not found then raise exception 'escrow_missing'; end if;
  if v_refund > 0 then
    perform public.flash_stars_move(p_giveaway.created_by, v_refund,
      'giveaway_refund', 'channel_giveaway', p_giveaway.id::text,
      p_key || ':refund', 'giveaway unused premium slots refund');
  end if;
  if v_used > 0 and v_owner is not null
     and v_owner <> p_giveaway.created_by then
    perform public.flash_stars_move(v_owner, v_used,
      'giveaway_revenue', 'channel_giveaway', p_giveaway.id::text,
      p_key || ':revenue', 'giveaway premium slots revenue');
  elsif v_used > 0 and v_owner is null then
    perform public.flash_stars_move(p_giveaway.created_by, v_used,
      'giveaway_refund', 'channel_giveaway', p_giveaway.id::text,
      p_key || ':no-owner-return', 'giveaway slots return (no owner)');
  elsif v_used > 0 and v_owner = p_giveaway.created_by then
    -- Owner ran the giveaway: used slots return to the owner balance
    -- (net zero) so escrow never strands Stars.
    perform public.flash_stars_move(v_owner, v_used,
      'giveaway_refund', 'channel_giveaway', p_giveaway.id::text,
      p_key || ':owner-return', 'giveaway owner slots return');
  end if;
  update public.channel_giveaways set stars_escrowed = 0,
         updated_at = now() where id = p_giveaway.id;
end $$;
revoke execute on function
  public.flash_giveaway_release_escrow(public.channel_giveaways,
                                        integer, text)
  from public, anon, authenticated;

-- Lazy draw: any authenticated user after ends_at, channel admin or
-- platform admin may force early. Idempotent once completed.
create or replace function public.flash_giveaway_draw(p_giveaway uuid)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_g public.channel_giveaways%rowtype;
  v_seed text; v_winners uuid[]; v_expiry timestamptz;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_g from public.channel_giveaways
   where id = p_giveaway for update;
  if not found then raise exception 'giveaway_not_found'; end if;
  if v_g.status = 'completed' then
    return jsonb_build_object('giveaway_id', v_g.id,
      'status', 'completed', 'winners_drawn', v_g.winners_drawn,
      'duplicate', true);
  end if;
  if v_g.status <> 'active' then
    raise exception 'giveaway_not_active'; end if;
  if now() < v_g.ends_at and not public.is_owner_or_admin() then
    raise exception 'giveaway_not_due'; end if;

  update public.channel_giveaways set status = 'drawing',
         updated_at = now() where id = p_giveaway;
  -- Re-validate eligibility at draw time: still subscribed, not
  -- banned/frozen, new-subscriber rule still holds.
  update public.giveaway_participants gp
     set status = 'disqualified'
   where gp.giveaway_id = p_giveaway and gp.status = 'entered'
     and (not exists (select 1 from public.chat_members m
                       where m.chat_id = v_g.chat_id
                         and m.user_id = gp.user_id
                         and m.role <> 'banned')
          or exists (select 1 from public.profiles p
                      where p.id = gp.user_id
                        and (p.is_banned or p.deleted_at is not null))
          or public.account_frozen(gp.user_id)
          or (v_g.only_new_subscribers
              and coalesce(gp.joined_channel_at, 'epoch'::timestamptz)
                  < v_g.created_at));

  v_seed := encode(extensions.gen_random_bytes(32), 'hex');
  select coalesce(array_agg(user_id), '{}'::uuid[]) into v_winners
    from (select user_id from public.giveaway_participants
           where giveaway_id = p_giveaway and status = 'entered'
           order by md5(v_seed || ':' || user_id::text)
           limit v_g.winners_count) w;

  update public.giveaway_participants
     set status = case when user_id = any (v_winners)
                       then 'won' else 'lost' end
   where giveaway_id = p_giveaway and status = 'entered';

  v_expiry := now() + make_interval(days => coalesce(
    (public.flash_extra_config()->>'giveaway_prize_expiry_days')::int, 90));
  insert into public.giveaway_prize_codes(giveaway_id, winner_id,
      premium_days, expires_at)
  select p_giveaway, w, v_g.premium_days, v_expiry
    from unnest(v_winners) w
  on conflict (giveaway_id, winner_id) do nothing;

  perform public.flash_giveaway_release_escrow(
    v_g, coalesce(array_length(v_winners, 1), 0),
    'giveaway-draw:' || p_giveaway::text);
  update public.channel_giveaways
     set status = 'completed', drawn_at = now(), draw_seed = v_seed,
         winners_drawn = coalesce(array_length(v_winners, 1), 0),
         updated_at = now()
   where id = p_giveaway;
  begin
    update public.channel_giveaways
       set results_message_id = public.flash_giveaway_post_message(
             v_g, true, v_winners, false)
     where id = p_giveaway;
  exception when others then
    perform public.flash_economy_event('giveaway_results_msg_failed',
      'channel_giveaway', p_giveaway::text,
      jsonb_build_object('error', sqlerrm));
  end;
  perform public.flash_economy_event('giveaway_drawn',
    'channel_giveaway', p_giveaway::text, jsonb_build_object(
      'chat_id', v_g.chat_id, 'winners', to_jsonb(v_winners),
      'winners_drawn', coalesce(array_length(v_winners, 1), 0),
      'seed', v_seed));
  return jsonb_build_object('giveaway_id', p_giveaway,
    'status', 'completed',
    'winners_drawn', coalesce(array_length(v_winners, 1), 0),
    'winners', to_jsonb(v_winners), 'duplicate', false);
end $$;

create or replace function public.flash_giveaway_cancel(
  p_giveaway uuid, p_reason text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_g public.channel_giveaways%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_g from public.channel_giveaways
   where id = p_giveaway for update;
  if not found then raise exception 'giveaway_not_found'; end if;
  if not public.is_chat_admin(v_g.chat_id)
     and not public.is_owner_or_admin() then
    raise exception 'channel_admin_only'; end if;
  if v_g.status = 'cancelled' then
    return jsonb_build_object('giveaway_id', v_g.id,
      'status', 'cancelled', 'duplicate', true);
  end if;
  if v_g.status <> 'active' then
    raise exception 'giveaway_not_active'; end if;
  perform public.flash_giveaway_release_escrow(v_g, 0,
    'giveaway-cancel:' || p_giveaway::text);
  update public.channel_giveaways
     set status = 'cancelled', cancelled_by = auth.uid(),
         cancelled_at = now(),
         cancel_reason = left(nullif(trim(coalesce(p_reason, '')), ''), 500),
         updated_at = now()
   where id = p_giveaway;
  begin
    update public.channel_giveaways
       set results_message_id = public.flash_giveaway_post_message(
             v_g, true, '{}'::uuid[], true)
     where id = p_giveaway;
  exception when others then null;
  end;
  perform public.flash_economy_event('giveaway_cancelled',
    'channel_giveaway', p_giveaway::text, jsonb_build_object(
      'chat_id', v_g.chat_id, 'reason', p_reason,
      'refunded', v_g.stars_escrowed));
  if public.is_owner_or_admin() then
    perform public.admin_audit('cancel_giveaway', 'channel_giveaway',
      p_giveaway::text, jsonb_build_object('reason', p_reason));
  end if;
  return jsonb_build_object('giveaway_id', p_giveaway,
    'status', 'cancelled', 'refunded', v_g.stars_escrowed,
    'duplicate', false);
end $$;

create or replace function public.flash_giveaway_my_prizes()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(jsonb_build_object(
        'prize_id', pc.id, 'giveaway_id', pc.giveaway_id,
        'chat_id', g.chat_id, 'premium_days', pc.premium_days,
        'status', pc.status, 'code_hint', pc.code_hint,
        'issued_at', pc.issued_at, 'expires_at', pc.expires_at,
        'redeemed_at', pc.redeemed_at) order by pc.issued_at desc)
      from public.giveaway_prize_codes pc
      join public.channel_giveaways g on g.id = pc.giveaway_id
     where pc.winner_id = auth.uid()), '[]'::jsonb);
end $$;

-- Internal: apply a locked prize row to a user, extending Premium.
create or replace function public.flash_giveaway_apply_prize(
  p_prize public.giveaway_prize_codes, p_user uuid)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_until timestamptz;
begin
  perform public.flash_assert_can_spend(p_user);
  if p_prize.status not in ('issued', 'code_issued') then
    raise exception 'prize_not_redeemable'; end if;
  if now() > p_prize.expires_at then
    update public.giveaway_prize_codes set status = 'expired'
     where id = p_prize.id;
    return jsonb_build_object('ok', false, 'status', 'expired',
      'prize_id', p_prize.id);
  end if;
  perform set_config('flash.giveaway_redeem', '1', true);
  update public.profiles
     set is_premium = true,
         premium_until = greatest(now(),
             coalesce(premium_until, now()))
           + make_interval(days => p_prize.premium_days)
   where id = p_user
  returning premium_until into v_until;
  update public.giveaway_prize_codes
     set status = 'redeemed', redeemed_at = now(), redeemed_by = p_user
   where id = p_prize.id;
  perform public.flash_economy_event('giveaway_prize_redeemed',
    'giveaway_prize', p_prize.id::text, jsonb_build_object(
      'giveaway_id', p_prize.giveaway_id, 'winner_id', p_prize.winner_id,
      'redeemed_by', p_user, 'premium_days', p_prize.premium_days,
      'premium_until', v_until));
  return jsonb_build_object('ok', true, 'prize_id', p_prize.id,
    'premium_days', p_prize.premium_days, 'premium_until', v_until);
end $$;
revoke execute on function
  public.flash_giveaway_apply_prize(public.giveaway_prize_codes, uuid)
  from public, anon, authenticated;

create or replace function public.flash_giveaway_redeem_prize(
  p_prize uuid)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_p public.giveaway_prize_codes%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_p from public.giveaway_prize_codes
   where id = p_prize for update;
  if not found or v_p.winner_id <> auth.uid() then
    raise exception 'prize_not_found'; end if;
  return public.flash_giveaway_apply_prize(v_p, auth.uid());
end $$;

-- Winner may mint one shareable one-time code (original Premium gift
-- link screen). Plain code is returned once; only its hash is stored.
-- Re-issuing replaces the previous code.
create or replace function public.flash_giveaway_issue_code(p_prize uuid)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_p public.giveaway_prize_codes%rowtype;
  v_code text;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_p from public.giveaway_prize_codes
   where id = p_prize for update;
  if not found or v_p.winner_id <> auth.uid() then
    raise exception 'prize_not_found'; end if;
  if v_p.status not in ('issued', 'code_issued') then
    raise exception 'prize_not_redeemable'; end if;
  if now() > v_p.expires_at then raise exception 'prize_expired'; end if;
  v_code := 'FLASH-' || upper(encode(extensions.gen_random_bytes(10), 'hex'));
  update public.giveaway_prize_codes
     set status = 'code_issued',
         code_hash = encode(sha256(v_code::bytea), 'hex'),
         code_hint = right(v_code, 4)
   where id = p_prize;
  perform public.flash_economy_event('giveaway_code_issued',
    'giveaway_prize', p_prize::text,
    jsonb_build_object('giveaway_id', v_p.giveaway_id));
  return jsonb_build_object('prize_id', p_prize, 'code', v_code,
    'expires_at', v_p.expires_at);
end $$;

create or replace function public.flash_giveaway_redeem_code(p_code text)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_p public.giveaway_prize_codes%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_p from public.giveaway_prize_codes
   where code_hash = encode(sha256(
           upper(trim(coalesce(p_code, '')))::bytea), 'hex')
   for update;
  if not found then raise exception 'prize_not_found'; end if;
  return public.flash_giveaway_apply_prize(v_p, auth.uid());
end $$;


-- A4: original getGiveawayInfo{peer,msg_id} resolution. Returns the
-- giveaway + my participation/prize + winners (visible rule) +
-- activated/refunded for TL_payments_giveawayInfo(Results).
create or replace function public.flash_giveaway_info_for_message(
  p_chat uuid, p_message uuid)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_g public.channel_giveaways%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_g from public.channel_giveaways
   where chat_id = p_chat
     and (message_id = p_message or results_message_id = p_message)
   order by created_at desc limit 1;
  if not found then raise exception 'giveaway_not_found'; end if;
  return to_jsonb(v_g) - 'idempotency_key' - 'draw_seed'
    || jsonb_build_object(
      'participants_count', (select count(*) from
        public.giveaway_participants
        where giveaway_id = v_g.id
          and status in ('entered','won','lost')),
      'my_status', (select status from public.giveaway_participants
                     where giveaway_id = v_g.id
                       and user_id = auth.uid()),
      'my_joined_channel_at', (select joined_at
        from public.chat_members
        where chat_id = v_g.chat_id and user_id = auth.uid()),
      'is_subscribed', exists (select 1 from public.chat_members
        where chat_id = v_g.chat_id and user_id = auth.uid()
          and role <> 'banned'),
      'is_channel_admin', public.is_chat_admin(v_g.chat_id),
      'my_prize', (select jsonb_build_object(
            'prize_id', pc.id, 'status', pc.status,
            'premium_days', pc.premium_days,
            'issued_at', pc.issued_at, 'expires_at', pc.expires_at,
            'redeemed_at', pc.redeemed_at)
          from public.giveaway_prize_codes pc
         where pc.giveaway_id = v_g.id and pc.winner_id = auth.uid()),
      'winners', case when v_g.winners_are_visible
                        or v_g.created_by = auth.uid()
                        or public.is_owner_or_admin()
                      then coalesce((select jsonb_agg(jsonb_build_object(
                            'user_id', p.id, 'username', p.username,
                            'display_name', p.display_name)
                            order by gp.entered_at)
                          from public.giveaway_participants gp
                          join public.profiles p on p.id = gp.user_id
                         where gp.giveaway_id = v_g.id
                           and gp.status = 'won'), '[]'::jsonb)
                      else '[]'::jsonb end,
      'activated_count', (select count(*) from
        public.giveaway_prize_codes
        where giveaway_id = v_g.id and status = 'redeemed'),
      'refunded', v_g.status = 'cancelled');
end $$;

-- A5: original checkGiftCode{slug}; slug = prize uuid, winner-bound
-- (a leaked slug is useless to anyone else; never returns code_hash).
create or replace function public.flash_giveaway_prize_by_slug(
  p_prize uuid)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_p public.giveaway_prize_codes%rowtype; v_g record;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_p from public.giveaway_prize_codes where id = p_prize;
  if not found then raise exception 'prize_not_found'; end if;
  select chat_id, message_id into v_g from public.channel_giveaways
   where id = v_p.giveaway_id;
  return jsonb_build_object(
    'prize_id', v_p.id, 'giveaway_id', v_p.giveaway_id,
    'chat_id', v_g.chat_id, 'message_id', v_g.message_id,
    'premium_days', v_p.premium_days, 'status', v_p.status,
    'issued_at', v_p.issued_at, 'expires_at', v_p.expires_at,
    'redeemed_at', v_p.redeemed_at,
    'mine', v_p.winner_id = auth.uid());
end $$;

-- ---------- Admin RPCs ----------
-- A2: config is owner-only; channel switch/cancel/reads admin.
create or replace function public.admin_set_extra_features_config(
  p_config jsonb)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_cfg jsonb;
begin
  perform public.owner_assert();
  if p_config is null or jsonb_typeof(p_config) <> 'object' then
    raise exception 'bad_config'; end if;
  v_cfg := public.flash_extra_config() || p_config;
  if coalesce((v_cfg->>'marketplace_commission_bps')::int, -1)
       not between 0 and 3000
     or coalesce((v_cfg->>'marketplace_commission_bps')::int, 0) % 10 <> 0
     or coalesce((v_cfg->>'marketplace_min_price_stars')::bigint, 0) < 1
     or coalesce((v_cfg->>'marketplace_max_price_stars')::bigint, 0)
       < coalesce((v_cfg->>'marketplace_min_price_stars')::bigint, 1)
     or coalesce((v_cfg->>'marketplace_max_active_listings')::int, 0)
       not between 1 and 1000
     or coalesce((v_cfg->>'giveaway_max_winners')::int, 0)
       not between 1 and 1000
     or coalesce((v_cfg->>'giveaway_max_days_ahead')::int, 0)
       not between 1 and 365
     or coalesce((v_cfg->>'giveaway_prize_expiry_days')::int, 0)
       not between 1 and 3650
  then raise exception 'bad_config'; end if;
  insert into public.app_config(key, value, updated_at)
  values ('extra_features', v_cfg, now())
  on conflict (key) do update set value = excluded.value,
    updated_at = now();
  update public.feature_flags
     set is_enabled = coalesce((v_cfg->>'giveaways_enabled')::boolean,
                               false),
         updated_at = now()
   where key = 'channel_giveaways';
  perform public.admin_audit('set_extra_features_config', 'app_config',
    'extra_features', v_cfg);
  return v_cfg;
end $$;

create or replace function public.admin_giveaway_stats()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  perform public.admin_assert();
  return jsonb_build_object(
    'config', public.flash_extra_config(),
    'giveaways_active', (select count(*) from public.channel_giveaways
                          where status = 'active'),
    'giveaways_completed', (select count(*)
                              from public.channel_giveaways
                             where status = 'completed'),
    'giveaways_cancelled', (select count(*)
                              from public.channel_giveaways
                             where status = 'cancelled'),
    'participants_entered', (select count(*)
                               from public.giveaway_participants
                              where status = 'entered'),
    'prizes_issued', (select count(*) from public.giveaway_prize_codes
                       where status in ('issued','code_issued')),
    'prizes_redeemed', (select count(*) from public.giveaway_prize_codes
                         where status = 'redeemed'),
    'giveaway_escrow_held_stars',
      (select coalesce(sum(stars_escrowed), 0)
         from public.channel_giveaways where status = 'active'));
end $$;
create or replace function public.admin_giveaways_list(
  p_status text default null, p_limit integer default 100)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  perform public.admin_assert();
  return coalesce((select jsonb_agg(x order by x.created_at desc)
    from (select g.id, g.chat_id, g.created_by, g.winners_count,
                 g.winners_drawn, g.premium_days, g.stars_per_slot,
                 g.stars_total, g.stars_escrowed,
                 g.only_new_subscribers, g.winners_are_visible,
                 g.prize_description, g.status, g.ends_at, g.drawn_at,
                 g.cancelled_by, g.cancelled_at, g.cancel_reason,
                 g.message_id, g.results_message_id, g.created_at,
                 c.title as chat_title, c.username as chat_username,
                 coalesce((select s.giveaways_enabled
                             from public.giveaway_channel_settings s
                            where s.chat_id = g.chat_id), true)
                   as channel_enabled,
                 (select count(*) from public.giveaway_participants gp
                   where gp.giveaway_id = g.id
                     and gp.status = 'entered') as participants_count
            from public.channel_giveaways g
            join public.chats c on c.id = g.chat_id
           where p_status is null or g.status = p_status
           order by g.created_at desc
           limit least(greatest(coalesce(p_limit, 100), 1), 500)) x),
    '[]'::jsonb);
end $$;

create or replace function public.admin_giveaway_detail(p_giveaway uuid)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_g public.channel_giveaways%rowtype;
begin
  perform public.admin_assert();
  select * into v_g from public.channel_giveaways where id = p_giveaway;
  if not found then raise exception 'giveaway_not_found'; end if;
  return (to_jsonb(v_g) - 'idempotency_key') || jsonb_build_object(
    'channel_enabled', coalesce((select s.giveaways_enabled
        from public.giveaway_channel_settings s
       where s.chat_id = v_g.chat_id), true),
    'creator_username', (select username from public.profiles
                          where id = v_g.created_by),
    'chat_title', (select title from public.chats where id = v_g.chat_id),
    'chat_username', (select username from public.chats
                       where id = v_g.chat_id),
    'events', coalesce((select jsonb_agg(jsonb_build_object(
          'action', e.action, 'actor_id', e.actor_id,
          'details', e.details, 'created_at', e.created_at)
        order by e.created_at)
        from public.flash_economy_events e
       where e.target_type = 'channel_giveaway'
         and e.target_id = p_giveaway::text), '[]'::jsonb),
    'participants', coalesce((select jsonb_agg(jsonb_build_object(
          'user_id', p.id, 'username', p.username,
          'display_name', p.display_name, 'status', gp.status,
          'entered_at', gp.entered_at,
          'joined_channel_at', gp.joined_channel_at)
        order by gp.entered_at)
        from public.giveaway_participants gp
        join public.profiles p on p.id = gp.user_id
       where gp.giveaway_id = p_giveaway), '[]'::jsonb),
    'prizes', coalesce((select jsonb_agg(jsonb_build_object(
          'prize_id', pc.id, 'winner_id', pc.winner_id,
          'winner_username', (select username from public.profiles
                               where id = pc.winner_id),
          'premium_days', pc.premium_days, 'status', pc.status,
          'expires_at', pc.expires_at, 'redeemed_at', pc.redeemed_at,
          'redeemed_by', pc.redeemed_by) order by pc.issued_at)
        from public.giveaway_prize_codes pc
       where pc.giveaway_id = p_giveaway), '[]'::jsonb));
end $$;

create or replace function public.admin_giveaway_set_channel_enabled(
  p_chat uuid, p_enabled boolean)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
begin
  perform public.admin_assert();
  if not exists (select 1 from public.chats
                  where id = p_chat and type = 'channel') then
    raise exception 'channel_not_found'; end if;
  insert into public.giveaway_channel_settings(chat_id,
      giveaways_enabled, updated_by, updated_at)
  values (p_chat, coalesce(p_enabled, true), auth.uid(), now())
  on conflict (chat_id) do update
    set giveaways_enabled = excluded.giveaways_enabled,
        updated_by = auth.uid(), updated_at = now();
  perform public.admin_audit('set_channel_giveaways_enabled', 'chat',
    p_chat::text, jsonb_build_object('enabled', p_enabled));
  return jsonb_build_object('chat_id', p_chat,
    'giveaways_enabled', coalesce(p_enabled, true));
end $$;

-- A8: owner-only revoke of unredeemed prizes (audited, no escrow
-- movement: escrow was already released at draw).
create or replace function public.admin_giveaway_revoke_prizes(
  p_giveaway uuid, p_reason text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_count integer;
begin
  perform public.owner_assert();
  if not exists (select 1 from public.channel_giveaways
                  where id = p_giveaway) then
    raise exception 'giveaway_not_found'; end if;
  update public.giveaway_prize_codes set status = 'revoked'
   where giveaway_id = p_giveaway
     and status in ('issued', 'code_issued');
  get diagnostics v_count = row_count;
  perform public.flash_economy_event('giveaway_prizes_revoked',
    'channel_giveaway', p_giveaway::text,
    jsonb_build_object('revoked', v_count, 'reason', p_reason));
  perform public.admin_audit('revoke_giveaway_prizes',
    'channel_giveaway', p_giveaway::text,
    jsonb_build_object('revoked', v_count, 'reason', p_reason));
  return jsonb_build_object('giveaway_id', p_giveaway,
    'revoked', v_count);
end $$;

-- Realtime: giveaway state reaches channel/admin screens live
-- (messages/chat_members already published).
do $$
declare t text;
begin
  foreach t in array array['channel_giveaways',
      'giveaway_participants', 'giveaway_prize_codes',
      'giveaway_channel_settings'] loop
    if not exists (select 1 from pg_publication_tables
                    where pubname = 'supabase_realtime'
                      and schemaname = 'public' and tablename = t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
  end loop;
end $$;

-- Grants: authenticated only, never anon.
revoke execute on function
  public.flash_giveaway_create(uuid, integer, integer, timestamptz,
                               boolean, text, boolean, text),
  public.flash_giveaway_enter(uuid),
  public.flash_giveaway_get(uuid),
  public.flash_giveaway_list_for_chat(uuid, integer),
  public.flash_giveaway_draw(uuid),
  public.flash_giveaway_cancel(uuid, text),
  public.flash_giveaway_my_prizes(),
  public.flash_giveaway_redeem_prize(uuid),
  public.flash_giveaway_issue_code(uuid),
  public.flash_giveaway_redeem_code(text),
  public.flash_giveaway_info_for_message(uuid, uuid),
  public.flash_giveaway_prize_by_slug(uuid),
  public.admin_set_extra_features_config(jsonb),
  public.admin_giveaway_stats(),
  public.admin_giveaways_list(text, integer),
  public.admin_giveaway_detail(uuid),
  public.admin_giveaway_set_channel_enabled(uuid, boolean),
  public.admin_giveaway_revoke_prizes(uuid, text)
  from public, anon;
grant execute on function
  public.flash_giveaway_create(uuid, integer, integer, timestamptz,
                               boolean, text, boolean, text),
  public.flash_giveaway_enter(uuid),
  public.flash_giveaway_get(uuid),
  public.flash_giveaway_list_for_chat(uuid, integer),
  public.flash_giveaway_draw(uuid),
  public.flash_giveaway_cancel(uuid, text),
  public.flash_giveaway_my_prizes(),
  public.flash_giveaway_redeem_prize(uuid),
  public.flash_giveaway_issue_code(uuid),
  public.flash_giveaway_redeem_code(text),
  public.flash_giveaway_info_for_message(uuid, uuid),
  public.flash_giveaway_prize_by_slug(uuid),
  public.admin_set_extra_features_config(jsonb),
  public.admin_giveaway_stats(),
  public.admin_giveaways_list(text, integer),
  public.admin_giveaway_detail(uuid),
  public.admin_giveaway_set_channel_enabled(uuid, boolean),
  public.admin_giveaway_revoke_prizes(uuid, text)
  to authenticated;

revoke execute on function public.flash_giveaway_member_joined(),
  public.flash_giveaway_member_left()
  from public, anon, authenticated;

commit;
