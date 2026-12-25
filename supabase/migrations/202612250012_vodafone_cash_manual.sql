-- Vodafone Cash manual payment system.
-- Wallet number lives ONLY in payment_provider_config.public_config
-- (owner-set from Admin, never in code/memory/reports). Buyer sees it
-- at checkout; proof goes to a private bucket readable by owner only;
-- order waits pending_review until Admin approves/rejects with reason;
-- activation + realtime + official-bot notification on approval;
-- every step lands in payment_order_events (full audit).

alter table public.payment_orders
  add column if not exists manual_txn_id text,
  add column if not exists proof_bucket text,
  add column if not exists proof_path text,
  add column if not exists proof_mime text,
  add column if not exists proof_submitted_at timestamptz,
  add column if not exists review_note text,
  add column if not exists reviewed_by uuid,
  add column if not exists reviewed_at timestamptz;

alter table public.payment_orders
  drop constraint if exists payment_orders_status_check;
alter table public.payment_orders
  add constraint payment_orders_status_check check (status = any (array[
    'pending','awaiting_payment','pending_review','paid','activated',
    'activation_failed','failed','cancelled','expired','refunded',
    'chargeback']));

-- One transfer reference can settle at most one live order.
create unique index if not exists payment_orders_manual_txn_unique
  on public.payment_orders (manual_txn_id)
  where manual_txn_id is not null
    and status not in ('failed','cancelled','expired','refunded');

create table if not exists public.payment_order_events (
  id uuid primary key default gen_random_uuid(),
  order_id uuid not null references public.payment_orders(id) on delete cascade,
  actor_id uuid,
  event text not null,
  details jsonb not null default '{}'::jsonb,
  created_at timestamptz not null default now()
);
alter table public.payment_order_events enable row level security;
drop policy if exists payment_order_events_owner_read
  on public.payment_order_events;
create policy payment_order_events_owner_read
  on public.payment_order_events for select to authenticated
  using (public.is_owner());

insert into storage.buckets (id, name, public)
values ('payment-proofs', 'payment-proofs', false)
on conflict (id) do update set public = false;

drop policy if exists payment_proofs_insert_own on storage.objects;
create policy payment_proofs_insert_own on storage.objects
  for insert to authenticated
  with check (bucket_id = 'payment-proofs'
    and (storage.foldername(name))[1] = auth.uid()::text);
drop policy if exists payment_proofs_read_owner on storage.objects;
create policy payment_proofs_read_owner on storage.objects
  for select to authenticated
  using (bucket_id = 'payment-proofs' and public.is_owner());

create or replace function public.flash_payment_event(
  p_order uuid, p_event text, p_details jsonb default '{}'::jsonb)
returns void language sql security definer set search_path = public as $$
  insert into public.payment_order_events(order_id, actor_id, event, details)
  values (p_order, auth.uid(), p_event, coalesce(p_details, '{}'::jsonb));
$$;
revoke all on function public.flash_payment_event(uuid, text, jsonb)
  from public, anon, authenticated;

create or replace function public.flash_notify_payment(p_user uuid, p_text text)
returns void language plpgsql security definer set search_path = public as $$
declare v_chat uuid; v_bot uuid;
begin
  begin
    v_chat := public.flash_official_chat(p_user);
    select id into v_bot from public.bots where username = 'flashmessenger';
    if v_chat is null or v_bot is null then return; end if;
    insert into public.messages(chat_id, sender_id, sender_bot_id, text,
                                kind, media, entities)
    values (v_chat, null, v_bot, p_text, 'text', '{}'::jsonb, '[]'::jsonb);
  exception when others then
    null; -- notification must never roll back a payment decision
  end;
end $$;
revoke all on function public.flash_notify_payment(uuid, text)
  from public, anon, authenticated;

-- Owner sets/changes the wallet from Admin only. Audit stores a mask,
-- never the number itself.
create or replace function public.admin_set_manual_wallet(
  p_wallet_number text, p_wallet_name text, p_instructions text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_number text := regexp_replace(coalesce(p_wallet_number, ''),
                                         '[^0-9]', '', 'g');
begin
  if not public.is_owner() then raise exception 'owner_only'; end if;
  if v_number !~ '^01[0125][0-9]{8}$' then
    raise exception 'wallet_number_invalid';
  end if;
  update public.payment_provider_config
     set public_config = coalesce(public_config, '{}'::jsonb)
           || jsonb_build_object(
                'wallet_number', v_number,
                'wallet_name', coalesce(trim(p_wallet_name), ''),
                'instructions', coalesce(trim(p_instructions), '')),
         updated_by = auth.uid()
   where provider = 'manual';
  if not found then raise exception 'provider_not_found'; end if;
  perform public.admin_audit('manual_wallet_set', 'payment_provider',
    'manual', jsonb_build_object('wallet_masked',
      '01*******' || right(v_number, 2)));
  return jsonb_build_object('wallet_set', true,
    'wallet_masked', '01*******' || right(v_number, 2));
end $$;

-- Manual checkout is configured only once the wallet is set.
create or replace function public.payment_status()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_provider text; v_wallet text;
begin
  select provider, public_config->>'wallet_number'
    into v_provider, v_wallet
    from public.payment_provider_config
   where is_enabled and provider in ('kashier','manual')
   order by case provider when 'kashier' then 0 else 1 end limit 1;
  return jsonb_build_object(
    'configured', v_provider is not null
      and (v_provider <> 'manual'
           or coalesce(v_wallet, '') ~ '^01[0125][0-9]{8}$')
      and exists (select 1 from public.payment_plans where is_active),
    'provider', v_provider,
    'wallet_set', coalesce(v_wallet, '') ~ '^01[0125][0-9]{8}$',
    'reason', case
      when v_provider is null then 'not_configured'
      when v_provider = 'manual'
           and coalesce(v_wallet, '') !~ '^01[0125][0-9]{8}$'
        then 'wallet_not_set'
      else 'ok' end);
end $$;

create or replace function public.submit_manual_payment_proof(
  p_order uuid, p_txn_id text, p_proof_path text, p_proof_mime text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_order public.payment_orders%rowtype;
  v_txn text := nullif(trim(coalesce(p_txn_id, '')), '');
  v_path text := nullif(trim(coalesce(p_proof_path, '')), '');
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  select * into v_order from public.payment_orders
   where id = p_order for update;
  if not found or v_order.user_id <> auth.uid() then
    raise exception 'order_not_found';
  end if;
  if v_order.provider <> 'manual' then raise exception 'not_manual_order'; end if;
  if v_order.status not in ('pending','awaiting_payment','pending_review') then
    raise exception 'order_not_payable';
  end if;
  if v_order.expires_at is not null and v_order.expires_at < now()
     and v_order.status <> 'pending_review' then
    raise exception 'order_expired';
  end if;
  if v_txn is null and v_path is null then
    raise exception 'proof_required';
  end if;
  if v_txn is not null and char_length(v_txn) > 64 then
    raise exception 'txn_id_invalid';
  end if;
  if v_path is not null
     and split_part(v_path, '/', 1) <> auth.uid()::text then
    raise exception 'proof_path_invalid';
  end if;
  begin
    update public.payment_orders
       set status = 'pending_review',
           manual_txn_id = coalesce(v_txn, manual_txn_id),
           proof_bucket = case when v_path is not null
                               then 'payment-proofs' else proof_bucket end,
           proof_path = coalesce(v_path, proof_path),
           proof_mime = coalesce(nullif(trim(coalesce(p_proof_mime,'')), ''),
                                 proof_mime),
           proof_submitted_at = now()
     where id = p_order returning * into v_order;
  exception when unique_violation then
    raise exception 'txn_id_already_used';
  end;
  perform public.flash_payment_event(p_order, 'proof_submitted',
    jsonb_build_object('has_txn_id', v_txn is not null,
                       'has_proof', v_path is not null));
  return jsonb_build_object('order_id', p_order,
                            'status', 'pending_review');
end $$;

create or replace function public.admin_confirm_manual_payment(
  p_order uuid, p_note text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_order public.payment_orders%rowtype; v_result jsonb;
begin
  if not public.is_owner() then raise exception 'owner_only'; end if;
  select * into v_order from public.payment_orders
   where id = p_order for update;
  if not found then raise exception 'order_not_found'; end if;
  if v_order.provider <> 'manual' then raise exception 'not_manual_order'; end if;
  if v_order.status = 'activated' then
    return jsonb_build_object('already_activated', true, 'order_id', p_order);
  end if;
  if v_order.status not in ('pending','awaiting_payment','pending_review') then
    raise exception 'order_not_payable';
  end if;
  insert into public.payment_webhook_events(
    provider, event_id, event_type, order_id, provider_order_id,
    signature_verified, processing_status, payload, processed_at)
  values ('manual', 'manual-confirm-' || p_order::text, 'paid', p_order,
          p_order::text, true, 'processed',
          jsonb_build_object('confirmed_by', auth.uid(),
                             'note', coalesce(p_note, '')), now())
  on conflict (provider, event_id) do nothing;
  update public.payment_orders
     set status = 'paid', paid_at = now(),
         review_note = nullif(trim(coalesce(p_note, '')), ''),
         reviewed_by = auth.uid(), reviewed_at = now()
   where id = p_order;
  v_result := public.payment_activate_order(p_order);
  perform public.flash_payment_event(p_order, 'approved',
    jsonb_build_object('note', coalesce(p_note, ''),
                       'amount_minor', v_order.amount_minor));
  perform public.admin_audit('payment_manual_confirm', 'payment_order',
    p_order::text, jsonb_build_object('note', coalesce(p_note, ''),
                                      'amount_minor', v_order.amount_minor));
  perform public.flash_notify_payment(v_order.user_id,
    'تم اعتماد دفعتك وتفعيل طلبك بنجاح. شكرًا لك!');
  return v_result;
end $$;

create or replace function public.admin_reject_manual_payment(
  p_order uuid, p_note text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_order public.payment_orders%rowtype;
  v_reason text := trim(coalesce(p_note, ''));
begin
  if not public.is_owner() then raise exception 'owner_only'; end if;
  if char_length(v_reason) < 3 then raise exception 'reason_required'; end if;
  select * into v_order from public.payment_orders
   where id = p_order for update;
  if not found then raise exception 'order_not_found'; end if;
  if v_order.provider <> 'manual' then raise exception 'not_manual_order'; end if;
  if v_order.status not in ('pending','awaiting_payment','pending_review') then
    raise exception 'order_not_payable';
  end if;
  update public.payment_orders
     set status = 'failed', failure_reason = v_reason,
         review_note = v_reason,
         reviewed_by = auth.uid(), reviewed_at = now()
   where id = p_order;
  perform public.flash_payment_event(p_order, 'rejected',
    jsonb_build_object('reason', v_reason));
  perform public.admin_audit('payment_manual_reject', 'payment_order',
    p_order::text, jsonb_build_object('note', v_reason));
  perform public.flash_notify_payment(v_order.user_id,
    'تعذّر اعتماد دفعتك. السبب: ' || v_reason
    || ' يمكنك إنشاء طلب جديد بعد مراجعة بيانات التحويل.');
  return jsonb_build_object('rejected', true, 'order_id', p_order);
end $$;

-- Overview: buyer identity + proof/review fields for Admin review.
create or replace function public.admin_payment_overview()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
begin
  if not public.is_owner() then raise exception 'owner_only'; end if;
  return jsonb_build_object(
    'providers', coalesce((select jsonb_agg(to_jsonb(c) order by c.provider)
      from public.payment_provider_config c), '[]'::jsonb),
    'plans', coalesce((select jsonb_agg(to_jsonb(p)
        order by p.kind, p.sort_order, p.amount_minor)
      from public.payment_plans p), '[]'::jsonb),
    'recent_orders', coalesce((select jsonb_agg(x order by x->>'created_at' desc)
      from (select to_jsonb(o) || jsonb_build_object(
                     'buyer_username', pr.username,
                     'buyer_name', pr.display_name) as x
              from public.payment_orders o
              left join public.profiles pr on pr.id = o.user_id
             order by o.created_at desc limit 50) s), '[]'::jsonb),
    'status', public.payment_status());
end $$;

revoke all on function public.admin_set_manual_wallet(text, text, text)
  from public, anon;
revoke all on function public.submit_manual_payment_proof(uuid, text, text, text)
  from public, anon;
grant execute on function public.admin_set_manual_wallet(text, text, text)
  to authenticated;
grant execute on function public.submit_manual_payment_proof(uuid, text, text, text)
  to authenticated;

CREATE OR REPLACE FUNCTION public.create_payment_order(p_plan uuid, p_provider text, p_recipient uuid, p_idempotency_key text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
declare
  v_plan public.payment_plans%rowtype;
  v_order public.payment_orders%rowtype;
  v_recipient uuid := coalesce(p_recipient, auth.uid());
begin
  if auth.uid() is null then raise exception 'auth_required'; end if;
  if exists (select 1 from public.profiles where id = auth.uid() and is_banned) then
    raise exception 'banned';
  end if;
  select * into v_order from public.payment_orders
   where idempotency_key = p_idempotency_key;
  if found then
    if v_order.user_id <> auth.uid() then raise exception 'idempotency_conflict'; end if;
    return to_jsonb(v_order) || jsonb_build_object('duplicate', true);
  end if;
  if p_provider not in ('kashier','manual') then
    raise exception 'provider_unavailable';
  end if;
  if not exists (select 1 from public.payment_provider_config
                  where provider = p_provider and is_enabled) then
    raise exception 'not_configured';
  end if;
  if p_provider = 'manual' and not exists (
      select 1 from public.payment_provider_config
       where provider = 'manual'
         and coalesce(public_config->>'wallet_number', '')
             ~ '^01[0125][0-9]{8}$') then
    raise exception 'wallet_not_set';
  end if;
  select * into v_plan from public.payment_plans
   where id = p_plan and is_active;
  if not found then raise exception 'plan_unavailable'; end if;
  if not exists (select 1 from public.profiles where id = v_recipient) then
    raise exception 'recipient_invalid';
  end if;
  if v_plan.kind = 'username' then
    if v_recipient <> auth.uid() then raise exception 'recipient_invalid'; end if;
    if not exists (select 1 from public.premium_usernames
                    where username = v_plan.username and status = 'available') then
      raise exception 'username_unavailable';
    end if;
    if exists (select 1 from public.payment_orders
                where kind = 'username' and status in ('pending','awaiting_payment')
                  and entitlement->>'username' = v_plan.username
                  and expires_at > now()) then
      raise exception 'username_reserved_by_pending_order';
    end if;
  end if;
  if v_plan.kind = 'gift' and not exists (
      select 1 from public.gifts_catalog g where g.id = v_plan.gift_id
        and g.is_active
        and (g.supply_total is null or g.supply_minted < g.supply_total)) then
    raise exception 'gift_unavailable';
  end if;
  insert into public.payment_orders(
    user_id, recipient_id, plan_id, kind, sku, amount_minor, currency,
    provider, status, entitlement, idempotency_key, expires_at)
  values (
    auth.uid(), v_recipient, v_plan.id, v_plan.kind, v_plan.sku,
    v_plan.amount_minor, v_plan.currency, p_provider, 'awaiting_payment',
    jsonb_build_object('stars_amount', v_plan.stars_amount,
                       'premium_days', v_plan.premium_days,
                       'gift_id', v_plan.gift_id,
                       'username', v_plan.username),
    p_idempotency_key,
    now() + case when p_provider = 'manual'
                 then interval '7 days' else interval '1 hour' end)
  returning * into v_order;
  perform public.flash_payment_event(v_order.id, 'created',
    jsonb_build_object('provider', p_provider, 'kind', v_plan.kind,
                       'amount_minor', v_plan.amount_minor));
  return to_jsonb(v_order) || jsonb_build_object(
    'manual_instructions', case when p_provider = 'manual' then
      (select public_config->>'instructions' from public.payment_provider_config
        where provider = 'manual') end,
    'wallet_number', case when p_provider = 'manual' then
      (select public_config->>'wallet_number' from public.payment_provider_config
        where provider = 'manual') end,
    'wallet_name', case when p_provider = 'manual' then
      (select public_config->>'wallet_name' from public.payment_provider_config
        where provider = 'manual') end);
end $function$

