-- v40: gifts full pass (Naruto: «ظبط الهدايا»).
-- Root causes fixed here, all behind the original gift screens:
--  1. buy_gift_v2 minted a random ledger idempotency key per call, so a
--     double-tap / retry debited Stars twice and created two ownerships.
--     buy_gift_v3 takes the client's per-payment-form key and replays the
--     first result instead of charging again.
--  2. A gift sent to a channel/group had nowhere to live (owner_id is a
--     profiles FK and the client silently redirected it to the buyer).
--     gift_ownership gains owner_chat_id; exactly one owner kind.
--  3. Receiving a gift created no message anywhere: no DM service
--     message, no realtime surface, nothing in history. Every buy /
--     upgrade / transfer / resale now writes the original star-gift
--     service message (kind='service', media.type='star_gift') into the
--     direct chat (or the channel/group chat) in the same transaction.
--  4. Pin-to-top (toggleStarGiftsPinnedToTop) had no column/RPC and fell
--     through to FLASH_UNSUPPORTED; the pin silently reverted.
--  5. Resale/market was a hard-coded empty list: no listing price, no
--     market query, no resale purchase. Collectibles can now be listed
--     (updateStarGiftPrice), browsed (getResaleStarGifts) and bought
--     (inputInvoiceStarGiftResale) with the seller credited in Stars.
--  6. Convert/delete/upgrade retries errored instead of replaying, and
--     Admin grant/test double-taps minted twice. All are idempotent now.
--  7. Admin had no per-gift stock/revenue/audit view (admin_gift_stats).
-- Nothing is deleted; the exact 12-gift catalog from v29 is untouched.

-- ---------- ownership: pin, resale, chat owner ----------
alter table public.gift_ownership
  add column if not exists pinned_to_top boolean not null default false,
  add column if not exists pinned_order integer,
  add column if not exists resale_stars bigint
    check (resale_stars is null or resale_stars > 0),
  add column if not exists listed_at timestamptz,
  add column if not exists owner_chat_id uuid
    references public.chats(id) on delete cascade;

alter table public.gift_ownership alter column owner_id drop not null;

do $$
begin
  if not exists (select 1 from pg_constraint
                  where conname = 'gift_ownership_one_owner_check') then
    alter table public.gift_ownership
      add constraint gift_ownership_one_owner_check
      check (num_nonnulls(owner_id, owner_chat_id) = 1);
  end if;
end $$;

-- acquired_via gains 'resale' (constraint widened, no rows touched).
alter table public.gift_ownership
  drop constraint if exists gift_ownership_acquired_via_check;
alter table public.gift_ownership
  add constraint gift_ownership_acquired_via_check
  check (acquired_via = any (array['purchase','gift','auction',
                                   'admin_grant','resale']));

create index if not exists gift_ownership_owner_chat_idx
  on public.gift_ownership(owner_chat_id) where owner_chat_id is not null;
create index if not exists gift_ownership_resale_idx
  on public.gift_ownership(gift_id, resale_stars)
  where status = 'owned' and resale_stars is not null
    and serial_number is not null;
create index if not exists gift_ownership_pinned_idx
  on public.gift_ownership(owner_id, pinned_order)
  where pinned_to_top;

-- Displayed gifts are public (second-account profile visibility);
-- hidden ones stay owner/admin only. Chat-owned displayed gifts are
-- readable the same way; managing them is RPC-checked below.
drop policy if exists gift_ownership_read on public.gift_ownership;
create policy gift_ownership_read on public.gift_ownership
  for select to authenticated
  using (owner_id = auth.uid() or is_displayed
         or public.is_owner_or_admin()
         or (owner_chat_id is not null
             and public.is_chat_member(owner_chat_id)));

-- Guard: pin/resale/chat-owner are server-managed like the rest, so a
-- direct PostgREST update cannot forge a listing or a pin.
create or replace function public.guard_gift_ownership()
returns trigger language plpgsql security definer set search_path = public as $$
begin
  if auth.uid() is not null and not public.is_owner_or_admin()
     and coalesce(current_setting('flash.gift_transfer', true), '') <> '1' then
    if new.owner_id is distinct from old.owner_id
       or new.owner_chat_id is distinct from old.owner_chat_id
       or new.gift_id is distinct from old.gift_id
       or new.serial_number is distinct from old.serial_number
       or new.status is distinct from old.status
       or new.acquired_via is distinct from old.acquired_via
       or new.pinned_to_top is distinct from old.pinned_to_top
       or new.pinned_order is distinct from old.pinned_order
       or new.resale_stars is distinct from old.resale_stars then
      raise exception 'gift ownership fields are server-managed';
    end if;
  end if;
  return new;
end $$;

-- Who may manage (display/pin/list/transfer/convert) one ownership:
-- its user owner, or an admin/owner of the owning chat.
create or replace function public.gift_can_manage(p_own public.gift_ownership)
returns boolean language sql stable security definer set search_path = public as $$
  select auth.uid() is not null and (
    p_own.owner_id = auth.uid()
    or (p_own.owner_chat_id is not null
        and public.is_chat_admin(p_own.owner_chat_id))
    or public.is_owner_or_admin());
$$;
revoke all on function public.gift_can_manage(public.gift_ownership)
  from public, anon, authenticated;

-- ---------- star-gift service message ----------
-- One row the original chat renders as messageActionStarGift /
-- messageActionStarGiftUnique. media carries everything the client
-- needs to rebuild the gift tile without another query round-trip.
create or replace function public.gift_service_message(
  p_chat uuid, p_sender uuid, p_ownership uuid, p_action text,
  p_extra jsonb default '{}'::jsonb)
returns uuid language plpgsql security definer set search_path = public as $$
declare
  v_own public.gift_ownership%rowtype;
  v_gift public.gifts_catalog%rowtype;
  v_id uuid;
begin
  select * into v_own from public.gift_ownership where id = p_ownership;
  if not found then return null; end if;
  select * into v_gift from public.gifts_catalog where id = v_own.gift_id;
  insert into public.messages(chat_id, sender_id, text, kind, media,
                              client_msg_id)
  values (p_chat, p_sender, '', 'service',
    jsonb_build_object(
      'type', 'star_gift',
      'action', p_action,
      'ownership_id', v_own.id,
      'gift_id', v_own.gift_id,
      'slug', v_gift.slug,
      'name', v_gift.name,
      'stars_price', v_gift.stars_price,
      'convert_stars', v_gift.convert_stars,
      'upgrade_stars', v_gift.upgrade_stars,
      'serial_number', v_own.serial_number,
      'name_hidden', v_own.name_hidden,
      'message', v_own.message,
      'is_displayed', v_own.is_displayed,
      'from_id', v_own.acquired_from,
      'owner_id', v_own.owner_id,
      'owner_chat_id', v_own.owner_chat_id,
      'animation_url', v_gift.animation_url,
      'animation_type', v_gift.animation_type,
      'animation_size', v_gift.animation_size,
      'supply_total', v_gift.supply_total,
      'supply_minted', v_gift.supply_minted,
      'rarity', v_gift.rarity) || coalesce(p_extra, '{}'::jsonb),
    'gift-' || p_action || '-' || v_own.id::text || '-'
      || gen_random_uuid()::text)
  returning id into v_id;
  update public.chats set last_message_at = now() where id = p_chat;
  return v_id;
end $$;
revoke all on function public.gift_service_message(uuid, uuid, uuid, text, jsonb)
  from public, anon, authenticated;

-- Direct chat with p_other (or the self chat), reusing the v30 rules.
create or replace function public.gift_direct_chat(p_other uuid)
returns uuid language plpgsql security definer set search_path = public as $$
begin
  return public.create_direct_chat(coalesce(p_other, auth.uid()));
end $$;
revoke all on function public.gift_direct_chat(uuid)
  from public, anon, authenticated;

-- ---------- buy / send (idempotent, user or chat recipient) ----------
create or replace function public.buy_gift_v3(
  p_gift uuid, p_recipient uuid, p_recipient_chat uuid,
  p_message text, p_hide_name boolean, p_include_upgrade boolean,
  p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_gift public.gifts_catalog%rowtype;
  v_total bigint; v_bal bigint; v_id uuid; v_serial int;
  v_key text; v_existing public.stars_ledger%rowtype;
  v_chat uuid; v_msg uuid; v_recipient uuid;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  if num_nonnulls(p_recipient, p_recipient_chat) > 1 then
    raise exception 'bad_recipient';
  end if;
  v_recipient := coalesce(p_recipient, auth.uid());
  if p_recipient_chat is not null then
    if not exists (select 1 from public.chats
                    where id = p_recipient_chat
                      and type in ('channel','megagroup','group','forum')) then
      raise exception 'bad_recipient';
    end if;
  else
    if not exists (select 1 from public.profiles
                    where id = v_recipient and not is_banned
                      and deleted_at is null) then
      raise exception 'bad_recipient';
    end if;
    if v_recipient <> auth.uid() and exists (
        select 1 from public.blocks
         where blocker_id = v_recipient and blocked_id = auth.uid()) then
      raise exception 'blocked';
    end if;
  end if;

  -- Replay before charging: same payment form = same purchase.
  v_key := 'gift-buy:' || auth.uid()::text || ':'
           || coalesce(nullif(trim(p_idempotency_key), ''),
                       gen_random_uuid()::text);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select * into v_existing from public.stars_ledger
   where idempotency_key = v_key;
  if found then
    return jsonb_build_object('ownership_id', v_existing.ref_id,
      'balance', v_existing.balance_after, 'duplicate', true);
  end if;

  select * into v_gift from public.gifts_catalog
   where id = p_gift and is_active
     and (sale_starts_at is null or sale_starts_at <= now())
     and (sale_ends_at is null or sale_ends_at > now())
   for update;
  if not found then raise exception 'gift_unavailable'; end if;
  if v_gift.supply_total is not null
     and v_gift.supply_minted >= v_gift.supply_total then
    raise exception 'sold_out';
  end if;
  v_total := v_gift.stars_price;
  if coalesce(p_include_upgrade, false) then
    if v_gift.upgrade_stars is null then
      raise exception 'not_upgradable';
    end if;
    v_total := v_total + v_gift.upgrade_stars;
  end if;
  insert into public.stars_balances(user_id) values (auth.uid())
    on conflict (user_id) do nothing;
  update public.stars_balances set balance = balance - v_total
   where user_id = auth.uid() and balance >= v_total
   returning balance into v_bal;
  if v_bal is null then raise exception 'insufficient_stars'; end if;
  if coalesce(p_include_upgrade, false) then
    select coalesce(max(serial_number), 0) + 1 into v_serial
      from public.gift_ownership where gift_id = p_gift;
  end if;
  insert into public.gift_ownership(gift_id, owner_id, owner_chat_id,
      acquired_via, acquired_from, message, name_hidden,
      serial_number, upgraded_at)
  values (p_gift,
          case when p_recipient_chat is null then v_recipient end,
          p_recipient_chat, 'purchase', auth.uid(),
          left(coalesce(p_message, ''), 255),
          coalesce(p_hide_name, false), v_serial,
          case when coalesce(p_include_upgrade, false) then now() end)
  returning id into v_id;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      ref_type, ref_id, idempotency_key, actor_id, note)
  values (auth.uid(), -v_total, v_bal, 'gift_send',
          'gift_ownership', v_id::text, v_key, auth.uid(),
          'gift purchase: ' || v_gift.slug);
  update public.gifts_catalog set supply_minted = supply_minted + 1
   where id = p_gift;
  v_chat := coalesce(p_recipient_chat,
                     public.gift_direct_chat(v_recipient));
  v_msg := public.gift_service_message(v_chat, auth.uid(), v_id,
    case when v_serial is not null then 'unique' else 'gift' end,
    jsonb_build_object('upgraded', v_serial is not null));
  return jsonb_build_object('ownership_id', v_id, 'balance', v_bal,
    'serial_number', v_serial, 'message_id', v_msg, 'chat_id', v_chat,
    'duplicate', false);
end $$;

-- Old signature keeps working for already-installed builds.
create or replace function public.buy_gift_v2(
  p_gift uuid, p_recipient uuid, p_message text,
  p_hide_name boolean, p_include_upgrade boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
begin
  return public.buy_gift_v3(p_gift, p_recipient, null, p_message,
                            p_hide_name, p_include_upgrade, null);
end $$;

-- ---------- upgrade / convert / delete / display (retry-safe) ----------
create or replace function public.upgrade_gift(p_ownership uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_own public.gift_ownership%rowtype;
  v_upgrade bigint; v_bal bigint; v_serial int;
  v_chat uuid; v_msg uuid;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or not public.gift_can_manage(v_own) then
    raise exception 'not_owner';
  end if;
  if v_own.serial_number is not null then
    -- Retry of a finished upgrade: replay, never debit twice.
    select balance into v_bal from public.stars_balances
     where user_id = auth.uid();
    return jsonb_build_object('ok', true,
      'serial_number', v_own.serial_number,
      'balance', coalesce(v_bal, 0), 'duplicate', true);
  end if;
  if v_own.status <> 'owned' then
    raise exception 'gift_not_upgradable';
  end if;
  select upgrade_stars into v_upgrade from public.gifts_catalog
   where id = v_own.gift_id for update;
  if v_upgrade is null then raise exception 'not_upgradable'; end if;
  insert into public.stars_balances(user_id) values (auth.uid())
    on conflict (user_id) do nothing;
  update public.stars_balances set balance = balance - v_upgrade
   where user_id = auth.uid() and balance >= v_upgrade
   returning balance into v_bal;
  if v_bal is null then raise exception 'insufficient_stars'; end if;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      ref_type, ref_id, idempotency_key, actor_id, note)
  values (auth.uid(), -v_upgrade, v_bal, 'gift_send',
          'gift_ownership', p_ownership::text,
          'gift-upgrade:' || p_ownership::text, auth.uid(),
          'gift upgrade to collectible');
  select coalesce(max(serial_number), 0) + 1 into v_serial
    from public.gift_ownership where gift_id = v_own.gift_id;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set serial_number = v_serial, upgraded_at = now(),
         resale_stars = null, listed_at = null
   where id = p_ownership;
  v_chat := coalesce(v_own.owner_chat_id,
    public.gift_direct_chat(coalesce(v_own.acquired_from, auth.uid())));
  v_msg := public.gift_service_message(v_chat, auth.uid(), p_ownership,
    'unique', jsonb_build_object('upgrade', true));
  return jsonb_build_object('ok', true, 'ownership_id', p_ownership,
    'serial_number', v_serial,
    'balance', v_bal, 'message_id', v_msg, 'chat_id', v_chat,
    'duplicate', false);
end $$;

create or replace function public.convert_gift(p_ownership uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_own public.gift_ownership%rowtype;
  v_convert bigint; v_bal bigint; v_done public.stars_ledger%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or not public.gift_can_manage(v_own) then
    raise exception 'not_owner';
  end if;
  select * into v_done from public.stars_ledger
   where idempotency_key = 'gift-convert:' || p_ownership::text;
  if found then
    return jsonb_build_object('ok', true,
      'converted_stars', v_done.delta,
      'balance', v_done.balance_after, 'duplicate', true);
  end if;
  if v_own.status <> 'owned' then
    raise exception 'gift_not_convertible';
  end if;
  if v_own.serial_number is not null then
    raise exception 'collectible_not_convertible';
  end if;
  select coalesce(convert_stars, 0) into v_convert
    from public.gifts_catalog where id = v_own.gift_id;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set status = 'burned', is_displayed = false,
         pinned_to_top = false, pinned_order = null,
         resale_stars = null, listed_at = null
   where id = p_ownership;
  -- Converted Stars go to the managing user (chat-owned gifts have no
  -- Stars wallet of their own).
  insert into public.stars_balances(user_id) values (auth.uid())
    on conflict (user_id) do nothing;
  update public.stars_balances set balance = balance + v_convert
   where user_id = auth.uid() returning balance into v_bal;
  if v_convert > 0 then
    insert into public.stars_ledger(user_id, delta, balance_after, kind,
        ref_type, ref_id, idempotency_key, actor_id, note)
    values (auth.uid(), v_convert, v_bal, 'gift_receive',
            'gift_ownership', p_ownership::text,
            'gift-convert:' || p_ownership::text, auth.uid(),
            'gift converted to stars');
  end if;
  return jsonb_build_object('ok', true, 'converted_stars', v_convert,
                            'balance', v_bal, 'duplicate', false);
end $$;

create or replace function public.delete_gift(p_ownership uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_own public.gift_ownership%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or not public.gift_can_manage(v_own) then
    raise exception 'not_owner';
  end if;
  if v_own.status = 'burned' then
    return jsonb_build_object('ok', true, 'duplicate', true);
  end if;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set status = 'burned', is_displayed = false,
         pinned_to_top = false, pinned_order = null,
         resale_stars = null, listed_at = null
   where id = p_ownership;
  return jsonb_build_object('ok', true, 'duplicate', false);
end $$;

create or replace function public.set_gift_displayed(
  p_ownership uuid, p_displayed boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_own public.gift_ownership%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or not public.gift_can_manage(v_own) then
    raise exception 'not_owner';
  end if;
  if v_own.status <> 'owned' then raise exception 'gift_not_found'; end if;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set is_displayed = coalesce(p_displayed, true),
         pinned_to_top = case when coalesce(p_displayed, true)
                              then pinned_to_top else false end,
         pinned_order = case when coalesce(p_displayed, true)
                             then pinned_order end
   where id = p_ownership;
  return jsonb_build_object('ok', true,
    'is_displayed', coalesce(p_displayed, true));
end $$;

-- ---------- pin to top (full ordered set, original limit 6) ----------
create or replace function public.set_gifts_pinned(
  p_peer_user uuid, p_peer_chat uuid, p_ownerships uuid[])
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_count int;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  if coalesce(array_length(p_ownerships, 1), 0) > 6 then
    raise exception 'pin_limit';
  end if;
  if p_peer_chat is not null then
    if not public.is_chat_admin(p_peer_chat)
       and not public.is_owner_or_admin() then
      raise exception 'not_owner';
    end if;
  elsif coalesce(p_peer_user, auth.uid()) <> auth.uid()
        and not public.is_owner_or_admin() then
    raise exception 'not_owner';
  end if;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set pinned_to_top = false, pinned_order = null
   where status = 'owned' and pinned_to_top
     and ((p_peer_chat is not null and owner_chat_id = p_peer_chat)
       or (p_peer_chat is null
           and owner_id = coalesce(p_peer_user, auth.uid())));
  update public.gift_ownership o
     set pinned_to_top = true, pinned_order = t.ord, is_displayed = true
    from unnest(coalesce(p_ownerships, array[]::uuid[]))
         with ordinality as t(id, ord)
   where o.id = t.id and o.status = 'owned'
     and ((p_peer_chat is not null and o.owner_chat_id = p_peer_chat)
       or (p_peer_chat is null
           and o.owner_id = coalesce(p_peer_user, auth.uid())));
  get diagnostics v_count = row_count;
  return jsonb_build_object('ok', true, 'pinned', v_count);
end $$;

-- ---------- transfer (user or chat, idempotent) ----------
create or replace function public.transfer_gift_v2(
  p_ownership uuid, p_recipient uuid, p_recipient_chat uuid,
  p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_own public.gift_ownership%rowtype;
  v_key text; v_chat uuid; v_msg uuid;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  if num_nonnulls(p_recipient, p_recipient_chat) <> 1 then
    raise exception 'bad_recipient';
  end if;
  v_key := 'gift-xfer:' || auth.uid()::text || ':'
           || coalesce(nullif(trim(p_idempotency_key), ''),
                       gen_random_uuid()::text);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  if exists (select 1 from public.gift_transfers
              where idempotency_key = v_key) then
    return jsonb_build_object('ok', true, 'duplicate', true);
  end if;
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or not public.gift_can_manage(v_own)
     or v_own.status <> 'owned' then
    raise exception 'not_owner';
  end if;
  if p_recipient is not null then
    if p_recipient = v_own.owner_id then
      raise exception 'bad_recipient';
    end if;
    if not exists (select 1 from public.profiles
                    where id = p_recipient and not is_banned
                      and deleted_at is null) then
      raise exception 'bad_recipient';
    end if;
  elsif p_recipient_chat = v_own.owner_chat_id
        or not exists (select 1 from public.chats
                        where id = p_recipient_chat
                          and type in ('channel','megagroup',
                                       'group','forum')) then
    raise exception 'bad_recipient';
  end if;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set owner_id = p_recipient, owner_chat_id = p_recipient_chat,
         acquired_via = 'gift', acquired_from = auth.uid(),
         is_displayed = true, pinned_to_top = false,
         pinned_order = null, resale_stars = null, listed_at = null
   where id = p_ownership;
  -- gift_transfers.to_user_id is a profiles FK; chat transfers record
  -- the acting admin as the ledger party and the chat in kind detail
  -- via the service message below.
  insert into public.gift_transfers(ownership_id, from_user_id,
      to_user_id, kind, idempotency_key, status, completed_at)
  values (p_ownership,
          case when coalesce(p_recipient, auth.uid()) = auth.uid()
               then null else auth.uid() end,
          coalesce(p_recipient, auth.uid()), 'gift', v_key,
          'completed', now());
  v_chat := coalesce(p_recipient_chat,
                     public.gift_direct_chat(p_recipient));
  v_msg := public.gift_service_message(v_chat, auth.uid(), p_ownership,
    case when v_own.serial_number is not null then 'unique' else 'gift' end,
    jsonb_build_object('transferred', true, 'from_id', auth.uid()));
  return jsonb_build_object('ok', true, 'ownership_id', p_ownership,
    'message_id', v_msg, 'chat_id', v_chat, 'duplicate', false);
end $$;

create or replace function public.transfer_gift(
  p_ownership uuid, p_recipient uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
begin
  return public.transfer_gift_v2(p_ownership, p_recipient, null, null);
end $$;

-- ---------- resale: list, market, buy ----------
create or replace function public.set_gift_resale(
  p_ownership uuid, p_price bigint)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_own public.gift_ownership%rowtype;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  select * into v_own from public.gift_ownership
   where id = p_ownership for update;
  if not found or not public.gift_can_manage(v_own)
     or v_own.status <> 'owned' then
    raise exception 'not_owner';
  end if;
  if v_own.serial_number is null then
    raise exception 'not_collectible';
  end if;
  if p_price is not null and p_price <= 0 then
    raise exception 'bad_price';
  end if;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set resale_stars = p_price,
         listed_at = case when p_price is null then null else now() end,
         is_displayed = case when p_price is null
                             then is_displayed else true end
   where id = p_ownership;
  return jsonb_build_object('ok', true, 'resale_stars', p_price);
end $$;

create or replace function public.buy_resale_gift(
  p_slug text, p_serial integer, p_recipient uuid,
  p_recipient_chat uuid, p_message text, p_hide_name boolean,
  p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_own public.gift_ownership%rowtype;
  v_price bigint; v_bal bigint; v_seller_bal bigint;
  v_key text; v_existing public.stars_ledger%rowtype;
  v_seller uuid; v_recipient uuid; v_chat uuid; v_msg uuid;
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  if num_nonnulls(p_recipient, p_recipient_chat) > 1 then
    raise exception 'bad_recipient';
  end if;
  v_recipient := coalesce(p_recipient, auth.uid());
  v_key := 'gift-resale-buy:' || auth.uid()::text || ':'
           || coalesce(nullif(trim(p_idempotency_key), ''),
                       gen_random_uuid()::text);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select * into v_existing from public.stars_ledger
   where idempotency_key = v_key;
  if found then
    return jsonb_build_object('ownership_id', v_existing.ref_id,
      'balance', v_existing.balance_after, 'duplicate', true);
  end if;
  select o.* into v_own
    from public.gift_ownership o
    join public.gifts_catalog g on g.id = o.gift_id
   where g.slug = p_slug and o.serial_number = p_serial
     and o.status = 'owned' and o.resale_stars is not null
   for update of o;
  if not found then raise exception 'gift_unavailable'; end if;
  v_price := v_own.resale_stars;
  v_seller := v_own.owner_id;
  if v_seller is not null and v_seller = auth.uid() then
    raise exception 'own_gift';
  end if;
  if p_recipient_chat is not null then
    if not exists (select 1 from public.chats
                    where id = p_recipient_chat
                      and type in ('channel','megagroup',
                                   'group','forum')) then
      raise exception 'bad_recipient';
    end if;
  elsif not exists (select 1 from public.profiles
                     where id = v_recipient and not is_banned
                       and deleted_at is null) then
    raise exception 'bad_recipient';
  end if;
  insert into public.stars_balances(user_id) values (auth.uid())
    on conflict (user_id) do nothing;
  update public.stars_balances set balance = balance - v_price
   where user_id = auth.uid() and balance >= v_price
   returning balance into v_bal;
  if v_bal is null then raise exception 'insufficient_stars'; end if;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      ref_type, ref_id, idempotency_key, actor_id, note)
  values (auth.uid(), -v_price, v_bal, 'gift_send',
          'gift_ownership', v_own.id::text, v_key, auth.uid(),
          'resale gift purchase: ' || p_slug || '-' || p_serial);
  if v_seller is not null then
    insert into public.stars_balances(user_id) values (v_seller)
      on conflict (user_id) do nothing;
    update public.stars_balances set balance = balance + v_price
     where user_id = v_seller returning balance into v_seller_bal;
    insert into public.stars_ledger(user_id, delta, balance_after, kind,
        ref_type, ref_id, idempotency_key, actor_id, note)
    values (v_seller, v_price, v_seller_bal, 'gift_receive',
            'gift_ownership', v_own.id::text,
            v_key || ':seller', auth.uid(),
            'resale gift sold: ' || p_slug || '-' || p_serial);
  end if;
  perform set_config('flash.gift_transfer', '1', true);
  update public.gift_ownership
     set owner_id = case when p_recipient_chat is null
                         then v_recipient end,
         owner_chat_id = p_recipient_chat,
         acquired_via = 'resale', acquired_from = auth.uid(),
         message = left(coalesce(p_message, ''), 255),
         name_hidden = coalesce(p_hide_name, false),
         is_displayed = true, pinned_to_top = false,
         pinned_order = null, resale_stars = null, listed_at = null
   where id = v_own.id;
  insert into public.gift_transfers(ownership_id, from_user_id,
      to_user_id, kind, stars_amount, idempotency_key, status,
      completed_at)
  values (v_own.id,
          case when v_seller = coalesce(p_recipient, auth.uid())
               then null else v_seller end,
          coalesce(p_recipient, auth.uid()),
          'sale', v_price, v_key, 'completed', now());
  v_chat := coalesce(p_recipient_chat,
                     public.gift_direct_chat(v_recipient));
  v_msg := public.gift_service_message(v_chat, auth.uid(), v_own.id,
    'unique', jsonb_build_object('transferred', true,
                                 'resale_stars', v_price));
  return jsonb_build_object('ownership_id', v_own.id, 'balance', v_bal,
    'price', v_price, 'message_id', v_msg, 'chat_id', v_chat,
    'duplicate', false);
end $$;

-- ---------- channel gift notifications opt-in ----------
create or replace function public.set_chat_gift_notifications(
  p_chat uuid, p_enabled boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
begin
  if auth.uid() is null then raise exception 'not_authenticated'; end if;
  update public.chat_members
     set notify_settings = coalesce(notify_settings, '{}'::jsonb)
           || jsonb_build_object('star_gifts',
                                 coalesce(p_enabled, false))
   where chat_id = p_chat and user_id = auth.uid();
  if not found then raise exception 'not_member'; end if;
  return jsonb_build_object('ok', true,
    'enabled', coalesce(p_enabled, false));
end $$;

-- ---------- Admin: idempotent grant/test, stats, supply guard ----------
create or replace function public.admin_grant_gift_v2(
  p_gift uuid, p_user uuid, p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_id uuid; v_gift public.gifts_catalog%rowtype; v_key text;
  v_existing uuid;
begin
  perform public.admin_assert();
  v_key := 'admin-grant:' || coalesce(
    nullif(trim(p_idempotency_key), ''), gen_random_uuid()::text);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select (details->>'ownership')::uuid into v_existing
    from public.admin_audit_log
   where action = 'grant_gift' and details->>'idempotency_key' = v_key
   limit 1;
  if v_existing is not null then
    return jsonb_build_object('ownership_id', v_existing,
                              'duplicate', true);
  end if;
  select * into v_gift from public.gifts_catalog
   where id = p_gift for update;
  if not found then raise exception 'gift_not_found'; end if;
  if not exists (select 1 from public.profiles where id = p_user) then
    raise exception 'user_not_found';
  end if;
  if v_gift.supply_total is not null
     and v_gift.supply_minted >= v_gift.supply_total then
    raise exception 'sold_out';
  end if;
  insert into public.gift_ownership(gift_id, owner_id, acquired_via,
                                     acquired_from)
  values (p_gift, p_user, 'admin_grant', auth.uid())
  returning id into v_id;
  update public.gifts_catalog set supply_minted = supply_minted + 1
   where id = p_gift;
  perform public.gift_service_message(
    public.gift_direct_chat(p_user), auth.uid(), v_id, 'gift',
    jsonb_build_object('admin_grant', true));
  perform public.admin_audit('grant_gift', 'gift', p_gift::text,
    jsonb_build_object('user', p_user, 'ownership', v_id,
                       'idempotency_key', v_key));
  return jsonb_build_object('ownership_id', v_id, 'duplicate', false);
end $$;

create or replace function public.admin_test_gift_v2(
  p_gift uuid, p_user uuid, p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_key text; v_existing uuid; v_result jsonb;
begin
  perform public.admin_assert();
  v_key := 'admin-test:' || coalesce(
    nullif(trim(p_idempotency_key), ''), gen_random_uuid()::text);
  perform pg_advisory_xact_lock(hashtextextended(v_key, 0));
  select (details->>'ownership')::uuid into v_existing
    from public.admin_audit_log
   where action = 'test_gift' and details->>'idempotency_key' = v_key
   limit 1;
  if v_existing is not null then
    return jsonb_build_object('test_ownership_id', v_existing,
                              'duplicate', true);
  end if;
  v_result := public.admin_test_gift(p_gift, p_user);
  if p_user is not null
     and v_result->>'test_ownership_id' is not null then
    perform public.gift_service_message(
      public.gift_direct_chat(p_user), auth.uid(),
      (v_result->>'test_ownership_id')::uuid, 'gift',
      jsonb_build_object('admin_test', true));
  end if;
  perform public.admin_audit('test_gift', 'gift', p_gift::text,
    jsonb_build_object('test_user', p_user,
      'ownership', v_result->>'test_ownership_id',
      'idempotency_key', v_key));
  return v_result || jsonb_build_object('duplicate', false);
end $$;

create or replace function public.admin_gift_stats(p_gift uuid)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_gift public.gifts_catalog%rowtype; v jsonb;
begin
  perform public.admin_assert();
  select * into v_gift from public.gifts_catalog where id = p_gift;
  if not found then raise exception 'gift_not_found'; end if;
  select jsonb_build_object(
    'slug', v_gift.slug, 'name', v_gift.name,
    'stars_price', v_gift.stars_price,
    'is_active', v_gift.is_active,
    'supply_total', v_gift.supply_total,
    'supply_minted', v_gift.supply_minted,
    'supply_remains', case when v_gift.supply_total is null then null
      else greatest(0, v_gift.supply_total - v_gift.supply_minted) end,
    'owned_now', (select count(*) from public.gift_ownership
                   where gift_id = p_gift and status = 'owned'),
    'collectibles', (select count(*) from public.gift_ownership
                      where gift_id = p_gift and status = 'owned'
                        and serial_number is not null),
    'listed_for_resale', (select count(*) from public.gift_ownership
                           where gift_id = p_gift and status = 'owned'
                             and resale_stars is not null),
    'burned', (select count(*) from public.gift_ownership
                where gift_id = p_gift and status = 'burned'),
    'revenue_stars', coalesce((select sum(-delta)
      from public.stars_ledger
      where kind = 'gift_send' and delta < 0
        and (note = 'gift purchase: ' || v_gift.slug
             or ref_id in (select id::text from public.gift_ownership
                            where gift_id = p_gift))), 0),
    'resale_volume_stars', coalesce((select sum(stars_amount)
      from public.gift_transfers t
      join public.gift_ownership o on o.id = t.ownership_id
      where o.gift_id = p_gift and t.kind = 'sale'
        and t.status = 'completed'), 0),
    'recent_audit', coalesce((select jsonb_agg(a order by a.created_at desc)
      from (select action, details, created_at
              from public.admin_audit_log
             where target_type = 'gift' and target_id = p_gift::text
             order by created_at desc limit 10) a), '[]'::jsonb))
  into v;
  return v;
end $$;

-- Upsert v4: never shrink supply below what is already minted, and a
-- changed animation drops the stale byte size (client re-derives it).
create or replace function public.admin_upsert_gift_v4(
  p_slug text, p_name text, p_description text, p_price bigint,
  p_supply integer, p_rarity text, p_media_url text,
  p_animation_url text, p_animation_type text, p_preview_url text,
  p_active boolean, p_convert_stars bigint, p_upgrade_stars bigint)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_existing public.gifts_catalog%rowtype; v_result jsonb;
begin
  perform public.admin_assert();
  select * into v_existing from public.gifts_catalog
   where slug = lower(trim(coalesce(p_slug, '')));
  if found and p_supply is not null
     and p_supply < v_existing.supply_minted then
    raise exception 'supply_below_minted';
  end if;
  v_result := public.admin_upsert_gift_v3(p_slug, p_name, p_description,
    p_price, p_supply, p_rarity, p_media_url, p_animation_url,
    p_animation_type, p_preview_url, p_active, p_convert_stars,
    p_upgrade_stars);
  if found and v_existing.animation_url is distinct from p_animation_url then
    update public.gifts_catalog set animation_size = null
     where id = v_existing.id;
  end if;
  return v_result;
end $$;

-- Realtime: ownership/catalog/transfers already published (v8); make
-- sure the service messages and balances ride the same channel.
do $$
declare t text;
begin
  foreach t in array array['gift_ownership','gifts_catalog',
                           'gift_transfers','stars_balances',
                           'stars_ledger','messages']
  loop
    if not exists (select 1 from pg_publication_tables
                    where pubname = 'supabase_realtime'
                      and schemaname = 'public' and tablename = t) then
      execute format('alter publication supabase_realtime add table public.%I', t);
    end if;
  end loop;
end $$;

-- Verify after applying:
--   select slug, name, stars_price, supply_total from public.gifts_catalog
--    where is_active order by stars_price;  -- exactly the 12 gifts
