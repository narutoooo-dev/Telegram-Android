-- Internal wallet (Flash Gram): server ledger ONLY. Not TON, not blockchain,
-- no external address, no deposit/withdraw. Units: nano (1 unit = 1e9 nano),
-- matching the original Wallet screen's long balance.
create table if not exists public.wallet_accounts (
  user_id uuid primary key references public.profiles(id) on delete cascade,
  balance bigint not null default 0 check (balance >= 0),
  frozen boolean not null default false,
  freeze_reason text,
  balance_visibility text not null default 'nobody'
    check (balance_visibility in ('everyone','contacts','nobody')),
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);
create table if not exists public.wallet_ledger (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  delta bigint not null,
  balance_after bigint not null check (balance_after >= 0),
  kind text not null check (kind in ('transfer_out','transfer_in','fee','admin_grant','admin_deduct')),
  counterparty_id uuid references public.profiles(id) on delete set null,
  fee bigint not null default 0 check (fee >= 0),
  idempotency_key text,
  comment text,
  chat_id uuid,
  created_at timestamptz not null default now()
);
create unique index if not exists wallet_ledger_idem
  on public.wallet_ledger(user_id, idempotency_key) where idempotency_key is not null;
create index if not exists wallet_ledger_user_time
  on public.wallet_ledger(user_id, created_at desc);
alter table public.wallet_accounts enable row level security;
alter table public.wallet_ledger enable row level security;
-- No direct table policies: all access through security-definer RPCs below.

insert into public.app_config(key, value) values ('wallet_config', jsonb_build_object(
  'enabled', true, 'premium_only', false,
  'fee_bps', 50, 'fee_min_nano', 1000000,
  'daily_limit_nano', 100000000000, 'min_transfer_nano', 1000000))
on conflict (key) do nothing;

create or replace function public.wallet_cfg() returns jsonb
language sql stable security definer set search_path = public as $$
  select coalesce((select value from public.app_config where key='wallet_config'),
    '{"enabled":true,"premium_only":false,"fee_bps":50,"fee_min_nano":1000000,"daily_limit_nano":100000000000,"min_transfer_nano":1000000}'::jsonb)
$$;

create or replace function public.wallet_ensure(p_user uuid) returns public.wallet_accounts
language plpgsql security definer set search_path = public as $$
declare r public.wallet_accounts;
begin
  insert into public.wallet_accounts(user_id) values (p_user) on conflict (user_id) do nothing;
  select * into r from public.wallet_accounts where user_id = p_user;
  return r;
end $$;

create or replace function public.wallet_me() returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid(); a public.wallet_accounts;
begin
  if me is null then raise exception 'not_authenticated'; end if;
  a := public.wallet_ensure(me);
  return jsonb_build_object('balance', a.balance, 'frozen', a.frozen,
    'freeze_reason', a.freeze_reason, 'visibility', a.balance_visibility,
    'address', 'flash:' || me::text, 'config', public.wallet_cfg(),
    'internal', true);
end $$;

create or replace function public.wallet_set_visibility(p_value text) returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid();
begin
  if me is null then raise exception 'not_authenticated'; end if;
  if p_value not in ('everyone','contacts','nobody') then raise exception 'bad_visibility'; end if;
  perform public.wallet_ensure(me);
  update public.wallet_accounts set balance_visibility = p_value, updated_at = now() where user_id = me;
  return public.wallet_me();
end $$;

-- Privacy: peer balance only when owner allows it (everyone / my contacts / nobody).
create or replace function public.wallet_peer(p_user uuid) returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid(); a public.wallet_accounts; allowed boolean := false;
begin
  if me is null then raise exception 'not_authenticated'; end if;
  a := public.wallet_ensure(p_user);
  if me = p_user or public.is_owner_or_admin() then allowed := true;
  elsif a.balance_visibility = 'everyone' then allowed := true;
  elsif a.balance_visibility = 'contacts' and exists (
    select 1 from public.contacts where owner_id = p_user and contact_id = me) then allowed := true;
  end if;
  return jsonb_build_object('user_id', p_user, 'address', 'flash:' || p_user::text,
    'visible', allowed, 'balance', case when allowed then a.balance else null end);
end $$;

create or replace function public.wallet_history(p_limit int default 50) returns jsonb
language plpgsql security definer set search_path = public as $$
declare me uuid := auth.uid();
begin
  if me is null then raise exception 'not_authenticated'; end if;
  return coalesce((select jsonb_agg(row_to_json(t) order by t.created_at desc) from (
    select id, delta, balance_after, kind, counterparty_id, fee, comment, chat_id, created_at
    from public.wallet_ledger where user_id = me
    order by created_at desc limit least(greatest(coalesce(p_limit,50),1),200)) t), '[]'::jsonb);
end $$;

create or replace function public.wallet_transfer(
  p_to uuid, p_amount bigint, p_idempotency text default null,
  p_comment text default null, p_chat uuid default null) returns jsonb
language plpgsql security definer set search_path = public as $$
declare
  me uuid := auth.uid(); cfg jsonb := public.wallet_cfg();
  fee bigint; total bigint; sent_today bigint;
  a_from public.wallet_accounts; a_to public.wallet_accounts;
  existing public.wallet_ledger; out_id uuid; in_id uuid;
  me_premium boolean; me_banned boolean; me_frozen boolean;
begin
  if me is null then raise exception 'not_authenticated'; end if;
  if p_to is null or p_to = me then raise exception 'bad_recipient'; end if;
  if coalesce((cfg->>'enabled')::boolean, true) = false then raise exception 'wallet_disabled'; end if;
  if p_amount is null or p_amount < coalesce((cfg->>'min_transfer_nano')::bigint, 1) then
    raise exception 'amount_too_small'; end if;
  if not exists (select 1 from public.profiles where id = p_to and deleted_at is null) then
    raise exception 'recipient_not_found'; end if;
  select is_premium, is_banned, is_frozen into me_premium, me_banned, me_frozen
    from public.profiles where id = me;
  if me_banned or me_frozen then raise exception 'account_restricted'; end if;
  if coalesce((cfg->>'premium_only')::boolean, false) and not coalesce(me_premium, false)
     and not public.is_owner_or_admin() then raise exception 'premium_only'; end if;
  if p_chat is not null and not exists (
    select 1 from public.chat_members where chat_id = p_chat and user_id = me) then
    raise exception 'not_chat_member'; end if;
  -- Idempotent replay: same key returns the original result, never double-debits.
  if p_idempotency is not null then
    select * into existing from public.wallet_ledger
      where user_id = me and idempotency_key = p_idempotency and kind = 'transfer_out';
    if found then
      return jsonb_build_object('ok', true, 'replayed', true, 'ledger_id', existing.id,
        'amount', p_amount, 'fee', existing.fee, 'balance', existing.balance_after);
    end if;
  end if;
  fee := greatest(coalesce((cfg->>'fee_min_nano')::bigint, 0),
                  (p_amount * coalesce((cfg->>'fee_bps')::bigint, 0)) / 10000);
  total := p_amount + fee;
  perform public.wallet_ensure(me); perform public.wallet_ensure(p_to);
  -- Lock both rows in stable order (deadlock-safe), then re-check under lock.
  perform 1 from public.wallet_accounts where user_id in (me, p_to) order by user_id for update;
  select * into a_from from public.wallet_accounts where user_id = me;
  select * into a_to from public.wallet_accounts where user_id = p_to;
  if a_from.frozen then raise exception 'wallet_frozen'; end if;
  if a_to.frozen then raise exception 'recipient_wallet_frozen'; end if;
  select coalesce(sum(-delta), 0) into sent_today from public.wallet_ledger
    where user_id = me and kind = 'transfer_out' and created_at >= date_trunc('day', now());
  if sent_today + p_amount > coalesce((cfg->>'daily_limit_nano')::bigint, 9223372036854775807)
     and not public.is_owner_or_admin() then raise exception 'daily_limit_exceeded'; end if;
  if a_from.balance < total then raise exception 'insufficient_balance'; end if;
  update public.wallet_accounts set balance = balance - total, updated_at = now()
    where user_id = me returning * into a_from;
  update public.wallet_accounts set balance = balance + p_amount, updated_at = now()
    where user_id = p_to returning * into a_to;
  insert into public.wallet_ledger(user_id, delta, balance_after, kind, counterparty_id, fee, idempotency_key, comment, chat_id)
    values (me, -p_amount, a_from.balance, 'transfer_out', p_to, fee, p_idempotency, p_comment, p_chat)
    returning id into out_id;
  insert into public.wallet_ledger(user_id, delta, balance_after, kind, counterparty_id, fee, idempotency_key, comment, chat_id)
    values (p_to, p_amount, a_to.balance, 'transfer_in', me, 0,
            case when p_idempotency is null then null else p_idempotency || ':in' end, p_comment, p_chat)
    returning id into in_id;
  if fee > 0 then
    insert into public.wallet_ledger(user_id, delta, balance_after, kind, counterparty_id, fee, idempotency_key, comment)
      values (me, -fee, a_from.balance, 'fee', p_to, fee,
              case when p_idempotency is null then null else p_idempotency || ':fee' end, p_comment);
  end if;
  return jsonb_build_object('ok', true, 'replayed', false, 'ledger_id', out_id,
    'amount', p_amount, 'fee', fee, 'balance', a_from.balance,
    'recipient_balance_visible', false);
end $$;

-- Admin (separate Admin app calls these; every action audited).
create or replace function public.admin_wallet_config(
  p_enabled boolean, p_premium_only boolean, p_fee_bps int,
  p_fee_min_nano bigint, p_daily_limit_nano bigint, p_min_transfer_nano bigint) returns jsonb
language plpgsql security definer set search_path = public as $$
declare v jsonb;
begin
  perform public.admin_assert();
  if p_fee_bps < 0 or p_fee_bps > 5000 or p_fee_min_nano < 0
     or p_daily_limit_nano < 0 or p_min_transfer_nano < 0 then raise exception 'bad_config'; end if;
  v := jsonb_build_object('enabled', p_enabled, 'premium_only', p_premium_only,
    'fee_bps', p_fee_bps, 'fee_min_nano', p_fee_min_nano,
    'daily_limit_nano', p_daily_limit_nano, 'min_transfer_nano', p_min_transfer_nano);
  insert into public.app_config(key, value) values ('wallet_config', v)
    on conflict (key) do update set value = excluded.value, updated_at = now();
  perform public.admin_audit('wallet_config', 'wallet', 'config', v);
  return v;
end $$;

create or replace function public.admin_wallet_adjust(
  p_user uuid, p_amount bigint, p_note text default null, p_idempotency text default null) returns jsonb
language plpgsql security definer set search_path = public as $$
declare a public.wallet_accounts; existing public.wallet_ledger;
begin
  perform public.admin_assert();
  if p_amount = 0 then raise exception 'bad_amount'; end if;
  if p_idempotency is not null then
    select * into existing from public.wallet_ledger
      where user_id = p_user and idempotency_key = p_idempotency;
    if found then return jsonb_build_object('ok', true, 'replayed', true, 'balance', existing.balance_after); end if;
  end if;
  perform public.wallet_ensure(p_user);
  select * into a from public.wallet_accounts where user_id = p_user for update;
  if a.balance + p_amount < 0 then raise exception 'insufficient_balance'; end if;
  update public.wallet_accounts set balance = balance + p_amount, updated_at = now()
    where user_id = p_user returning * into a;
  insert into public.wallet_ledger(user_id, delta, balance_after, kind, counterparty_id, idempotency_key, comment)
    values (p_user, p_amount, a.balance,
            case when p_amount > 0 then 'admin_grant' else 'admin_deduct' end,
            auth.uid(), p_idempotency, p_note);
  perform public.admin_audit('wallet_adjust', 'user', p_user::text,
    jsonb_build_object('amount', p_amount, 'note', p_note, 'balance', a.balance));
  return jsonb_build_object('ok', true, 'replayed', false, 'balance', a.balance);
end $$;

create or replace function public.admin_wallet_freeze(
  p_user uuid, p_frozen boolean, p_reason text default null) returns jsonb
language plpgsql security definer set search_path = public as $$
declare a public.wallet_accounts;
begin
  perform public.admin_assert();
  perform public.wallet_ensure(p_user);
  update public.wallet_accounts set frozen = p_frozen,
    freeze_reason = case when p_frozen then p_reason else null end, updated_at = now()
    where user_id = p_user returning * into a;
  perform public.admin_audit(case when p_frozen then 'wallet_freeze' else 'wallet_unfreeze' end,
    'user', p_user::text, jsonb_build_object('reason', p_reason));
  return jsonb_build_object('ok', true, 'frozen', a.frozen, 'balance', a.balance);
end $$;

create or replace function public.admin_wallet_overview() returns jsonb
language plpgsql security definer set search_path = public as $$
begin
  perform public.admin_assert();
  return jsonb_build_object('config', public.wallet_cfg(),
    'accounts', (select count(*) from public.wallet_accounts),
    'frozen', (select count(*) from public.wallet_accounts where frozen),
    'total_balance', (select coalesce(sum(balance),0) from public.wallet_accounts),
    'fees_collected', (select coalesce(sum(-delta),0) from public.wallet_ledger where kind='fee'),
    'transfers', (select count(*) from public.wallet_ledger where kind='transfer_out'),
    'recent', coalesce((select jsonb_agg(row_to_json(t) order by t.created_at desc) from (
      select id, user_id, delta, kind, counterparty_id, fee, comment, created_at
      from public.wallet_ledger order by created_at desc limit 50) t), '[]'::jsonb));
end $$;

revoke all on function public.wallet_cfg(), public.wallet_ensure(uuid) from public, anon, authenticated;
grant execute on function public.wallet_me(), public.wallet_set_visibility(text),
  public.wallet_peer(uuid), public.wallet_history(int),
  public.wallet_transfer(uuid,bigint,text,text,uuid),
  public.admin_wallet_config(boolean,boolean,int,bigint,bigint,bigint),
  public.admin_wallet_adjust(uuid,bigint,text,text),
  public.admin_wallet_freeze(uuid,boolean,text), public.admin_wallet_overview()
  to authenticated;
