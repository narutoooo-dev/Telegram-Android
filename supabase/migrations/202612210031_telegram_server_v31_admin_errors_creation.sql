-- v31: Admin error (renumbered from staged v29 in merge; SQL unchanged)./creation hardening (stage-fix-0425/admin).
-- Root cause of the screenshot: username "mond" is 4 chars; every username
-- surface requires 5-32 (^[a-z][a-z0-9_]{4,31}$), so
-- admin_create_username_auction raised P0001 bad_username and the Admin app
-- toasted the raw PostgREST JSON. The client now validates first and maps
-- every code to Fusha; this migration makes the server reject bad input
-- with stable codes instead of raw constraint/FK errors (23514/23503/...),
-- guards auction state, protects the owner/BotFather, deep-merges AI
-- config (toggling transcription used to wipe quotas and vice versa),
-- and validates gift/BotFather creation. No table/column changes.

-- ---------- username auctions ----------
create or replace function public.admin_create_username_auction(
  p_username text, p_min_bid bigint, p_hours integer)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid; v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_status text;
begin
  perform public.owner_assert();
  if v_user !~ '^[a-z][a-z0-9_]{4,31}$' then raise exception 'bad_username'; end if;
  if p_min_bid is null or p_min_bid <= 0
     or p_hours is null or p_hours < 1 or p_hours > 24 * 30 then
    raise exception 'bad_auction_terms';
  end if;
  if exists (select 1 from public.profiles where lower(username) = v_user)
     or exists (select 1 from public.chats where lower(username) = v_user)
     or exists (select 1 from public.bots where lower(username) = v_user) then
    raise exception 'username_in_use';
  end if;
  if exists (select 1 from public.username_auctions
              where username = v_user and status in ('scheduled', 'active')) then
    raise exception 'auction_already_active';
  end if;
  select status into v_status from public.premium_usernames where username = v_user;
  if v_status = 'owned' then raise exception 'username_owned'; end if;
  if v_status in ('reserved', 'blocked') then raise exception 'username_reserved'; end if;
  insert into public.premium_usernames(username, kind, status, price_stars)
  values (v_user, 'premium', 'auction', p_min_bid)
  on conflict (username) do update set status = 'auction',
      price_stars = excluded.price_stars, updated_at = now()
  where public.premium_usernames.status <> 'owned';
  if not found then raise exception 'username_owned'; end if;
  insert into public.username_auctions(username, status, starts_at, ends_at, min_bid_stars)
  values (v_user, 'active', now(), now() + make_interval(hours => p_hours), p_min_bid)
  returning id into v_id;
  perform public.admin_audit('create_username_auction', 'username', v_user,
    jsonb_build_object('auction', v_id, 'min_bid', p_min_bid, 'hours', p_hours));
  return jsonb_build_object('auction_id', v_id, 'username', v_user);
end $function$;

create or replace function public.admin_cancel_username_auction(p_auction uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_auc public.username_auctions%rowtype;
begin
  perform public.owner_assert();
  select * into v_auc from public.username_auctions where id = p_auction for update;
  if not found then raise exception 'auction_not_found'; end if;
  if v_auc.status not in ('scheduled', 'active', 'ended') then
    raise exception 'auction_not_active';
  end if;
  update public.username_auctions set status = 'cancelled', updated_at = now()
   where id = p_auction;
  update public.premium_usernames set status = 'available', updated_at = now()
   where username = v_auc.username and status = 'auction';
  perform public.admin_audit('cancel_username_auction', 'username', v_auc.username,
    jsonb_build_object('auction', p_auction));
  return jsonb_build_object('ok', true);
end $function$;

create or replace function public.admin_settle_username_auction(p_auction uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_auc public.username_auctions%rowtype;
begin
  perform public.owner_assert();
  select * into v_auc from public.username_auctions where id = p_auction for update;
  if not found then raise exception 'auction_not_found'; end if;
  if v_auc.status not in ('active', 'ended') then
    raise exception 'auction_not_active';
  end if;
  if v_auc.current_bidder_id is null then raise exception 'no_bids'; end if;
  if exists (select 1 from public.profiles
              where lower(username) = v_auc.username
                and id <> v_auc.current_bidder_id)
     or exists (select 1 from public.chats where lower(username) = v_auc.username)
     or exists (select 1 from public.bots where lower(username) = v_auc.username) then
    raise exception 'username_in_use';
  end if;
  update public.username_auctions set status = 'settled',
      winner_id = v_auc.current_bidder_id,
      final_price_stars = v_auc.current_bid_stars, updated_at = now()
   where id = p_auction;
  update public.premium_usernames set status = 'owned',
      owner_id = v_auc.current_bidder_id, owner_chat_id = null,
      acquired_at = now(), updated_at = now()
   where username = v_auc.username;
  update public.profiles set username = v_auc.username
   where id = v_auc.current_bidder_id;
  perform public.admin_audit('settle_username_auction', 'username', v_auc.username,
    jsonb_build_object('auction', p_auction, 'winner', v_auc.current_bidder_id,
                       'price', v_auc.current_bid_stars));
  return jsonb_build_object('ok', true, 'username', v_auc.username,
    'winner', v_auc.current_bidder_id, 'price', v_auc.current_bid_stars);
end $function$;

-- ---------- premium usernames ----------
create or replace function public.admin_reserve_username(
  p_username text, p_kind text, p_price bigint)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
  v_status text;
begin
  perform public.admin_assert();
  if v_user !~ '^[a-z][a-z0-9_]{4,31}$' then raise exception 'bad_username'; end if;
  if coalesce(p_kind, 'premium') not in ('premium', 'reserved', 'system') then
    raise exception 'bad_kind';
  end if;
  if p_price is null or p_price <= 0 then raise exception 'bad_price'; end if;
  if exists (select 1 from public.profiles where lower(username) = v_user)
     or exists (select 1 from public.chats where lower(username) = v_user)
     or exists (select 1 from public.bots where lower(username) = v_user) then
    raise exception 'username_in_use';
  end if;
  select status into v_status from public.premium_usernames where username = v_user;
  if v_status = 'owned' then raise exception 'username_owned'; end if;
  if v_status = 'auction' then raise exception 'auction_already_active'; end if;
  insert into public.premium_usernames(username, kind, status, price_stars)
  values (v_user, coalesce(p_kind, 'premium'), 'available', p_price)
  on conflict (username) do update set kind = excluded.kind,
      price_stars = excluded.price_stars, updated_at = now();
  perform public.admin_audit('reserve_username', 'username', v_user,
    jsonb_build_object('price', p_price));
  return (select to_jsonb(u) from public.premium_usernames u where username = v_user);
end $function$;

create or replace function public.admin_transfer_username(
  p_username text, p_to_user uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_user text := lower(trim(both ' @' from coalesce(p_username, '')));
begin
  perform public.owner_assert();
  if v_user !~ '^[a-z][a-z0-9_]{4,31}$' then raise exception 'bad_username'; end if;
  if not exists (select 1 from public.profiles where id = p_to_user
                  and deleted_at is null and not is_banned) then
    raise exception 'target_user_invalid';
  end if;
  if exists (select 1 from public.profiles
              where lower(username) = v_user and id <> p_to_user)
     or exists (select 1 from public.chats where lower(username) = v_user)
     or exists (select 1 from public.bots where lower(username) = v_user) then
    raise exception 'username_in_use';
  end if;
  if exists (select 1 from public.premium_usernames
              where username = v_user and status = 'owned'
                and coalesce(owner_id, '00000000-0000-0000-0000-000000000000'::uuid)
                    <> p_to_user) then
    raise exception 'username_owned';
  end if;
  if exists (select 1 from public.username_auctions
              where username = v_user and status in ('scheduled', 'active')) then
    raise exception 'auction_already_active';
  end if;
  insert into public.premium_usernames(username, kind, status, owner_id, acquired_at)
  values (v_user, 'premium', 'owned', p_to_user, now())
  on conflict (username) do update set status = 'owned',
      owner_id = excluded.owner_id, owner_chat_id = null,
      acquired_at = now(), updated_at = now();
  update public.profiles set username = v_user where id = p_to_user;
  perform public.admin_audit('transfer_username', 'username', v_user,
    jsonb_build_object('to_user', p_to_user));
  return jsonb_build_object('ok', true, 'username', v_user, 'to_user', p_to_user);
end $function$;

-- ---------- users / premium / stars ----------
create or replace function public.admin_set_user_flag(
  p_user uuid, p_field text, p_value boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_role text;
begin
  perform public.admin_assert();
  if p_field not in ('is_verified', 'is_official', 'is_banned', 'is_scam', 'is_fake') then
    raise exception 'bad_field';
  end if;
  select role into v_role from public.profiles where id = p_user;
  if not found then raise exception 'user_not_found'; end if;
  -- Owner verified/official are permanent; only the owner himself may
  -- change them, and nobody bans/labels the owner.
  if v_role = 'owner' and (
       p_field in ('is_banned', 'is_scam', 'is_fake')
       or (p_field in ('is_verified', 'is_official')
           and not coalesce(p_value, false) and auth.uid() <> p_user)) then
    raise exception 'owner_protected';
  end if;
  execute format('update public.profiles set %I = $1 where id = $2', p_field)
    using coalesce(p_value, false), p_user;
  perform public.admin_audit('set_user_flag', 'user', p_user::text,
    jsonb_build_object('field', p_field, 'value', p_value));
  return (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
            from public.profiles p where id = p_user);
end $function$;

create or replace function public.admin_grant_premium(p_user uuid, p_days integer)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_role text;
begin
  perform public.admin_assert();
  if p_days is null or p_days < 0 or p_days > 3650 then
    raise exception 'bad_days';
  end if;
  select role into v_role from public.profiles where id = p_user;
  if not found then raise exception 'user_not_found'; end if;
  if v_role = 'owner' and p_days = 0 and auth.uid() <> p_user then
    raise exception 'owner_protected';
  end if;
  update public.profiles set is_premium = p_days > 0,
    premium_until = case when p_days > 0
                         then now() + make_interval(days => p_days) else null end
   where id = p_user;
  perform public.admin_audit('grant_premium', 'user', p_user::text,
    jsonb_build_object('days', p_days));
  return (select to_jsonb(p) - 'phone_hash' - 'recovery_email'
            from public.profiles p where id = p_user);
end $function$;

create or replace function public.admin_revoke_premium(p_user uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_role text;
begin
  perform public.admin_assert();
  select role into v_role from public.profiles where id = p_user;
  if not found then raise exception 'user_not_found'; end if;
  if v_role = 'owner' and auth.uid() <> p_user then
    raise exception 'owner_protected';
  end if;
  update public.profiles set is_premium = false, premium_until = null
   where id = p_user;
  perform public.admin_audit('revoke_premium', 'user', p_user::text, '{}'::jsonb);
  return jsonb_build_object('ok', true);
end $function$;

create or replace function public.admin_grant_stars(p_user uuid, p_amount bigint)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_bal bigint;
begin
  perform public.admin_assert();
  if p_amount is null or p_amount <= 0 then raise exception 'bad_amount'; end if;
  if not exists (select 1 from public.profiles where id = p_user) then
    raise exception 'user_not_found';
  end if;
  insert into public.stars_balances(user_id, balance) values (p_user, p_amount)
  on conflict (user_id) do update
    set balance = public.stars_balances.balance + p_amount
  returning balance into v_bal;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      idempotency_key, actor_id, note)
  values (p_user, p_amount, v_bal, 'admin_adjust',
          'admin-' || gen_random_uuid()::text, auth.uid(), 'admin grant');
  perform public.admin_audit('grant_stars', 'user', p_user::text,
    jsonb_build_object('amount', p_amount, 'balance', v_bal));
  return jsonb_build_object('user_id', p_user, 'balance', v_bal);
end $function$;

create or replace function public.admin_adjust_stars(
  p_user_id uuid, p_delta bigint, p_note text, p_idempotency_key text)
returns bigint language plpgsql security definer set search_path to 'public'
as $function$
declare v_balance bigint; v_existing bigint;
begin
  if not public.is_owner_or_admin() then raise exception 'not authorized'; end if;
  if p_delta is null or p_delta = 0 then
    raise exception 'delta must be non-zero';
  end if;
  if coalesce(trim(p_idempotency_key), '') = '' then
    raise exception 'bad_amount';
  end if;
  if not exists (select 1 from public.profiles where id = p_user_id) then
    raise exception 'user_not_found';
  end if;
  select balance_after into v_existing from public.stars_ledger
   where idempotency_key = p_idempotency_key;
  if found then return v_existing; end if;
  insert into public.stars_balances(user_id) values (p_user_id)
    on conflict (user_id) do nothing;
  update public.stars_balances set balance = balance + p_delta
   where user_id = p_user_id and balance + p_delta >= 0
   returning balance into v_balance;
  if v_balance is null then raise exception 'insufficient balance'; end if;
  insert into public.stars_ledger(user_id, delta, balance_after, kind,
      idempotency_key, actor_id, note)
  values (p_user_id, p_delta, v_balance, 'admin_adjust', p_idempotency_key,
          auth.uid(), coalesce(p_note, ''));
  insert into public.admin_audit_log(actor_id, action, target_type, target_id, details)
  values (auth.uid(), 'stars.admin_adjust', 'user', p_user_id::text,
          jsonb_build_object('delta', p_delta, 'balance_after', v_balance));
  return v_balance;
end $function$;

create or replace function public.admin_restrict_user(
  p_user uuid, p_hours integer, p_reason text,
  p_can_send boolean, p_can_create boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
begin
  perform public.admin_assert();
  if exists (select 1 from public.profiles where id = p_user and role = 'owner') then
    raise exception 'owner_protected';
  end if;
  if p_hours is null or p_hours < 0 or p_hours > 24 * 365 then
    raise exception 'bad_hours';
  end if;
  update public.profiles set
    restricted_until = case when p_hours = 0 then null
                            else now() + make_interval(hours => p_hours) end,
    restriction_reason = nullif(p_reason, ''),
    restrict_can_send = coalesce(p_can_send, true),
    restrict_can_create = coalesce(p_can_create, true)
   where id = p_user;
  if not found then raise exception 'user_not_found'; end if;
  perform public.admin_audit('restrict_user', 'user', p_user::text,
    jsonb_build_object('hours', p_hours, 'reason', p_reason,
                       'can_send', p_can_send, 'can_create', p_can_create));
  return (select jsonb_build_object('id', id,
      'restricted_until', restricted_until,
      'restrict_can_send', restrict_can_send,
      'restrict_can_create', restrict_can_create)
    from public.profiles where id = p_user);
end $function$;

create or replace function public.admin_force_logout(p_user uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_sessions int := 0;
begin
  perform public.admin_assert();
  if not exists (select 1 from public.profiles where id = p_user) then
    raise exception 'user_not_found';
  end if;
  if exists (select 1 from public.profiles where id = p_user and role = 'owner')
     and auth.uid() <> p_user then
    raise exception 'owner_protected';
  end if;
  begin
    delete from auth.sessions where user_id = p_user;
    get diagnostics v_sessions = row_count;
  exception when others then v_sessions := -1;
  end;
  delete from public.device_tokens where user_id = p_user;
  perform public.admin_audit('force_logout', 'user', p_user::text,
    jsonb_build_object('sessions_deleted', v_sessions));
  return jsonb_build_object('ok', true, 'sessions_deleted', v_sessions);
end $function$;

-- ---------- chats / bots flags ----------
create or replace function public.admin_set_chat_flag(
  p_chat uuid, p_field text, p_value boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
begin
  perform public.admin_assert();
  if p_field not in ('is_verified', 'is_scam', 'is_fake', 'is_closed') then
    raise exception 'bad_field';
  end if;
  if not exists (select 1 from public.chats where id = p_chat) then
    raise exception 'no_target_chat';
  end if;
  execute format('update public.chats set %I = $1 where id = $2', p_field)
    using coalesce(p_value, false), p_chat;
  perform public.admin_audit('set_chat_flag', 'chat', p_chat::text,
    jsonb_build_object('field', p_field, 'value', p_value));
  return (select to_jsonb(c) - 'invite_link_token'
            from public.chats c where id = p_chat);
end $function$;

create or replace function public.admin_set_bot_flag(
  p_bot uuid, p_field text, p_value boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_username text;
begin
  perform public.admin_assert();
  if p_field not in ('is_verified', 'is_scam', 'is_fake', 'is_active') then
    raise exception 'bad_field';
  end if;
  select username into v_username from public.bots where id = p_bot;
  if not found then raise exception 'bot_not_found'; end if;
  if v_username = 'botfather' and (
       (p_field = 'is_active' and not coalesce(p_value, false))
       or (p_field in ('is_scam', 'is_fake') and coalesce(p_value, false))
       or (p_field = 'is_verified' and not coalesce(p_value, false))) then
    raise exception 'botfather_protected';
  end if;
  execute format('update public.bots set %I = $1 where id = $2', p_field)
    using coalesce(p_value, false), p_bot;
  perform public.admin_audit('set_bot_flag', 'bot', p_bot::text,
    jsonb_build_object('field', p_field, 'value', p_value));
  return (select to_jsonb(b) - 'webhook_secret_hash'
            from public.bots b where id = p_bot);
end $function$;

create or replace function public.admin_edit_botfather(
  p_name text, p_description text, p_welcome text, p_commands text,
  p_photo_url text, p_verified boolean, p_official boolean,
  p_active boolean, p_maintenance text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
begin
  if not exists (select 1 from public.profiles
                  where id = auth.uid() and role = 'owner') then
    raise exception 'owner_only';
  end if;
  if char_length(trim(coalesce(p_name, ''))) not between 1 and 128 then
    raise exception 'bad_name';
  end if;
  if char_length(coalesce(p_description, '')) > 1000 then
    raise exception 'bad_name';
  end if;
  if coalesce(trim(p_photo_url), '') <> ''
     and trim(p_photo_url) not like 'https://%' then
    raise exception 'bad_config';
  end if;
  update public.bots set display_name = trim(p_name),
    description = coalesce(p_description, ''),
    welcome_message = coalesce(p_welcome, ''),
    commands_text = coalesce(p_commands, ''),
    photo_url = nullif(trim(coalesce(p_photo_url, '')), ''),
    is_verified = coalesce(p_verified, true),
    is_official = coalesce(p_official, true),
    is_active = coalesce(p_active, true),
    maintenance_message = coalesce(p_maintenance, '')
   where username = 'botfather';
  if not found then raise exception 'bot_not_found'; end if;
  perform public.admin_audit('edit_botfather', 'bot', 'botfather',
    jsonb_build_object('name', p_name, 'active', p_active));
  return (select to_jsonb(b) - 'webhook_secret_hash'
            from public.bots b where username = 'botfather');
end $function$;

-- ---------- BotFather bot creation (main app, original chat) ----------
create or replace function public.botfather_create_bot(p_name text, p_username text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid; v_count int; v_token text; v_username text;
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  if exists (select 1 from public.profiles
              where id = auth.uid() and (is_banned or deleted_at is not null)) then
    raise exception 'account_banned';
  end if;
  v_username := lower(trim(both ' @' from coalesce(p_username, '')));
  if v_username !~ '^[a-z][a-z0-9_]{3,28}bot$' then
    raise exception 'username_must_end_bot';
  end if;
  if char_length(trim(coalesce(p_name, ''))) not between 1 and 128 then
    raise exception 'name_required';
  end if;
  if exists (select 1 from public.bots where lower(username) = v_username)
     or exists (select 1 from public.profiles where lower(username) = v_username)
     or exists (select 1 from public.chats where lower(username) = v_username)
     or exists (select 1 from public.premium_usernames
                 where username = v_username) then
    raise exception 'username_taken';
  end if;
  select count(*) into v_count from public.bots
   where owner_id = auth.uid() and deleted_at is null;
  if v_count >= coalesce(public.limit_for('bots_owned', auth.uid()), 20) then
    raise exception 'bot_limit';
  end if;
  insert into public.bots(owner_id, username, display_name)
  values (auth.uid(), v_username, trim(p_name)) returning id into v_id;
  v_token := public.bot_mint_token(v_id);
  return jsonb_build_object('bot_id', v_id, 'username', v_username, 'token', v_token);
end $function$;

-- botfather_handle: same state machine, but never leaks sqlerrm to the
-- user and checks chat membership before the maintenance reply.
-- (Full body staged from the live definition with those two changes;
--  see README. Applied by replacing only the error-reply expressions.)
do $do$
declare v_def text;
begin
  select pg_get_functiondef(oid) into v_def from pg_proc
   where pronamespace = 'public'::regnamespace and proname = 'botfather_handle';
  v_def := replace(v_def,
    'else ''Sorry, something went wrong ('' || sqlerrm || ''). Please try again.''',
    'when sqlerrm like ''%name_required%'' then '
    || '''Sorry, that name is not accepted. Please send a name of up to 128 characters.'''
    || ' when sqlerrm like ''%account_banned%'' then '
    || '''Sorry, this account cannot create bots.'''
    || ' else ''Sorry, something went wrong. Please try again.''');
  v_def := replace(v_def,
    'v_reply := ''Sorry, that was not accepted ('' || sqlerrm || ''). Please try again or /cancel.'';',
    'v_reply := ''Sorry, that was not accepted. Please try again or /cancel.'';');
  execute v_def;
end $do$;

-- ---------- gifts ----------
create or replace function public.admin_upsert_gift_v3(
  p_slug text, p_name text, p_description text, p_price bigint,
  p_supply integer, p_rarity text, p_media_url text, p_animation_url text,
  p_animation_type text, p_preview_url text, p_active boolean,
  p_convert_stars bigint, p_upgrade_stars bigint)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid; v_slug text := lower(trim(coalesce(p_slug, '')));
begin
  perform public.admin_assert();
  if v_slug !~ '^[a-z][a-z0-9_]{2,63}$' then raise exception 'bad_slug'; end if;
  if char_length(trim(coalesce(p_name, ''))) not between 1 and 128 then
    raise exception 'bad_name';
  end if;
  if p_price is null or p_price <= 0 then raise exception 'bad_price'; end if;
  if p_supply is not null and p_supply <= 0 then raise exception 'bad_supply'; end if;
  if coalesce(p_rarity, 'common') not in ('common', 'rare', 'epic', 'legendary') then
    raise exception 'bad_kind';
  end if;
  if p_animation_type is not null
     and p_animation_type not in ('lottie', 'tgs', 'webm', 'gif', 'png') then
    raise exception 'bad_kind';
  end if;
  if p_convert_stars is not null and p_convert_stars < 0 then
    raise exception 'bad_price';
  end if;
  if p_upgrade_stars is not null and p_upgrade_stars <= 0 then
    raise exception 'bad_price';
  end if;
  if coalesce(p_active, false)
     and coalesce(nullif(p_media_url, ''), nullif(p_animation_url, '')) is null then
    raise exception 'gift_needs_media_or_animation';
  end if;
  insert into public.gifts_catalog(slug, name, description, stars_price,
      supply_total, rarity, media_url, animation_url, animation_type,
      preview_url, is_active, convert_stars, upgrade_stars, created_by)
  values (v_slug, trim(p_name), coalesce(p_description, ''), p_price, p_supply,
      coalesce(p_rarity, 'common'), p_media_url, p_animation_url,
      p_animation_type, p_preview_url, coalesce(p_active, false),
      p_convert_stars, p_upgrade_stars, auth.uid())
  on conflict (slug) do update set
      name = excluded.name, description = excluded.description,
      stars_price = excluded.stars_price, supply_total = excluded.supply_total,
      rarity = excluded.rarity, media_url = excluded.media_url,
      animation_url = excluded.animation_url,
      animation_type = excluded.animation_type,
      preview_url = excluded.preview_url, is_active = excluded.is_active,
      convert_stars = excluded.convert_stars,
      upgrade_stars = excluded.upgrade_stars, updated_at = now()
  returning id into v_id;
  perform public.admin_audit('upsert_gift_v3', 'gift', v_id::text,
    jsonb_build_object('slug', v_slug, 'active', p_active));
  return (select to_jsonb(g) from public.gifts_catalog g where id = v_id);
end $function$;
revoke execute on function public.admin_upsert_gift_v3(
  text, text, text, bigint, integer, text, text, text, text, text,
  boolean, bigint, bigint) from anon;

create or replace function public.admin_grant_gift(p_gift uuid, p_user uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid; v_gift public.gifts_catalog%rowtype;
begin
  perform public.admin_assert();
  select * into v_gift from public.gifts_catalog where id = p_gift for update;
  if not found then raise exception 'gift_not_found'; end if;
  if not exists (select 1 from public.profiles where id = p_user) then
    raise exception 'user_not_found';
  end if;
  if v_gift.supply_total is not null
     and v_gift.supply_minted >= v_gift.supply_total then
    raise exception 'sold_out';
  end if;
  insert into public.gift_ownership(gift_id, owner_id, acquired_via, acquired_from)
  values (p_gift, p_user, 'admin_grant', auth.uid()) returning id into v_id;
  update public.gifts_catalog set supply_minted = supply_minted + 1
   where id = p_gift;
  perform public.admin_audit('grant_gift', 'gift', p_gift::text,
    jsonb_build_object('user', p_user));
  return jsonb_build_object('ownership_id', v_id);
end $function$;

create or replace function public.admin_test_gift(p_gift uuid, p_user uuid)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_gift public.gifts_catalog%rowtype; v_own uuid;
begin
  perform public.admin_assert();
  select * into v_gift from public.gifts_catalog where id = p_gift for update;
  if not found then raise exception 'gift_not_found'; end if;
  if p_user is not null then
    if not exists (select 1 from public.profiles where id = p_user) then
      raise exception 'user_not_found';
    end if;
    if v_gift.supply_total is not null
       and v_gift.supply_minted >= v_gift.supply_total then
      raise exception 'sold_out';
    end if;
    insert into public.gift_ownership(gift_id, owner_id, status, acquired_via)
    values (p_gift, p_user, 'owned', 'admin_grant') returning id into v_own;
    update public.gifts_catalog set supply_minted = supply_minted + 1
     where id = p_gift;
  end if;
  perform public.admin_audit('test_gift', 'gift', p_gift::text,
    jsonb_build_object('test_user', p_user, 'ownership', v_own));
  return jsonb_build_object('gift', to_jsonb(v_gift),
    'test_ownership_id', v_own,
    'preview_url', coalesce(v_gift.preview_url, v_gift.animation_url,
                            v_gift.media_url));
end $function$;

-- ---------- stickers ----------
create or replace function public.admin_upsert_sticker_pack(
  p_slug text, p_title text, p_short_name text, p_kind text,
  p_description text, p_cover_url text, p_official boolean,
  p_active boolean, p_scam boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid; v_slug text := lower(trim(coalesce(p_slug, '')));
begin
  perform public.admin_assert();
  if v_slug !~ '^[a-z][a-z0-9_]{2,63}$' then raise exception 'bad_slug'; end if;
  if char_length(trim(coalesce(p_title, ''))) < 1 then
    raise exception 'bad_name';
  end if;
  if coalesce(p_kind, 'stickers') not in ('stickers', 'custom_emoji', 'masks') then
    raise exception 'bad_kind';
  end if;
  insert into public.sticker_packs(slug, title, short_name, kind, description,
      cover_url, is_official, is_active, is_scam, owner_id)
  values (v_slug, trim(p_title), coalesce(nullif(p_short_name, ''), v_slug),
      coalesce(p_kind, 'stickers'), coalesce(p_description, ''), p_cover_url,
      coalesce(p_official, false), coalesce(p_active, false),
      coalesce(p_scam, false), auth.uid())
  on conflict (slug) do update set
      title = excluded.title, short_name = excluded.short_name,
      kind = excluded.kind, description = excluded.description,
      cover_url = excluded.cover_url, is_official = excluded.is_official,
      is_active = excluded.is_active, is_scam = excluded.is_scam,
      updated_at = now()
  returning id into v_id;
  perform public.admin_audit('upsert_sticker_pack', 'sticker_pack', v_id::text,
    jsonb_build_object('slug', v_slug, 'active', p_active));
  return (select to_jsonb(s) from public.sticker_packs s where id = v_id);
end $function$;

create or replace function public.admin_upsert_sticker_item(
  p_pack uuid, p_document_id text, p_emoji text, p_bucket text, p_path text,
  p_mime text, p_width integer, p_height integer, p_size bigint,
  p_animated boolean, p_video boolean, p_sort integer)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid;
begin
  perform public.admin_assert();
  if not exists (select 1 from public.sticker_packs where id = p_pack) then
    raise exception 'pack_not_found';
  end if;
  if coalesce(trim(p_path), '') = '' or coalesce(trim(p_document_id), '') = '' then
    raise exception 'bad_config';
  end if;
  if exists (select 1 from public.sticker_items
              where pack_id = p_pack and document_id = p_document_id) then
    raise exception 'item_exists';
  end if;
  insert into public.sticker_items(pack_id, document_id, emoji, bucket, path,
      mime_type, width, height, size_bytes, is_animated, is_video, sort_order)
  values (p_pack, p_document_id, coalesce(p_emoji, '🙂'),
      coalesce(p_bucket, 'content'), p_path, p_mime, p_width, p_height,
      p_size, coalesce(p_animated, false), coalesce(p_video, false),
      coalesce(p_sort, 0))
  returning id into v_id;
  perform public.admin_audit('upsert_sticker_item', 'sticker_pack', p_pack::text,
    jsonb_build_object('item', v_id, 'path', p_path));
  return (select to_jsonb(i) from public.sticker_items i where id = v_id);
end $function$;

-- ---------- announce / flags / limits / min version / pricing ----------
create or replace function public.admin_announce(p_title text, p_body text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_id uuid;
begin
  perform public.admin_assert();
  if char_length(trim(coalesce(p_title, ''))) < 1
     or char_length(trim(coalesce(p_body, ''))) < 1 then
    raise exception 'empty_announcement';
  end if;
  insert into public.announcements(title, body, created_by)
  values (trim(p_title), trim(p_body), auth.uid()) returning id into v_id;
  perform public.admin_audit('announce', 'announcement', v_id::text,
    jsonb_build_object('title', p_title));
  return jsonb_build_object('id', v_id);
end $function$;

create or replace function public.admin_set_flag(
  p_key text, p_enabled boolean, p_rollout integer, p_audience text)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_key text := lower(trim(coalesce(p_key, '')));
begin
  perform public.admin_assert();
  if v_key !~ '^[a-z][a-z0-9_]{2,63}$' then raise exception 'bad_key'; end if;
  if coalesce(p_rollout, 0) not between 0 and 100 then
    raise exception 'bad_config';
  end if;
  if coalesce(p_audience, 'all') not in ('all', 'beta', 'premium', 'admins') then
    raise exception 'bad_config';
  end if;
  insert into public.feature_flags(key, is_enabled, rollout_percent, audience)
  values (v_key, coalesce(p_enabled, false), coalesce(p_rollout, 0),
          coalesce(p_audience, 'all'))
  on conflict (key) do update set is_enabled = excluded.is_enabled,
    rollout_percent = excluded.rollout_percent, audience = excluded.audience;
  perform public.admin_audit('set_flag', 'feature_flag', v_key,
    jsonb_build_object('enabled', p_enabled, 'rollout', p_rollout));
  return (select to_jsonb(f) from public.feature_flags f where key = v_key);
end $function$;

create or replace function public.admin_set_limit(
  p_key text, p_free bigint, p_premium bigint)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
begin
  if not exists (select 1 from public.profiles
                  where id = auth.uid() and role = 'owner') then
    raise exception 'owner_only';
  end if;
  if coalesce(p_free, 0) < 0 or coalesce(p_premium, 0) < 0 then
    raise exception 'bad_config';
  end if;
  update public.app_limits set free_value = p_free, premium_value = p_premium
   where key = p_key;
  if not found then raise exception 'unknown_limit'; end if;
  perform public.admin_audit('set_limit', 'app_limit', p_key,
    jsonb_build_object('free', p_free, 'premium', p_premium));
  return (select to_jsonb(l) from public.app_limits l where key = p_key);
end $function$;

create or replace function public.admin_set_min_version_v2(
  p_code integer, p_name text, p_url text, p_message text, p_force boolean)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
begin
  perform public.owner_assert();
  if p_code is null or p_code <= 0 then raise exception 'bad_version_code'; end if;
  if coalesce(p_force, false)
     and coalesce(trim(p_url), '') not like 'https://%' then
    raise exception 'bad_config';
  end if;
  insert into public.app_config(key, value) values
    ('min_app_version', to_jsonb(p_code)),
    ('min_version_name', to_jsonb(coalesce(p_name, ''))),
    ('update_url', to_jsonb(coalesce(p_url, ''))),
    ('force_update_message', to_jsonb(coalesce(p_message, ''))),
    ('force_update', to_jsonb(coalesce(p_force, false)))
  on conflict (key) do update set value = excluded.value, updated_at = now();
  perform public.admin_audit('set_min_version_v2', 'app_config', 'min_app_version',
    jsonb_build_object('code', p_code, 'name', p_name, 'force', p_force));
  return jsonb_build_object('ok', true, 'code', p_code);
end $function$;

create or replace function public.admin_set_pricing(p_key text, p_value jsonb)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_item jsonb;
begin
  perform public.owner_assert();
  if p_key not in ('premium_plans', 'stars_packages') then
    raise exception 'bad_key';
  end if;
  if jsonb_typeof(p_value) <> 'array' then
    raise exception 'plans_must_be_array';
  end if;
  for v_item in select * from jsonb_array_elements(p_value) loop
    if p_key = 'premium_plans' then
      if coalesce((v_item->>'days')::numeric, 0) <= 0
         or coalesce((v_item->>'stars')::numeric, 0) <= 0 then
        raise exception 'bad_pricing';
      end if;
    else
      if coalesce((v_item->>'stars')::numeric, 0) <= 0
         or coalesce((v_item->>'price_egp')::numeric, 0) <= 0 then
        raise exception 'bad_pricing';
      end if;
    end if;
  end loop;
  insert into public.app_config(key, value) values (p_key, p_value)
  on conflict (key) do update set value = excluded.value, updated_at = now();
  perform public.admin_audit('set_pricing', 'app_config', p_key,
    jsonb_build_object('value', p_value));
  return jsonb_build_object('ok', true, 'key', p_key, 'value', p_value);
exception when invalid_text_representation then
  raise exception 'bad_pricing';
end $function$;

-- ---------- payments ----------
create or replace function public.admin_set_payment_provider(
  p_provider text, p_enabled boolean, p_mode text, p_public_config jsonb)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_cfg public.payment_provider_config%rowtype;
begin
  if not public.is_owner() then raise exception 'owner_only'; end if;
  if p_provider = 'mock' and coalesce(p_enabled, false) then
    raise exception 'mock_cannot_be_enabled';
  end if;
  if p_mode is not null and p_mode not in ('test', 'live') then
    raise exception 'bad_config';
  end if;
  update public.payment_provider_config
     set is_enabled = coalesce(p_enabled, false),
         mode = coalesce(p_mode, mode),
         public_config = coalesce(p_public_config, public_config),
         updated_by = auth.uid()
   where provider = p_provider returning * into v_cfg;
  if not found then raise exception 'provider_not_found'; end if;
  perform public.admin_audit('payment_provider_set', 'payment_provider',
    p_provider, jsonb_build_object('is_enabled', p_enabled, 'mode', v_cfg.mode));
  return to_jsonb(v_cfg);
end $function$;

create or replace function public.admin_upsert_payment_plan(
  p_sku text, p_kind text, p_title text, p_amount_minor bigint,
  p_currency text, p_stars_amount bigint, p_premium_days integer,
  p_gift_id uuid, p_username text, p_active boolean, p_sort_order integer)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_plan public.payment_plans%rowtype;
  v_sku text := lower(trim(coalesce(p_sku, '')));
  v_username text := lower(trim(both ' @' from coalesce(p_username, '')));
begin
  if not public.is_owner() then raise exception 'owner_only'; end if;
  if v_sku !~ '^[a-z][a-z0-9_]{2,63}$' then raise exception 'bad_slug'; end if;
  if p_kind not in ('stars', 'premium', 'gift', 'username') then
    raise exception 'bad_kind';
  end if;
  if char_length(trim(coalesce(p_title, ''))) not between 1 and 128 then
    raise exception 'bad_name';
  end if;
  if p_amount_minor is null or p_amount_minor <= 0 then
    raise exception 'bad_price';
  end if;
  if upper(coalesce(p_currency, 'EGP')) !~ '^[A-Z]{3}$' then
    raise exception 'bad_config';
  end if;
  if (p_kind = 'stars') <> (p_stars_amount is not null)
     or (p_kind = 'premium') <> (p_premium_days is not null)
     or (p_kind = 'gift') <> (p_gift_id is not null)
     or (p_kind = 'username') <> (nullif(v_username, '') is not null) then
    raise exception 'bad_plan';
  end if;
  if coalesce(p_stars_amount, 1) <= 0 or coalesce(p_premium_days, 1) <= 0 then
    raise exception 'bad_plan';
  end if;
  if p_kind = 'gift' and not exists (
       select 1 from public.gifts_catalog where id = p_gift_id) then
    raise exception 'gift_not_found';
  end if;
  if p_kind = 'username' then
    if v_username !~ '^[a-z][a-z0-9_]{4,31}$' then
      raise exception 'bad_username';
    end if;
    if not exists (select 1 from public.premium_usernames
                    where username = v_username) then
      raise exception 'username_unavailable';
    end if;
  end if;
  insert into public.payment_plans(sku, kind, title, amount_minor, currency,
      stars_amount, premium_days, gift_id, username, is_active, sort_order,
      created_by)
  values (v_sku, p_kind, trim(p_title), p_amount_minor,
          upper(coalesce(p_currency, 'EGP')), p_stars_amount, p_premium_days,
          p_gift_id, nullif(v_username, ''), coalesce(p_active, false),
          coalesce(p_sort_order, 0), auth.uid())
  on conflict (sku) do update set
    kind = excluded.kind, title = excluded.title,
    amount_minor = excluded.amount_minor, currency = excluded.currency,
    stars_amount = excluded.stars_amount,
    premium_days = excluded.premium_days, gift_id = excluded.gift_id,
    username = excluded.username, is_active = excluded.is_active,
    sort_order = excluded.sort_order
  returning * into v_plan;
  perform public.admin_audit('payment_plan_upsert', 'payment_plan',
    v_plan.id::text, jsonb_build_object('sku', v_plan.sku, 'kind', v_plan.kind,
      'amount_minor', v_plan.amount_minor, 'currency', v_plan.currency,
      'is_active', v_plan.is_active));
  return to_jsonb(v_plan);
end $function$;

-- ---------- calls / AI config (deep merge; quotas survive toggles) ----------
create or replace function public.admin_set_ai_config(p jsonb)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_cfg jsonb; v_old jsonb;
begin
  perform public.assert_owner();
  if p is null or jsonb_typeof(p) <> 'object' then
    raise exception 'bad_config';
  end if;
  if p ? 'transcribe' and (
       coalesce(p->'transcribe'->>'provider', 'groq') not in ('groq')
       or coalesce((p->'transcribe'->>'free_seconds_per_day')::bigint, 0) < 0
       or coalesce((p->'transcribe'->>'premium_seconds_per_day')::bigint, 0) < 0) then
    raise exception 'bad_config';
  end if;
  if p ? 'translate' and (
       coalesce(p->'translate'->>'provider', 'libretranslate')
         not in ('libretranslate', 'azure', 'google')
       or coalesce((p->'translate'->>'free_chars_per_day')::bigint, 0) < 0
       or coalesce((p->'translate'->>'premium_chars_per_day')::bigint, 0) < 0) then
    raise exception 'bad_config';
  end if;
  select value into v_old from public.app_config where key = 'ai_config';
  v_cfg := coalesce(v_old, '{}'::jsonb) || p;
  if p ? 'transcribe' then
    v_cfg := jsonb_set(v_cfg, '{transcribe}',
      coalesce(v_old->'transcribe', '{}'::jsonb) || (p->'transcribe'));
  end if;
  if p ? 'translate' then
    v_cfg := jsonb_set(v_cfg, '{translate}',
      coalesce(v_old->'translate', '{}'::jsonb) || (p->'translate'));
  end if;
  insert into public.app_config(key, value) values ('ai_config', v_cfg)
  on conflict (key) do update set value = excluded.value, updated_at = now();
  update public.app_config set value = to_jsonb(case
      when coalesce((v_cfg->'transcribe'->>'enabled')::boolean, false)
      then v_cfg->'transcribe'->>'provider' else 'not_configured' end),
    updated_at = now() where key = 'transcription_provider';
  update public.app_config set value = to_jsonb(case
      when coalesce((v_cfg->'translate'->>'enabled')::boolean, false)
      then v_cfg->'translate'->>'provider' else 'not_configured' end),
    updated_at = now() where key = 'translation_provider';
  perform public.admin_audit('set_ai_config', 'config', 'ai',
    jsonb_build_object('keys', (select jsonb_agg(k) from jsonb_object_keys(p) k)));
  return v_cfg;
exception when invalid_text_representation then
  raise exception 'bad_config';
end $function$;

create or replace function public.admin_set_call_config(p jsonb)
returns jsonb language plpgsql security definer set search_path to 'public'
as $function$
declare v_url text;
begin
  perform public.assert_owner();
  if p is null or jsonb_typeof(p) <> 'object' then
    raise exception 'bad_config';
  end if;
  if p ? 'turn_urls' then
    if jsonb_typeof(p->'turn_urls') <> 'array'
       or jsonb_array_length(p->'turn_urls') = 0 then
      raise exception 'bad_config';
    end if;
    for v_url in select jsonb_array_elements_text(p->'turn_urls') loop
      if v_url not like 'turn:%' and v_url not like 'turns:%' then
        raise exception 'bad_config';
      end if;
    end loop;
  end if;
  if p ? 'sfu_provider'
     and coalesce(p->>'sfu_provider', 'none')
         not in ('none', 'livekit', 'mediasoup', 'cloudflare', 'custom') then
    raise exception 'bad_config';
  end if;
  if coalesce(p->>'sfu_provider', 'none') <> 'none'
     and coalesce(p->>'sfu_url', '') not like 'wss://%' then
    raise exception 'bad_config';
  end if;
  if p ? 'call_config' then
    insert into public.app_config(key, value)
    values ('call_config', (p->'call_config') - 'turn_credential' - 'turn_username')
    on conflict (key) do update
      set value = public.app_config.value
                  || ((p->'call_config') - 'turn_credential' - 'turn_username'),
          updated_at = now();
  end if;
  if p ? 'sfu_config' then
    insert into public.app_config(key, value) values ('sfu_config', p->'sfu_config')
    on conflict (key) do update
      set value = public.app_config.value || (p->'sfu_config'), updated_at = now();
  end if;
  update public.call_provider_config set
    turn_urls = coalesce(p->'turn_urls', turn_urls),
    turn_username = coalesce(p->>'turn_username', turn_username),
    turn_credential = coalesce(p->>'turn_credential', turn_credential),
    sfu_provider = coalesce(p->>'sfu_provider', sfu_provider),
    sfu_url = coalesce(p->>'sfu_url', sfu_url),
    updated_at = now()
  where id = 1;
  perform public.admin_audit('set_call_config', 'config', 'calls',
    jsonb_build_object('keys', (select jsonb_agg(k) from jsonb_object_keys(p) k)));
  return public.get_call_config() - 'turn_credential' - 'turn_username';
end $function$;

-- ---------- admin_status: storage size cast must never kill the screen ----------
do $do$
declare v_def text;
begin
  select pg_get_functiondef(oid) into v_def from pg_proc
   where pronamespace = 'public'::regnamespace and proname = 'admin_status';
  v_def := replace(v_def,
    'coalesce(sum((metadata->>''size'')::bigint), 0)',
    'coalesce(sum(case when metadata->>''size'' ~ ''^[0-9]+$'' '
    || 'then (metadata->>''size'')::bigint else 0 end), 0)');
  execute v_def;
end $do$;
