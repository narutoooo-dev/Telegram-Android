-- 202612260003: internal Stars marketplace (fixed price, atomic,
-- commission 0% until owner sets it in Admin, audit, banned/frozen
-- cannot list/buy, auction/offers deferred honestly, no TON) +
-- flash_username_listing + Stars history channel-name privacy.
-- Telegram project iupoiaczrjmuuiqawziy only. Original screens only.

begin;

-- ------------------------------------------------------------------
-- 0. Config + feature flags (seeded OFF; Admin flips after beta test)
-- ------------------------------------------------------------------
insert into public.app_config(key, value) values
  ('extra_features', jsonb_build_object(
     'giveaways_enabled', false,
     'marketplace_enabled', true,
     'giveaway_max_winners', 50,
     'giveaway_max_days_ahead', 30,
     'giveaway_prize_expiry_days', 90,
     'marketplace_commission_bps', 0,
     'marketplace_min_price_stars', 10,
     'marketplace_max_price_stars', 1000000,
     'marketplace_max_active_listings', 20,
     'marketplace_bid_increment_bps', 100,
     'marketplace_auction_max_days', 30))
on conflict (key) do update set value =
  public.app_config.value || jsonb_build_object(
     'marketplace_enabled', true,
     'marketplace_commission_bps',
       coalesce((public.app_config.value->>'marketplace_commission_bps')::int, 0),
     'marketplace_min_price_stars',
       coalesce((public.app_config.value->>'marketplace_min_price_stars')::bigint, 10),
     'marketplace_max_price_stars',
       coalesce((public.app_config.value->>'marketplace_max_price_stars')::bigint, 1000000),
     'marketplace_max_active_listings',
       coalesce((public.app_config.value->>'marketplace_max_active_listings')::int, 20)),
  updated_at = now();

insert into public.feature_flags(key, description, is_enabled,
                                 audience, rollout_percent) values
  ('internal_marketplace',
   'Internal Stars marketplace for collectible gifts and usernames',
   true, 'beta', 100)
on conflict (key) do update set is_enabled = true,
  audience = 'beta', rollout_percent = 100, updated_at = now();

-- ------------------------------------------------------------------
-- 1. Ledger kinds for giveaways + marketplace
-- ------------------------------------------------------------------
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
create or replace function public.flash_extra_config()
returns jsonb language sql stable security definer
set search_path to 'public' as $$
  select jsonb_build_object(
      'giveaways_enabled', false, 'marketplace_enabled', true,
      'giveaway_max_winners', 50, 'giveaway_max_days_ahead', 30,
      'giveaway_prize_expiry_days', 90,
      'marketplace_commission_bps', 0,
      'marketplace_min_price_stars', 10,
      'marketplace_max_price_stars', 1000000,
      'marketplace_max_active_listings', 20,
      'marketplace_bid_increment_bps', 100,
      'marketplace_auction_max_days', 30)
    || coalesce((select value from public.app_config
                  where key = 'extra_features'), '{}'::jsonb);
$$;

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

revoke execute on function public.flash_extra_config(),
  public.flash_economy_event(text, text, text, jsonb),
  public.flash_assert_can_spend(uuid),
  public.flash_lock_balances(uuid[]),
  public.flash_stars_move(uuid, bigint, text, text, text, text, text),
  public.flash_platform_owner()
  from public, anon, authenticated;

-- ------------------------------------------------------------------
-- 6. Internal marketplace tables (Stars only, no TON)
-- ------------------------------------------------------------------
create table if not exists public.marketplace_listings (
  id               uuid primary key default gen_random_uuid(),
  seller_id        uuid not null references public.profiles(id),
  item_type        text not null check (item_type in ('gift','username')),
  ownership_id     uuid references public.gift_ownership(id)
                     on delete cascade,
  username         text references public.premium_usernames(username)
                     on delete cascade,
  sale_type        text not null check (sale_type in ('fixed','auction')),
  price_stars      bigint not null check (price_stars > 0),
  current_bid_stars bigint check (current_bid_stars is null
                                  or current_bid_stars > 0),
  current_bidder_id uuid references public.profiles(id),
  commission_bps   integer not null
                     check (commission_bps between 0 and 3000),
  status           text not null default 'active'
                     check (status in ('active','sold','cancelled',
                                       'expired')),
  ends_at          timestamptz,
  buyer_id         uuid references public.profiles(id),
  final_price_stars bigint check (final_price_stars is null
                                  or final_price_stars > 0),
  commission_stars bigint check (commission_stars is null
                                 or commission_stars >= 0),
  idempotency_key  text not null unique
                     check (char_length(idempotency_key) between 8 and 160),
  created_at       timestamptz not null default now(),
  updated_at       timestamptz not null default now(),
  sold_at          timestamptz,
  check ((item_type = 'gift') = (ownership_id is not null)),
  check ((item_type = 'username') = (username is not null)),
  check (sale_type <> 'auction' or ends_at is not null)
);
create unique index if not exists marketplace_listings_gift_active_uq
  on public.marketplace_listings(ownership_id) where status = 'active';
create unique index if not exists marketplace_listings_username_active_uq
  on public.marketplace_listings(username) where status = 'active';
create index if not exists marketplace_listings_browse_idx
  on public.marketplace_listings(status, item_type, price_stars);
create index if not exists marketplace_listings_seller_idx
  on public.marketplace_listings(seller_id, status);

create table if not exists public.marketplace_bids (
  id              uuid primary key default gen_random_uuid(),
  listing_id      uuid not null references public.marketplace_listings(id)
                    on delete cascade,
  bidder_id       uuid not null references public.profiles(id),
  amount_stars    bigint not null check (amount_stars > 0),
  status          text not null default 'active'
                    check (status in ('active','outbid','won','refunded',
                                      'cancelled')),
  idempotency_key text not null unique
                    check (char_length(idempotency_key) between 8 and 160),
  created_at      timestamptz not null default now()
);
create index if not exists marketplace_bids_listing_idx
  on public.marketplace_bids(listing_id, amount_stars desc);

alter table public.marketplace_listings enable row level security;
alter table public.marketplace_bids enable row level security;
drop policy if exists marketplace_listings_read
  on public.marketplace_listings;
create policy marketplace_listings_read on public.marketplace_listings
  for select to authenticated using (
    status = 'active' or seller_id = auth.uid()
    or buyer_id = auth.uid() or current_bidder_id = auth.uid()
    or public.is_owner_or_admin());
drop policy if exists marketplace_bids_read on public.marketplace_bids;
create policy marketplace_bids_read on public.marketplace_bids
  for select to authenticated using (
    bidder_id = auth.uid() or public.is_owner_or_admin()
    or exists (select 1 from public.marketplace_listings l
                where l.id = listing_id and l.seller_id = auth.uid()));
revoke insert, update, delete on public.marketplace_listings,
  public.marketplace_bids from anon, authenticated;

-- Listing JSON shared by browse/detail/my-listings.
create or replace function public.flash_marketplace_listing_json(
  p_listing public.marketplace_listings)
returns jsonb language sql stable security definer
set search_path to 'public' as $$
  select to_jsonb(p_listing) - 'idempotency_key'
    || jsonb_build_object(
      'seller', (select jsonb_build_object('id', p.id,
                    'username', p.username,
                    'display_name', p.display_name)
                   from public.profiles p
                  where p.id = p_listing.seller_id),
      'gift', case when p_listing.item_type = 'gift' then
                (select jsonb_build_object(
                    'ownership_id', o.id, 'slug', g.slug,
                    'name', g.name, 'serial_number', o.serial_number,
                    'animation_url', g.animation_url,
                    'preview_url', g.preview_url, 'rarity', g.rarity)
                   from public.gift_ownership o
                   join public.gifts_catalog g on g.id = o.gift_id
                  where o.id = p_listing.ownership_id) end);
$$;
revoke execute on function
  public.flash_marketplace_listing_json(public.marketplace_listings)
  from public, anon, authenticated;

create or replace function public.flash_marketplace_assert_price(
  p_price bigint, p_cfg jsonb)
returns void language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if p_price is null
     or p_price < coalesce((p_cfg->>'marketplace_min_price_stars')::bigint, 10)
     or p_price > coalesce((p_cfg->>'marketplace_max_price_stars')::bigint,
                           1000000)
  then raise exception 'bad_price'; end if;
end $$;
revoke execute on function
  public.flash_marketplace_assert_price(bigint, jsonb)
  from public, anon, authenticated;

-- Create a listing after item-specific validation in the wrappers.
create or replace function public.flash_marketplace_create_listing(
  p_item_type text, p_ownership uuid, p_username text,
  p_price bigint, p_sale_type text, p_ends_at timestamptz,
  p_idempotency_key text)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_cfg jsonb := public.flash_extra_config();
  v_key text := 'market-list:' || auth.uid()::text || ':'
    || coalesce(nullif(left(trim(p_idempotency_key), 64), ''),
                gen_random_uuid()::text);
  v_existing public.marketplace_listings%rowtype;
  v_id uuid;
begin
  if not coalesce((v_cfg->>'marketplace_enabled')::boolean, false) then
    raise exception 'marketplace_disabled'; end if;
  perform public.flash_marketplace_assert_price(p_price, v_cfg);
  if coalesce(p_sale_type, 'fixed') <> 'fixed' then
    -- Listing auctions are deferred (no original surface carries
    -- them honestly yet); fixed price only, never faked.
    raise exception 'auction_unavailable'; end if;
  if p_sale_type = 'auction' then
    if p_ends_at is null or p_ends_at <= now() + interval '5 minutes'
       or p_ends_at > now() + make_interval(days => coalesce(
            (v_cfg->>'marketplace_auction_max_days')::int, 30))
    then raise exception 'bad_end_time'; end if;
  end if;
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select * into v_existing from public.marketplace_listings
   where idempotency_key = v_key;
  if found then
    return public.flash_marketplace_listing_json(v_existing)
      || jsonb_build_object('duplicate', true);
  end if;
  if (select count(*) from public.marketplace_listings
       where seller_id = auth.uid() and status = 'active')
     >= coalesce((v_cfg->>'marketplace_max_active_listings')::int, 20)
  then raise exception 'too_many_listings'; end if;
  insert into public.marketplace_listings(seller_id, item_type,
      ownership_id, username, sale_type, price_stars, commission_bps,
      ends_at, idempotency_key)
  values (auth.uid(), p_item_type, p_ownership, p_username,
      coalesce(p_sale_type, 'fixed'), p_price,
      coalesce((v_cfg->>'marketplace_commission_bps')::int, 0),
      case when p_sale_type = 'auction' then p_ends_at end, v_key)
  returning id into v_id;
  perform public.flash_economy_event('marketplace_listed',
    'marketplace_listing', v_id::text, jsonb_build_object(
      'item_type', p_item_type, 'ownership_id', p_ownership,
      'username', p_username, 'sale_type', p_sale_type,
      'price_stars', p_price));
  return (select public.flash_marketplace_listing_json(l)
            from public.marketplace_listings l where l.id = v_id)
    || jsonb_build_object('duplicate', false);
end $$;
revoke execute on function public.flash_marketplace_create_listing(
  text, uuid, text, bigint, text, timestamptz, text)
  from public, anon, authenticated;

create or replace function public.flash_marketplace_list_gift(
  p_ownership uuid, p_price bigint, p_sale_type text default 'fixed',
  p_ends_at timestamptz default null, p_idempotency_key text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_own public.gift_ownership%rowtype;
  v_result jsonb;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(auth.uid());
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or v_own.owner_id <> auth.uid()
     or v_own.status <> 'owned' then
    raise exception 'not_owner'; end if;
  if v_own.serial_number is null then
    raise exception 'not_collectible'; end if;
  if p_idempotency_key is not null and exists (
       select 1 from public.marketplace_listings
        where idempotency_key = 'market-list:' || auth.uid()::text
              || ':' || left(trim(p_idempotency_key), 64)) then
    return public.flash_marketplace_create_listing('gift', p_ownership,
      null, p_price, p_sale_type, p_ends_at, p_idempotency_key);
  end if;
  if exists (select 1 from public.marketplace_listings
              where ownership_id = p_ownership and status = 'active') then
    raise exception 'already_listed'; end if;
  v_result := public.flash_marketplace_create_listing('gift', p_ownership,
    null, p_price, p_sale_type, p_ends_at, p_idempotency_key);
  -- Display sync for the original profile-gifts resale UI. Auction
  -- listings keep resale_stars null so no fixed-price path can take
  -- the gift below the current bid.
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set resale_stars = case when coalesce(p_sale_type, 'fixed') = 'fixed'
                             then p_price else null end,
         listed_at = now(), is_displayed = true
   where id = p_ownership;
  return v_result;
end $$;

create or replace function public.flash_marketplace_list_username(
  p_username text, p_price bigint, p_sale_type text default 'fixed',
  p_ends_at timestamptz default null, p_idempotency_key text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_row public.premium_usernames%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(auth.uid());
  select * into v_row from public.premium_usernames
   where username = v_user for update;
  if not found or v_row.status <> 'owned'
     or v_row.owner_id <> auth.uid() then
    raise exception 'username_not_owned'; end if;
  if v_row.kind <> 'premium'
     or v_user in ('telegram', 'official', 'cipher', 'flashx',
                   'botfather', 'support') then
    raise exception 'username_not_sellable'; end if;
  if p_idempotency_key is not null and exists (
       select 1 from public.marketplace_listings
        where idempotency_key = 'market-list:' || auth.uid()::text
              || ':' || left(trim(p_idempotency_key), 64)) then
    return public.flash_marketplace_create_listing('username', null,
      v_user, p_price, p_sale_type, p_ends_at, p_idempotency_key);
  end if;
  if exists (select 1 from public.marketplace_listings
              where username = v_user and status = 'active') then
    raise exception 'already_listed'; end if;
  return public.flash_marketplace_create_listing('username', null,
    v_user, p_price, p_sale_type, p_ends_at, p_idempotency_key);
end $$;

-- Refund the held current bid (outbid / cancel / admin cancel).
create or replace function public.flash_marketplace_refund_bid(
  p_listing public.marketplace_listings, p_key text, p_note text)
returns void language plpgsql security definer
set search_path to 'public' as $$
begin
  if p_listing.current_bidder_id is null
     or coalesce(p_listing.current_bid_stars, 0) <= 0 then
    return; end if;
  perform public.flash_lock_balances(
    array[p_listing.current_bidder_id]);
  update public.stars_balances
     set held_balance = held_balance - p_listing.current_bid_stars,
         updated_at = now()
   where user_id = p_listing.current_bidder_id
     and held_balance >= p_listing.current_bid_stars;
  if not found then raise exception 'escrow_missing'; end if;
  perform public.flash_stars_move(p_listing.current_bidder_id,
    p_listing.current_bid_stars, 'marketplace_bid_refund',
    'marketplace_listing', p_listing.id::text, p_key, p_note);
  update public.marketplace_bids set status = 'refunded'
   where listing_id = p_listing.id and status = 'active';
end $$;
revoke execute on function public.flash_marketplace_refund_bid(
  public.marketplace_listings, text, text)
  from public, anon, authenticated;

create or replace function public.flash_marketplace_cancel_listing(
  p_listing uuid, p_reason text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_l public.marketplace_listings%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_l from public.marketplace_listings
   where id = p_listing for update;
  if not found then raise exception 'listing_not_found'; end if;
  if v_l.seller_id <> auth.uid()
     and not public.is_owner_or_admin() then
    raise exception 'not_seller'; end if;
  if v_l.status = 'cancelled' then
    return jsonb_build_object('listing_id', v_l.id,
      'status', 'cancelled', 'duplicate', true);
  end if;
  if v_l.status <> 'active' then
    raise exception 'listing_not_active'; end if;
  perform public.flash_marketplace_refund_bid(v_l,
    'market-cancel:' || p_listing::text || ':bid-refund',
    'marketplace listing cancelled, bid refunded');
  update public.marketplace_listings
     set status = 'cancelled', current_bid_stars = null,
         current_bidder_id = null, updated_at = now()
   where id = p_listing;
  if v_l.item_type = 'gift' then
    perform set_config('flash.gift_transfer', '1', true);
    update public.gift_ownership
       set resale_stars = null, listed_at = null
     where id = v_l.ownership_id;
  end if;
  perform public.flash_economy_event('marketplace_cancelled',
    'marketplace_listing', p_listing::text, jsonb_build_object(
      'seller_id', v_l.seller_id, 'reason', p_reason,
      'by_admin', public.is_owner_or_admin()
                  and v_l.seller_id <> auth.uid()));
  if public.is_owner_or_admin() and v_l.seller_id <> auth.uid() then
    perform public.admin_audit('cancel_marketplace_listing',
      'marketplace_listing', p_listing::text,
      jsonb_build_object('reason', p_reason));
  end if;
  return jsonb_build_object('listing_id', p_listing,
    'status', 'cancelled', 'duplicate', false);
end $$;

create or replace function public.flash_marketplace_browse(
  p_item_type text default null, p_slug text default null,
  p_sale_type text default null, p_limit integer default 50,
  p_offset integer default 0)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(
        public.flash_marketplace_listing_json(l)
        order by coalesce(l.current_bid_stars, l.price_stars), l.created_at)
      from (select * from public.marketplace_listings
             where status = 'active'
               and (p_item_type is null or item_type = p_item_type)
               and (p_sale_type is null or sale_type = p_sale_type)
               and (p_slug is null or ownership_id in
                      (select o.id from public.gift_ownership o
                        join public.gifts_catalog g on g.id = o.gift_id
                       where g.slug = p_slug))
             order by coalesce(current_bid_stars, price_stars), created_at
             limit least(greatest(coalesce(p_limit, 50), 1), 100)
             offset greatest(coalesce(p_offset, 0), 0)) l),
    '[]'::jsonb);
end $$;

create or replace function public.flash_marketplace_my_listings()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(
        public.flash_marketplace_listing_json(l)
        order by l.created_at desc)
      from public.marketplace_listings l
     where l.seller_id = auth.uid()
        or l.current_bidder_id = auth.uid()
        or l.buyer_id = auth.uid()), '[]'::jsonb);
end $$;

-- Atomic settlement shared by fixed-price buy and auction close.
-- Caller holds the listing lock. p_from_held=true for auction winners
-- (Stars already moved balance->held at bid time).
create or replace function public.flash_marketplace_settle_sale(
  p_listing public.marketplace_listings, p_buyer uuid, p_price bigint,
  p_from_held boolean, p_key text, p_recipient uuid,
  p_recipient_chat uuid, p_message text, p_hide_name boolean,
  p_message_entities jsonb)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_commission bigint := (p_price * p_listing.commission_bps) / 10000;
  v_net bigint := p_price - v_commission;
  v_owner uuid := public.flash_platform_owner();
  v_buyer_bal bigint; v_recipient uuid := coalesce(p_recipient, p_buyer);
  v_chat uuid; v_msg uuid; v_order integer; v_next text;
begin
  if p_listing.item_type = 'username'
     and (p_recipient is not null or p_recipient_chat is not null) then
    raise exception 'bad_recipient'; end if;
  if p_recipient_chat is not null and not exists (
       select 1 from public.chats where id = p_recipient_chat
         and type in ('channel','megagroup','group','forum')) then
    raise exception 'bad_recipient'; end if;
  if p_recipient_chat is null and not exists (
       select 1 from public.profiles where id = v_recipient
         and not is_banned and deleted_at is null) then
    raise exception 'bad_recipient'; end if;

  perform public.flash_lock_balances(
    array[p_buyer, p_listing.seller_id, v_owner]);
  if p_from_held then
    update public.stars_balances
       set held_balance = held_balance - p_price, updated_at = now()
     where user_id = p_buyer and held_balance >= p_price
    returning balance into v_buyer_bal;
    if v_buyer_bal is null then raise exception 'escrow_missing'; end if;
  else
    v_buyer_bal := public.flash_stars_move(p_buyer, -p_price,
      'marketplace_buy', 'marketplace_listing', p_listing.id::text,
      p_key || ':buy', 'marketplace purchase');
  end if;
  perform public.flash_stars_move(p_listing.seller_id, v_net,
    'marketplace_sale', 'marketplace_listing', p_listing.id::text,
    p_key || ':sale', 'marketplace sale proceeds');
  if v_commission > 0 and v_owner is not null
     and v_owner <> p_listing.seller_id then
    perform public.flash_stars_move(v_owner, v_commission,
      'marketplace_commission', 'marketplace_listing',
      p_listing.id::text, p_key || ':commission',
      'marketplace commission');
  elsif v_commission > 0 then
    -- No distinct owner account: commission returns to the seller
    -- rather than stranding Stars.
    perform public.flash_stars_move(p_listing.seller_id, v_commission,
      'marketplace_commission', 'marketplace_listing',
      p_listing.id::text, p_key || ':commission-return',
      'marketplace commission returned (owner is seller)');
    v_net := p_price; v_commission := 0;
  end if;

  perform set_config('flash.marketplace_settle', '1', true);
  if p_listing.item_type = 'gift' then
    perform set_config('flash.gift_transfer', '1', true);
    update public.gift_ownership
       set owner_id = case when p_recipient_chat is null
                           then v_recipient end,
           owner_chat_id = p_recipient_chat,
           acquired_via = 'resale', acquired_from = p_buyer,
           message = left(coalesce(
             nullif(btrim(coalesce(p_message, '')), ''), ''), 255),
           message_entities = coalesce(p_message_entities, '[]'::jsonb),
           name_hidden = coalesce(p_hide_name, false),
           is_displayed = true, pinned_to_top = false,
           pinned_order = null, resale_stars = null, listed_at = null
     where id = p_listing.ownership_id and status = 'owned';
    if not found then raise exception 'gift_unavailable'; end if;
    insert into public.gift_transfers(ownership_id, from_user_id,
        to_user_id, kind, stars_amount, idempotency_key, status,
        completed_at)
    values (p_listing.ownership_id,
            case when p_listing.seller_id = v_recipient
                 then null else p_listing.seller_id end,
            v_recipient, 'sale', p_price, left(p_key, 128),
            'completed', now());
    v_chat := coalesce(p_recipient_chat,
                       public.gift_direct_chat(v_recipient));
    v_msg := public.gift_service_message(v_chat, p_buyer,
      p_listing.ownership_id, 'unique', jsonb_build_object(
        'transferred', true, 'resale_stars', p_price,
        'marketplace_listing', p_listing.id));
  else
    select coalesce(max(display_order), 0) + 1 into v_order
      from public.premium_usernames
     where owner_id = p_buyer and status = 'owned';
    update public.premium_usernames
       set owner_id = p_buyer, owner_chat_id = null,
           acquired_at = now(), is_active = true, is_editable = false,
           display_order = v_order, updated_at = now()
     where username = p_listing.username and status = 'owned'
       and owner_id = p_listing.seller_id;
    if not found then raise exception 'username_unavailable'; end if;
    -- Seller primary moves to their next active username (or null);
    -- buyer primary is set only when they had none.
    select username into v_next from public.premium_usernames
     where owner_id = p_listing.seller_id and status = 'owned'
       and is_active
     order by display_order, username limit 1;
    update public.profiles set username = v_next
     where id = p_listing.seller_id
       and lower(coalesce(username, '')) = p_listing.username;
    update public.profiles set username = p_listing.username
     where id = p_buyer and username is null;
  end if;

  update public.marketplace_listings
     set status = 'sold', buyer_id = p_buyer,
         final_price_stars = p_price, commission_stars = v_commission,
         sold_at = now(), updated_at = now()
   where id = p_listing.id;
  perform public.flash_economy_event('marketplace_sold',
    'marketplace_listing', p_listing.id::text, jsonb_build_object(
      'item_type', p_listing.item_type,
      'ownership_id', p_listing.ownership_id,
      'username', p_listing.username,
      'seller_id', p_listing.seller_id, 'buyer_id', p_buyer,
      'price_stars', p_price, 'commission_stars', v_commission,
      'seller_net_stars', v_net, 'sale_type', p_listing.sale_type));
  return jsonb_build_object('listing_id', p_listing.id,
    'status', 'sold', 'price_stars', p_price,
    'commission_stars', v_commission, 'seller_net_stars', v_net,
    'buyer_balance', v_buyer_bal, 'message_id', v_msg,
    'chat_id', v_chat, 'duplicate', false);
end $$;
revoke execute on function public.flash_marketplace_settle_sale(
  public.marketplace_listings, uuid, bigint, boolean, text, uuid, uuid,
  text, boolean, jsonb) from public, anon, authenticated;

create or replace function public.flash_marketplace_buy(
  p_listing uuid, p_recipient uuid default null,
  p_recipient_chat uuid default null, p_message text default null,
  p_hide_name boolean default false, p_idempotency_key text default null,
  p_message_entities jsonb default '[]'::jsonb)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_cfg jsonb := public.flash_extra_config();
  v_key text := 'market-buy:' || auth.uid()::text || ':'
    || coalesce(nullif(left(trim(p_idempotency_key), 64), ''),
                gen_random_uuid()::text);
  v_l public.marketplace_listings%rowtype;
  v_existing public.stars_ledger%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(auth.uid());
  if not coalesce((v_cfg->>'marketplace_enabled')::boolean, false) then
    raise exception 'marketplace_disabled'; end if;
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select * into v_existing from public.stars_ledger
   where idempotency_key = v_key || ':buy';
  if found then
    return jsonb_build_object('listing_id', v_existing.ref_id,
      'status', 'sold', 'balance', v_existing.balance_after,
      'duplicate', true);
  end if;
  select * into v_l from public.marketplace_listings
   where id = p_listing for update;
  if not found then raise exception 'listing_not_found'; end if;
  if v_l.status <> 'active' or v_l.sale_type <> 'fixed' then
    raise exception 'listing_not_available'; end if;
  if v_l.seller_id = auth.uid() then raise exception 'own_listing'; end if;
  if v_l.item_type = 'gift' then
    perform 1 from public.gift_ownership
     where id = v_l.ownership_id and status = 'owned'
       and owner_id = v_l.seller_id for update;
    if not found then raise exception 'gift_unavailable'; end if;
  else
    perform 1 from public.premium_usernames
     where username = v_l.username and status = 'owned'
       and owner_id = v_l.seller_id for update;
    if not found then raise exception 'username_unavailable'; end if;
  end if;
  return public.flash_marketplace_settle_sale(v_l, auth.uid(),
    v_l.price_stars, false, v_key, p_recipient, p_recipient_chat,
    p_message, p_hide_name, p_message_entities);
end $$;

create or replace function public.flash_marketplace_bid(
  p_listing uuid, p_amount bigint, p_idempotency_key text default null)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare
  v_cfg jsonb := public.flash_extra_config();
  v_key text := 'market-bid:' || auth.uid()::text || ':'
    || coalesce(nullif(left(trim(p_idempotency_key), 64), ''),
                gen_random_uuid()::text);
  v_l public.marketplace_listings%rowtype;
  v_min_next bigint; v_bal bigint; v_bid_id uuid;
begin
  raise exception 'auction_unavailable';
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  perform public.flash_assert_can_spend(auth.uid());
  if not coalesce((v_cfg->>'marketplace_enabled')::boolean, false) then
    raise exception 'marketplace_disabled'; end if;
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  if exists (select 1 from public.marketplace_bids
              where idempotency_key = v_key) then
    return jsonb_build_object('listing_id', p_listing,
      'duplicate', true);
  end if;
  select * into v_l from public.marketplace_listings
   where id = p_listing for update;
  if not found then raise exception 'listing_not_found'; end if;
  if v_l.status <> 'active' or v_l.sale_type <> 'auction' then
    raise exception 'listing_not_available'; end if;
  if now() >= v_l.ends_at then raise exception 'auction_ended'; end if;
  if v_l.seller_id = auth.uid() then raise exception 'own_listing'; end if;
  if v_l.current_bidder_id = auth.uid() then
    raise exception 'already_highest_bidder'; end if;
  v_min_next := case when v_l.current_bid_stars is null
                     then v_l.price_stars
                     else v_l.current_bid_stars + greatest(1,
                       (v_l.current_bid_stars * coalesce(
                         (v_cfg->>'marketplace_bid_increment_bps')::bigint,
                         100) + 9999) / 10000) end;
  if p_amount is null or p_amount < v_min_next then
    raise exception 'bid_too_low'; end if;
  perform public.flash_marketplace_assert_price(p_amount, v_cfg);

  -- Hold the new bid first, then refund the outbid bidder, all in
  -- this transaction: at most one held bid exists per listing.
  perform public.flash_lock_balances(
    array[auth.uid(), v_l.current_bidder_id]);
  v_bal := public.flash_stars_move(auth.uid(), -p_amount,
    'marketplace_bid_hold', 'marketplace_listing', p_listing::text,
    v_key || ':hold', 'marketplace auction bid hold');
  update public.stars_balances
     set held_balance = held_balance + p_amount, updated_at = now()
   where user_id = auth.uid();
  perform public.flash_marketplace_refund_bid(v_l,
    v_key || ':outbid-refund', 'marketplace outbid refund');
  insert into public.marketplace_bids(listing_id, bidder_id,
      amount_stars, status, idempotency_key)
  values (p_listing, auth.uid(), p_amount, 'active', v_key)
  returning id into v_bid_id;
  update public.marketplace_listings
     set current_bid_stars = p_amount, current_bidder_id = auth.uid(),
         -- Anti-sniping: a bid in the last 5 minutes extends by 5.
         ends_at = case when ends_at - now() < interval '5 minutes'
                        then now() + interval '5 minutes'
                        else ends_at end,
         updated_at = now()
   where id = p_listing
  returning * into v_l;
  perform public.flash_economy_event('marketplace_bid',
    'marketplace_listing', p_listing::text, jsonb_build_object(
      'bidder_id', auth.uid(), 'amount_stars', p_amount,
      'ends_at', v_l.ends_at));
  return jsonb_build_object('listing_id', p_listing, 'bid_id', v_bid_id,
    'current_bid_stars', p_amount, 'ends_at', v_l.ends_at,
    'balance', v_bal, 'duplicate', false);
end $$;

-- Lazy auction close: anyone after ends_at; seller/platform admin may
-- close early only when there are no bids (cancel covers that too).
create or replace function public.flash_marketplace_settle_auction(
  p_listing uuid)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_l public.marketplace_listings%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_l from public.marketplace_listings
   where id = p_listing for update;
  if not found then raise exception 'listing_not_found'; end if;
  if v_l.status = 'sold' then
    return jsonb_build_object('listing_id', v_l.id, 'status', 'sold',
      'buyer_id', v_l.buyer_id,
      'final_price_stars', v_l.final_price_stars, 'duplicate', true);
  end if;
  if v_l.status <> 'active' or v_l.sale_type <> 'auction' then
    raise exception 'listing_not_available'; end if;
  if now() < v_l.ends_at then raise exception 'auction_not_due'; end if;
  if v_l.current_bidder_id is null then
    update public.marketplace_listings
       set status = 'expired', updated_at = now() where id = p_listing;
    if v_l.item_type = 'gift' then
      perform set_config('flash.gift_transfer', '1', true);
      update public.gift_ownership
         set resale_stars = null, listed_at = null
       where id = v_l.ownership_id;
    end if;
    perform public.flash_economy_event('marketplace_auction_expired',
      'marketplace_listing', p_listing::text,
      jsonb_build_object('seller_id', v_l.seller_id));
    return jsonb_build_object('listing_id', p_listing,
      'status', 'expired', 'duplicate', false);
  end if;
  update public.marketplace_bids set status = 'won'
   where listing_id = p_listing and status = 'active';
  return public.flash_marketplace_settle_sale(v_l,
    v_l.current_bidder_id, v_l.current_bid_stars, true,
    'market-auction-settle:' || p_listing::text,
    null, null, null, false, '[]'::jsonb);
end $$;

-- A listed item cannot move by transfer/convert/delete/admin action
-- until the listing is cancelled or settled.
create or replace function public.guard_marketplace_item()
returns trigger language plpgsql security definer
set search_path to 'public' as $$
begin
  if coalesce(current_setting('flash.marketplace_settle', true), '')
       = '1' then
    return new; end if;
  if tg_table_name = 'gift_ownership' then
    if (new.owner_id is distinct from old.owner_id
        or new.owner_chat_id is distinct from old.owner_chat_id
        or new.status is distinct from old.status)
       and exists (select 1 from public.marketplace_listings
                    where ownership_id = old.id and status = 'active')
    then raise exception 'gift_listed_on_marketplace'; end if;
  elsif tg_table_name = 'premium_usernames' then
    if new.owner_id is distinct from old.owner_id
       and exists (select 1 from public.marketplace_listings
                    where username = old.username and status = 'active')
    then raise exception 'username_listed_on_marketplace'; end if;
  end if;
  return new;
end $$;
drop trigger if exists gift_ownership_guard_marketplace
  on public.gift_ownership;
create trigger gift_ownership_guard_marketplace
  before update on public.gift_ownership
  for each row execute function public.guard_marketplace_item();
drop trigger if exists premium_usernames_guard_marketplace
  on public.premium_usernames;
create trigger premium_usernames_guard_marketplace
  before update on public.premium_usernames
  for each row execute function public.guard_marketplace_item();

-- ------------------------------------------------------------------
-- 7. Legacy resale entry points now route through the marketplace
--    (commission + audit + freeze checks cannot be bypassed).
-- ------------------------------------------------------------------
create or replace function public.set_gift_resale(
  p_ownership uuid, p_price bigint)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_listing uuid;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select id into v_listing from public.marketplace_listings
   where ownership_id = p_ownership and status = 'active';
  if p_price is null then
    if v_listing is not null then
      return public.flash_marketplace_cancel_listing(v_listing, null);
    end if;
    perform set_config('flash.gift_transfer', '1', true);
    update public.gift_ownership
       set resale_stars = null, listed_at = null
     where id = p_ownership and owner_id = auth.uid();
    return jsonb_build_object('ok', true, 'resale_stars', null);
  end if;
  if v_listing is not null then
    -- Reprice = cancel + relist so commission snapshot stays honest.
    perform public.flash_marketplace_cancel_listing(v_listing, 'reprice');
  end if;
  return public.flash_marketplace_list_gift(p_ownership, p_price,
    'fixed', null, null);
end $$;

create or replace function public.buy_resale_gift_v2(
  p_slug text, p_serial integer, p_recipient uuid,
  p_recipient_chat uuid, p_message text, p_hide_name boolean,
  p_idempotency_key text, p_message_entities jsonb default '[]'::jsonb)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
declare v_listing uuid;
begin
  select l.id into v_listing
    from public.marketplace_listings l
    join public.gift_ownership o on o.id = l.ownership_id
    join public.gifts_catalog g on g.id = o.gift_id
   where g.slug = p_slug and o.serial_number = p_serial
     and l.status = 'active' and l.sale_type = 'fixed';
  if v_listing is null then raise exception 'gift_unavailable'; end if;
  return public.flash_marketplace_buy(v_listing, p_recipient,
    p_recipient_chat, p_message, p_hide_name, p_idempotency_key,
    p_message_entities);
end $$;

create or replace function public.buy_resale_gift(
  p_slug text, p_serial integer, p_recipient uuid,
  p_recipient_chat uuid, p_message text, p_hide_name boolean,
  p_idempotency_key text)
returns jsonb language sql security definer
set search_path to 'public' as $$
  select public.buy_resale_gift_v2(p_slug, p_serial, p_recipient,
    p_recipient_chat, p_message, p_hide_name, p_idempotency_key,
    '[]'::jsonb);
$$;

-- ------------------------------------------------------------------
-- 8. Admin RPCs
-- ------------------------------------------------------------------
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
     or coalesce((v_cfg->>'giveaway_max_winners')::int, 0)
       not between 1 and 1000
     or coalesce((v_cfg->>'marketplace_min_price_stars')::bigint, 0) < 1
     or coalesce((v_cfg->>'marketplace_max_price_stars')::bigint, 0)
       < coalesce((v_cfg->>'marketplace_min_price_stars')::bigint, 1)
     or coalesce((v_cfg->>'marketplace_max_active_listings')::int, 0)
       not between 1 and 1000
  then raise exception 'bad_config'; end if;
  insert into public.app_config(key, value, updated_at)
  values ('extra_features', v_cfg, now())
  on conflict (key) do update set value = excluded.value,
    updated_at = now();
  perform public.admin_audit('set_extra_features_config', 'app_config',
    'extra_features', v_cfg);
  return v_cfg;
end $$;
create or replace function public.admin_marketplace_listings(
  p_status text default null, p_limit integer default 100)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  perform public.admin_assert();
  return coalesce((select jsonb_agg(
        public.flash_marketplace_listing_json(l)
        order by l.created_at desc)
      from (select * from public.marketplace_listings
             where p_status is null or status = p_status
             order by created_at desc
             limit least(greatest(coalesce(p_limit, 100), 1), 500)) l),
    '[]'::jsonb);
end $$;

create or replace function public.admin_marketplace_stats()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
begin
  perform public.admin_assert();
  return jsonb_build_object(
    'config', public.flash_extra_config(),
    'listings_active', (select count(*) from public.marketplace_listings
                         where status = 'active'),
    'listings_sold', (select count(*) from public.marketplace_listings
                       where status = 'sold'),
    'volume_stars', (select coalesce(sum(final_price_stars), 0)
                       from public.marketplace_listings
                      where status = 'sold'),
    'commission_stars', (select coalesce(sum(commission_stars), 0)
                           from public.marketplace_listings
                          where status = 'sold'),
    'listings_cancelled', (select count(*)
                             from public.marketplace_listings
                            where status = 'cancelled'));
end $$;


-- ------------------------------------------------------------------
-- 10. Username collectible + marketplace listing lookup (A6).
-- Superset of collectible_username_info so the original Fragment
-- sheet renders owner/price/listing state from one server answer.
-- ------------------------------------------------------------------
create or replace function public.flash_username_listing(p_username text)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare
  v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_info jsonb := public.collectible_username_info(v_user);
  v_listing public.marketplace_listings%rowtype;
  v_cfg jsonb := public.flash_extra_config();
begin
  if v_info is null then return null; end if;
  select * into v_listing from public.marketplace_listings
   where username = v_user and status = 'active' and sale_type = 'fixed'
   limit 1;
  return v_info || jsonb_build_object(
    'marketplace_enabled',
      coalesce((v_cfg->>'marketplace_enabled')::boolean, false),
    'marketplace_commission_bps',
      coalesce((v_cfg->>'marketplace_commission_bps')::int, 0),
    'marketplace_min_price_stars',
      coalesce((v_cfg->>'marketplace_min_price_stars')::bigint, 10),
    'marketplace_max_price_stars',
      coalesce((v_cfg->>'marketplace_max_price_stars')::bigint, 1000000),
    'mine', coalesce((v_info->>'is_mine')::boolean, false),
    'listing', case when v_listing.id is null then null
                    else public.flash_marketplace_listing_json(v_listing)
               end);
end $$;

-- ------------------------------------------------------------------
-- 11. Stars history privacy: hide channel/post identity.
-- The option lives in user_settings.privacy; the scrub happens here
-- on the server, so the original Stars history screen only ever
-- receives the generic "Channel" title (amount + date preserved).
-- ------------------------------------------------------------------
create or replace function public.flash_stars_history_privacy()
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare v_hide boolean;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select coalesce((privacy->>'hide_channel_stars_history')::boolean, false)
    into v_hide
    from public.user_settings where user_id = auth.uid();
  return jsonb_build_object('hide_channel', coalesce(v_hide, false));
end $$;

create or replace function public.flash_set_stars_history_privacy(
  p_hide boolean)
returns jsonb language plpgsql security definer
set search_path to 'public' as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  insert into public.user_settings(user_id, privacy, updated_at)
  values (auth.uid(),
          jsonb_build_object('hide_channel_stars_history',
                             coalesce(p_hide, false)), now())
  on conflict (user_id) do update set
    privacy = coalesce(public.user_settings.privacy, '{}'::jsonb)
      || jsonb_build_object('hide_channel_stars_history',
                            coalesce(p_hide, false)),
    updated_at = now();
  return jsonb_build_object('hide_channel', coalesce(p_hide, false));
end $$;

create or replace function public.flash_stars_history(
  p_limit integer default 50, p_offset integer default 0)
returns jsonb language plpgsql stable security definer
set search_path to 'public' as $$
declare
  v_hide boolean := coalesce(
    (public.flash_stars_history_privacy()->>'hide_channel')::boolean,
    false);
  v_balance bigint;
begin
  select balance into v_balance from public.stars_balances
   where user_id = auth.uid();
  return jsonb_build_object(
    'balance', coalesce(v_balance, 0),
    'hide_channel', v_hide,
    'history', coalesce((
      select jsonb_agg(entry order by entry_created desc)
        from (
          select jsonb_build_object(
                   'id', l.id,
                   'delta', l.delta,
                   'created_at', l.created_at,
                   'kind', l.kind,
                   'title', case when v_hide and (
                        l.kind in ('paid_post', 'paid_reaction',
                                   'paid_reaction_revenue',
                                   'suggested_post')
                        or l.ref_type in ('chat', 'channel', 'message',
                                          'post')
                        or exists (select 1 from public.chats c
                                    where c.id::text = l.ref_id))
                     then 'Channel' else coalesce(l.note, '') end,
                   'channel_hidden', v_hide and (
                        l.kind in ('paid_post', 'paid_reaction',
                                   'paid_reaction_revenue',
                                   'suggested_post')
                        or l.ref_type in ('chat', 'channel', 'message',
                                          'post')
                        or exists (select 1 from public.chats c
                                    where c.id::text = l.ref_id)),
                   'ref_type', case when v_hide and (
                        l.kind in ('paid_post', 'paid_reaction',
                                   'paid_reaction_revenue',
                                   'suggested_post')
                        or l.ref_type in ('chat', 'channel', 'message',
                                          'post')
                        or exists (select 1 from public.chats c
                                    where c.id::text = l.ref_id))
                     then null else l.ref_type end,
                   'ref_id', case when v_hide and (
                        l.kind in ('paid_post', 'paid_reaction',
                                   'paid_reaction_revenue',
                                   'suggested_post')
                        or l.ref_type in ('chat', 'channel', 'message',
                                          'post')
                        or exists (select 1 from public.chats c
                                    where c.id::text = l.ref_id))
                     then null else l.ref_id end) as entry,
                 l.created_at as entry_created
            from public.stars_ledger l
           where l.user_id = auth.uid()
           order by l.created_at desc
           limit least(greatest(coalesce(p_limit, 50), 1), 100)
           offset greatest(coalesce(p_offset, 0), 0)) s),
      '[]'::jsonb));
end $$;

-- ------------------------------------------------------------------
-- 12. Realtime + grants (authenticated only, never anon)
-- ------------------------------------------------------------------
do $$
begin
  if not exists (select 1 from pg_publication_tables
                  where pubname = 'supabase_realtime'
                    and schemaname = 'public'
                    and tablename = 'marketplace_listings') then
    alter publication supabase_realtime
      add table public.marketplace_listings;
  end if;
end $$;

revoke execute on function
  public.flash_marketplace_list_gift(uuid, bigint, text, timestamptz, text),
  public.flash_marketplace_list_username(text, bigint, text, timestamptz,
                                         text),
  public.flash_marketplace_cancel_listing(uuid, text),
  public.flash_marketplace_browse(text, text, text, integer, integer),
  public.flash_marketplace_my_listings(),
  public.flash_marketplace_buy(uuid, uuid, uuid, text, boolean, text,
                               jsonb),
  public.flash_marketplace_bid(uuid, bigint, text),
  public.flash_marketplace_settle_auction(uuid),
  public.flash_username_listing(text),
  public.flash_stars_history(integer, integer),
  public.flash_stars_history_privacy(),
  public.flash_set_stars_history_privacy(boolean),
  public.admin_set_extra_features_config(jsonb),
  public.admin_marketplace_listings(text, integer),
  public.admin_marketplace_stats()
  from public, anon;
grant execute on function
  public.flash_marketplace_list_gift(uuid, bigint, text, timestamptz, text),
  public.flash_marketplace_list_username(text, bigint, text, timestamptz,
                                         text),
  public.flash_marketplace_cancel_listing(uuid, text),
  public.flash_marketplace_browse(text, text, text, integer, integer),
  public.flash_marketplace_my_listings(),
  public.flash_marketplace_buy(uuid, uuid, uuid, text, boolean, text,
                               jsonb),
  public.flash_marketplace_bid(uuid, bigint, text),
  public.flash_marketplace_settle_auction(uuid),
  public.flash_username_listing(text),
  public.flash_stars_history(integer, integer),
  public.flash_stars_history_privacy(),
  public.flash_set_stars_history_privacy(boolean),
  public.admin_set_extra_features_config(jsonb),
  public.admin_marketplace_listings(text, integer),
  public.admin_marketplace_stats()
  to authenticated;

commit;
