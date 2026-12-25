-- Crafted gifts + craft system (2026-12-25, Naruto request).
-- Original screens only: payments.craftStarGift / getCraftStarGifts in the
-- upstream client, wired to our server. Inputs are unique (serial) gifts of
-- one source collection, 1..4 of them; each contributes
-- craft_chance_permille to the success chance (sum, capped at 1000 = 100%).
-- Failure consumes the inputs (original behaviour, stated in the original
-- craft sheet). Success mints a crafted collectible of the result gift with
-- a weighted model/backdrop/pattern, its own serial, owner and value.
-- Everything is one transaction with row locks + idempotency: no duplicate
-- mint, no lost-but-unrecorded input, replay returns the same outcome.

alter table public.gifts_catalog
  add column if not exists is_craft_only boolean not null default false,
  add column if not exists craft_chance_permille int not null default 0
    check (craft_chance_permille between 0 and 1000);

alter table public.gift_ownership
  add column if not exists is_crafted boolean not null default false,
  add column if not exists craft_model_id uuid,
  add column if not exists craft_recipe_id uuid,
  add column if not exists crafted_at timestamptz,
  add column if not exists can_craft_at timestamptz,
  add column if not exists craft_chance_permille int,
  add column if not exists value_stars bigint;

alter table public.gift_ownership
  drop constraint if exists gift_ownership_acquired_via_check;
alter table public.gift_ownership
  add constraint gift_ownership_acquired_via_check check (
    acquired_via = any (array['purchase','gift','auction','admin_grant',
                              'resale','craft']));

create table if not exists public.gift_craft_recipes (
  id uuid primary key default gen_random_uuid(),
  source_gift_id uuid not null references public.gifts_catalog(id) on delete restrict,
  result_gift_id uuid not null references public.gifts_catalog(id) on delete restrict,
  chance_permille_per_input int not null default 250
    check (chance_permille_per_input between 1 and 1000),
  min_inputs int not null default 1 check (min_inputs between 1 and 4),
  max_inputs int not null default 4 check (max_inputs between 1 and 4),
  cooldown_seconds int not null default 0 check (cooldown_seconds >= 0),
  is_active boolean not null default true,
  starts_at timestamptz,
  ends_at timestamptz,
  created_by uuid references public.profiles(id) on delete set null,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now(),
  check (max_inputs >= min_inputs),
  check (ends_at is null or starts_at is null or ends_at > starts_at)
);
-- One active recipe per source collection.
create unique index if not exists gift_craft_recipes_active_source
  on public.gift_craft_recipes(source_gift_id) where is_active;

create table if not exists public.gift_craft_models (
  id uuid primary key default gen_random_uuid(),
  recipe_id uuid not null references public.gift_craft_recipes(id) on delete cascade,
  name text not null check (char_length(name) between 1 and 128),
  rarity text not null default 'rare'
    check (rarity = any (array['uncommon','rare','epic','legendary'])),
  weight_permille int not null default 250 check (weight_permille between 1 and 1000),
  backdrop jsonb not null default '{}'::jsonb,
  pattern_name text,
  animation_url text,
  preview_url text,
  is_active boolean not null default true,
  created_at timestamptz not null default now(),
  updated_at timestamptz not null default now()
);

alter table public.gift_ownership
  drop constraint if exists gift_ownership_craft_model_fk;
alter table public.gift_ownership
  add constraint gift_ownership_craft_model_fk
  foreign key (craft_model_id) references public.gift_craft_models(id)
  on delete set null;
alter table public.gift_ownership
  drop constraint if exists gift_ownership_craft_recipe_fk;
alter table public.gift_ownership
  add constraint gift_ownership_craft_recipe_fk
  foreign key (craft_recipe_id) references public.gift_craft_recipes(id)
  on delete set null;

create table if not exists public.gift_craft_attempts (
  id uuid primary key default gen_random_uuid(),
  user_id uuid not null references public.profiles(id) on delete cascade,
  recipe_id uuid not null references public.gift_craft_recipes(id) on delete restrict,
  input_ownership_ids uuid[] not null,
  chance_permille int not null check (chance_permille between 0 and 1000),
  roll_permille int not null check (roll_permille between 0 and 999),
  success boolean not null,
  result_ownership_id uuid references public.gift_ownership(id) on delete set null,
  idempotency_key text not null unique
    check (char_length(idempotency_key) between 8 and 128),
  created_at timestamptz not null default now()
);

alter table public.gift_craft_recipes enable row level security;
alter table public.gift_craft_models enable row level security;
alter table public.gift_craft_attempts enable row level security;

drop policy if exists gift_craft_recipes_read on public.gift_craft_recipes;
create policy gift_craft_recipes_read on public.gift_craft_recipes
  for select using (is_active or public.is_owner_or_admin());
drop policy if exists gift_craft_models_read on public.gift_craft_models;
create policy gift_craft_models_read on public.gift_craft_models
  for select using (is_active or public.is_owner_or_admin());
drop policy if exists gift_craft_attempts_read on public.gift_craft_attempts;
create policy gift_craft_attempts_read on public.gift_craft_attempts
  for select using (user_id = auth.uid() or public.is_owner_or_admin());

-- Craft-only result gifts are readable (profile/detail joins) but never
-- listed for sale: the store filters is_active, and buy checks it too.
drop policy if exists gifts_catalog_read on public.gifts_catalog;
create policy gifts_catalog_read on public.gifts_catalog
  for select using (is_active or is_craft_only or public.is_owner_or_admin());

-- Keep can_craft_at / chance snapshot truthful when a copy becomes a
-- collectible (upgrade, admin grant with serial, resale keeps its row).
create or replace function public.flash_gift_craft_stamp()
returns trigger language plpgsql security definer set search_path = public as $$
declare v_recipe public.gift_craft_recipes%rowtype;
begin
  if new.serial_number is not null and not new.is_crafted
     and new.status = 'owned' then
    select * into v_recipe from public.gift_craft_recipes
     where source_gift_id = new.gift_id and is_active
       and (starts_at is null or starts_at <= now())
       and (ends_at is null or ends_at > now());
    if found then
      new.craft_chance_permille := v_recipe.chance_permille_per_input;
      if new.can_craft_at is null then
        new.can_craft_at := coalesce(new.upgraded_at, now())
          + make_interval(secs => v_recipe.cooldown_seconds);
      end if;
    end if;
  end if;
  if new.is_crafted then
    new.can_craft_at := null;
    new.craft_chance_permille := null;
  end if;
  return new;
end $$;
drop trigger if exists gift_ownership_craft_stamp on public.gift_ownership;
create trigger gift_ownership_craft_stamp
  before insert or update of serial_number, status, is_crafted
  on public.gift_ownership
  for each row execute function public.flash_gift_craft_stamp();

-- Eligible inputs for the original craft picker (getCraftStarGifts).
create or replace function public.flash_craft_gifts(p_gift_id uuid)
returns jsonb language plpgsql stable security definer
set search_path = public as $$
declare v_uid uuid := auth.uid();
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  return coalesce((
    select jsonb_agg(to_jsonb(o)
             || jsonb_build_object('gifts_catalog', to_jsonb(g))
             order by o.created_at desc)
      from public.gift_ownership o
      join public.gifts_catalog g on g.id = o.gift_id
      join public.gift_craft_recipes r
        on r.source_gift_id = o.gift_id and r.is_active
       and (r.starts_at is null or r.starts_at <= now())
       and (r.ends_at is null or r.ends_at > now())
     where o.gift_id = p_gift_id
       and o.owner_id = v_uid
       and o.status = 'owned'
       and o.serial_number is not null
       and not o.is_crafted
       and o.resale_stars is null
       and (o.can_craft_at is null or o.can_craft_at <= now())
  ), '[]'::jsonb);
end $$;

-- The craft itself. One transaction: lock inputs in id order, validate,
-- roll once, consume inputs, mint result on success, record the attempt.
-- Replay with the same idempotency key returns the recorded outcome.
create or replace function public.craft_gift(
  p_ownership_ids uuid[], p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_uid uuid := auth.uid();
  v_attempt public.gift_craft_attempts%rowtype;
  v_recipe public.gift_craft_recipes%rowtype;
  v_result_gift public.gifts_catalog%rowtype;
  v_model public.gift_craft_models%rowtype;
  v_count int; v_chance int; v_roll int; v_success boolean;
  v_serial int; v_result_id uuid; v_chat uuid; v_msg uuid;
  v_total_weight int; v_pick int; v_bad int;
begin
  if v_uid is null then raise exception 'auth_required'; end if;
  if p_idempotency_key is null
     or char_length(p_idempotency_key) not between 8 and 128 then
    raise exception 'bad_idempotency_key';
  end if;
  select * into v_attempt from public.gift_craft_attempts
   where idempotency_key = p_idempotency_key;
  if found then
    if v_attempt.user_id <> v_uid then raise exception 'not_owner'; end if;
    return jsonb_build_object('ok', true, 'duplicate', true,
      'success', v_attempt.success,
      'chance_permille', v_attempt.chance_permille,
      'ownership_id', v_attempt.result_ownership_id,
      'attempt_id', v_attempt.id);
  end if;
  v_count := coalesce(array_length(p_ownership_ids, 1), 0);
  if v_count < 1 or v_count > 4 then raise exception 'craft_bad_count'; end if;
  if (select count(distinct x) from unnest(p_ownership_ids) x) <> v_count then
    raise exception 'craft_duplicate_input';
  end if;
  -- Lock every input row first (stable order = no deadlock, no double use).
  perform 1 from public.gift_ownership
   where id = any(p_ownership_ids) order by id for update;
  select count(*) into v_bad from public.gift_ownership o
   where o.id = any(p_ownership_ids)
     and (o.owner_id is distinct from v_uid or o.status <> 'owned'
          or o.serial_number is null or o.is_crafted
          or o.resale_stars is not null
          or (o.can_craft_at is not null and o.can_craft_at > now()));
  if v_bad > 0
     or (select count(*) from public.gift_ownership
          where id = any(p_ownership_ids)) <> v_count then
    raise exception 'craft_input_unavailable';
  end if;
  if (select count(distinct gift_id) from public.gift_ownership
       where id = any(p_ownership_ids)) <> 1 then
    raise exception 'craft_mixed_collections';
  end if;
  select r.* into v_recipe from public.gift_craft_recipes r
   where r.source_gift_id = (select gift_id from public.gift_ownership
                              where id = p_ownership_ids[1])
     and r.is_active
     and (r.starts_at is null or r.starts_at <= now())
     and (r.ends_at is null or r.ends_at > now())
   for update;
  if not found then raise exception 'craft_unavailable'; end if;
  if v_count < v_recipe.min_inputs or v_count > v_recipe.max_inputs then
    raise exception 'craft_bad_count';
  end if;
  select * into v_result_gift from public.gifts_catalog
   where id = v_recipe.result_gift_id for update;
  if v_result_gift.supply_total is not null
     and v_result_gift.supply_minted >= v_result_gift.supply_total then
    raise exception 'craft_sold_out';
  end if;
  v_chance := least(1000, v_count * v_recipe.chance_permille_per_input);
  v_roll := floor(random() * 1000)::int;
  v_success := v_roll < v_chance;
  perform set_config('flash.gift_transfer', '1', true);
  -- Inputs are consumed either way (original rule, shown in the sheet).
  update public.gift_ownership
     set status = 'burned', resale_stars = null, listed_at = null,
         pinned_to_top = false, pinned_order = null, can_craft_at = null
   where id = any(p_ownership_ids);
  if v_success then
    select coalesce(max(serial_number), 0) + 1 into v_serial
      from public.gift_ownership where gift_id = v_result_gift.id;
    select coalesce(sum(weight_permille), 0) into v_total_weight
      from public.gift_craft_models
     where recipe_id = v_recipe.id and is_active;
    if v_total_weight > 0 then
      v_pick := floor(random() * v_total_weight)::int;
      select m.* into v_model from (
        select m.*, sum(m.weight_permille) over (order by m.created_at, m.id)
                 as upto
          from public.gift_craft_models m
         where m.recipe_id = v_recipe.id and m.is_active) m
       where v_pick < m.upto order by m.upto limit 1;
    end if;
    insert into public.gift_ownership(
      gift_id, owner_id, serial_number, status, acquired_via,
      acquired_from, is_displayed, upgraded_at, is_crafted,
      craft_model_id, craft_recipe_id, crafted_at, value_stars)
    values (v_result_gift.id, v_uid, v_serial, 'owned', 'craft',
            v_uid, true, now(), true,
            v_model.id, v_recipe.id, now(), v_result_gift.stars_price)
    returning id into v_result_id;
    update public.gifts_catalog
       set supply_minted = supply_minted + 1, updated_at = now()
     where id = v_result_gift.id;
    v_chat := public.gift_direct_chat(v_uid);
    v_msg := public.gift_service_message(v_chat, v_uid, v_result_id,
      'unique', jsonb_build_object('craft', true,
        'model_name', v_model.name, 'model_rarity', v_model.rarity));
  end if;
  insert into public.gift_craft_attempts(
    user_id, recipe_id, input_ownership_ids, chance_permille,
    roll_permille, success, result_ownership_id, idempotency_key)
  values (v_uid, v_recipe.id, p_ownership_ids, v_chance, v_roll,
          v_success, v_result_id, p_idempotency_key)
  returning * into v_attempt;
  return jsonb_build_object('ok', true, 'duplicate', false,
    'success', v_success, 'chance_permille', v_chance,
    'ownership_id', v_result_id, 'serial_number', v_serial,
    'model_name', v_model.name, 'model_rarity', v_model.rarity,
    'message_id', v_msg, 'chat_id', v_chat, 'attempt_id', v_attempt.id);
end $$;

-- ---------- Admin control ----------
create or replace function public.admin_upsert_craft_recipe(
  p_source uuid, p_result uuid, p_chance_permille int,
  p_min_inputs int, p_max_inputs int, p_cooldown_seconds int,
  p_active boolean)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_recipe public.gift_craft_recipes%rowtype;
begin
  if not public.is_owner_or_admin() then raise exception 'not_admin'; end if;
  if p_chance_permille not between 1 and 1000
     or p_min_inputs not between 1 and 4
     or p_max_inputs not between p_min_inputs and 4
     or p_cooldown_seconds < 0 then
    raise exception 'craft_bad_recipe';
  end if;
  if not exists (select 1 from public.gifts_catalog where id = p_source)
     or not exists (select 1 from public.gifts_catalog where id = p_result) then
    raise exception 'gift_not_found';
  end if;
  update public.gift_craft_recipes set is_active = false, updated_at = now()
   where source_gift_id = p_source and is_active;
  insert into public.gift_craft_recipes(
    source_gift_id, result_gift_id, chance_permille_per_input,
    min_inputs, max_inputs, cooldown_seconds, is_active, created_by)
  values (p_source, p_result, p_chance_permille, p_min_inputs,
          p_max_inputs, p_cooldown_seconds, p_active, auth.uid())
  returning * into v_recipe;
  -- Sync what the original screens read: per-copy chance on the catalog,
  -- can_craft_at on every eligible copy (or cleared when switched off).
  update public.gifts_catalog
     set craft_chance_permille = case when p_active
           then p_chance_permille else 0 end, updated_at = now()
   where id = p_source;
  perform set_config('flash.gift_transfer', '1', true);
  if p_active then
    update public.gift_ownership o
       set craft_chance_permille = p_chance_permille,
           can_craft_at = coalesce(o.upgraded_at, o.created_at)
             + make_interval(secs => p_cooldown_seconds)
     where o.gift_id = p_source and o.status = 'owned'
       and o.serial_number is not null and not o.is_crafted;
  else
    update public.gift_ownership
       set craft_chance_permille = null, can_craft_at = null
     where gift_id = p_source and not is_crafted;
  end if;
  insert into public.admin_audit_log(actor_id, action, target_type,
      target_id, details)
  values (auth.uid(), 'craft_recipe_upsert', 'gift_craft_recipe',
          v_recipe.id::text, to_jsonb(v_recipe));
  return to_jsonb(v_recipe);
end $$;

create or replace function public.admin_upsert_craft_model(
  p_recipe uuid, p_name text, p_rarity text, p_weight int,
  p_backdrop jsonb, p_pattern_name text, p_animation_url text,
  p_preview_url text, p_active boolean, p_model uuid default null)
returns jsonb language plpgsql security definer set search_path = public as $$
declare v_model public.gift_craft_models%rowtype;
begin
  if not public.is_owner_or_admin() then raise exception 'not_admin'; end if;
  if p_model is not null then
    update public.gift_craft_models set
      name = p_name, rarity = p_rarity, weight_permille = p_weight,
      backdrop = coalesce(p_backdrop, '{}'::jsonb),
      pattern_name = p_pattern_name, animation_url = p_animation_url,
      preview_url = p_preview_url, is_active = p_active,
      updated_at = now()
     where id = p_model returning * into v_model;
    if not found then raise exception 'craft_model_not_found'; end if;
  else
    insert into public.gift_craft_models(
      recipe_id, name, rarity, weight_permille, backdrop, pattern_name,
      animation_url, preview_url, is_active)
    values (p_recipe, p_name, p_rarity, p_weight,
            coalesce(p_backdrop, '{}'::jsonb), p_pattern_name,
            p_animation_url, p_preview_url, p_active)
    returning * into v_model;
  end if;
  insert into public.admin_audit_log(actor_id, action, target_type,
      target_id, details)
  values (auth.uid(), 'craft_model_upsert', 'gift_craft_model',
          v_model.id::text, to_jsonb(v_model));
  return to_jsonb(v_model);
end $$;

-- Grant a crafted copy directly (owner testing / rewards), idempotent.
create or replace function public.admin_grant_crafted(
  p_gift uuid, p_user uuid, p_idempotency_key text)
returns jsonb language plpgsql security definer set search_path = public as $$
declare
  v_gift public.gifts_catalog%rowtype; v_serial int; v_id uuid;
  v_existing uuid;
begin
  if not public.is_owner_or_admin() then raise exception 'not_admin'; end if;
  select result_ownership_id into v_existing
    from public.gift_craft_attempts
   where idempotency_key = p_idempotency_key;
  if v_existing is not null then
    return jsonb_build_object('ok', true, 'duplicate', true,
                              'ownership_id', v_existing);
  end if;
  select * into v_gift from public.gifts_catalog where id = p_gift for update;
  if not found then raise exception 'gift_not_found'; end if;
  if v_gift.supply_total is not null
     and v_gift.supply_minted >= v_gift.supply_total then
    raise exception 'sold_out';
  end if;
  select coalesce(max(serial_number), 0) + 1 into v_serial
    from public.gift_ownership where gift_id = p_gift;
  insert into public.gift_ownership(
    gift_id, owner_id, serial_number, status, acquired_via,
    acquired_from, is_displayed, upgraded_at, is_crafted, crafted_at,
    value_stars)
  values (p_gift, p_user, v_serial, 'owned', 'admin_grant', auth.uid(),
          true, now(), true, now(), v_gift.stars_price)
  returning id into v_id;
  update public.gifts_catalog set supply_minted = supply_minted + 1,
         updated_at = now() where id = p_gift;
  insert into public.admin_audit_log(actor_id, action, target_type,
      target_id, details)
  values (auth.uid(), 'crafted_grant', 'gift_ownership', v_id::text,
          jsonb_build_object('gift_id', p_gift, 'user_id', p_user,
                             'serial_number', v_serial,
                             'idempotency_key', p_idempotency_key));
  return jsonb_build_object('ok', true, 'duplicate', false,
    'ownership_id', v_id, 'serial_number', v_serial);
end $$;

create or replace function public.admin_craft_stats()
returns jsonb language plpgsql stable security definer
set search_path = public as $$
begin
  if not public.is_owner_or_admin() then raise exception 'not_admin'; end if;
  return jsonb_build_object(
    'recipes', coalesce((select jsonb_agg(to_jsonb(r) || jsonb_build_object(
        'source_name', s.name, 'source_slug', s.slug,
        'result_name', t.name, 'result_slug', t.slug,
        'result_minted', t.supply_minted, 'result_supply', t.supply_total)
        order by r.created_at desc)
      from public.gift_craft_recipes r
      join public.gifts_catalog s on s.id = r.source_gift_id
      join public.gifts_catalog t on t.id = r.result_gift_id), '[]'::jsonb),
    'models', coalesce((select jsonb_agg(to_jsonb(m)
        order by m.recipe_id, m.created_at)
      from public.gift_craft_models m), '[]'::jsonb),
    'attempts_total', (select count(*) from public.gift_craft_attempts),
    'attempts_success', (select count(*) from public.gift_craft_attempts
                          where success),
    'crafted_owned', (select count(*) from public.gift_ownership
                       where is_crafted and status = 'owned'),
    'recent_attempts', coalesce((select jsonb_agg(to_jsonb(a)
        order by a.created_at desc)
      from (select * from public.gift_craft_attempts
             order by created_at desc limit 20) a), '[]'::jsonb));
end $$;

grant execute on function public.craft_gift(uuid[], text) to authenticated;
grant execute on function public.flash_craft_gifts(uuid) to authenticated;
grant execute on function public.admin_upsert_craft_recipe(
  uuid, uuid, int, int, int, int, boolean) to authenticated;
grant execute on function public.admin_upsert_craft_model(
  uuid, text, text, int, jsonb, text, text, text, boolean, uuid)
  to authenticated;
grant execute on function public.admin_grant_crafted(uuid, uuid, text)
  to authenticated;
grant execute on function public.admin_craft_stats() to authenticated;

-- ---------- Seed: Flash Pony -> Flash Stallion (original, inspired) ----------
-- Artwork is bundled in the app (asset://flash_gifts/...) until Naruto
-- uploads animated artwork from the Admin app; the catalog URLs can then
-- be swapped from Admin without an app update.
insert into public.gifts_catalog(
  slug, name, description, stars_price, supply_total, rarity,
  media_url, animation_url, animation_type, preview_url,
  convert_stars, upgrade_stars, is_active, is_craft_only,
  craft_chance_permille)
values
  ('flash_pony', 'Flash Pony',
   'A cheerful little pony. Upgrade it to a collectible, then craft up to four copies into a Flash Stallion.',
   250, 10000, 'rare',
   'asset://flash_gifts/flash_pony.png',
   'asset://flash_gifts/flash_pony.png', 'png',
   'asset://flash_gifts/flash_pony.png',
   200, 125, true, false, 250),
  ('flash_stallion', 'Flash Stallion',
   'A crafted collectible stallion. It cannot be bought: craft it from upgraded Flash Pony gifts.',
   1500, 1000, 'legendary',
   'asset://flash_gifts/flash_stallion.png',
   'asset://flash_gifts/flash_stallion.png', 'png',
   'asset://flash_gifts/flash_stallion.png',
   null, null, false, true, 0)
on conflict (slug) do update set
  name = excluded.name, description = excluded.description,
  stars_price = excluded.stars_price, rarity = excluded.rarity,
  media_url = excluded.media_url, animation_url = excluded.animation_url,
  animation_type = excluded.animation_type,
  preview_url = excluded.preview_url,
  convert_stars = excluded.convert_stars,
  upgrade_stars = excluded.upgrade_stars,
  is_craft_only = excluded.is_craft_only,
  craft_chance_permille = excluded.craft_chance_permille,
  updated_at = now();

do $$
declare
  v_source uuid; v_result uuid; v_recipe uuid;
begin
  select id into v_source from public.gifts_catalog where slug = 'flash_pony';
  select id into v_result from public.gifts_catalog
   where slug = 'flash_stallion';
  if not exists (select 1 from public.gift_craft_recipes
                  where source_gift_id = v_source and is_active) then
    insert into public.gift_craft_recipes(
      source_gift_id, result_gift_id, chance_permille_per_input,
      min_inputs, max_inputs, cooldown_seconds, is_active)
    values (v_source, v_result, 250, 1, 4, 0, true)
    returning id into v_recipe;
    insert into public.gift_craft_models(
      recipe_id, name, rarity, weight_permille, backdrop, pattern_name)
    values
      (v_recipe, 'Desert Wind', 'uncommon', 400,
       '{"name":"Desert Wind","center_color":-2967,"edge_color":-1234567,"pattern_color":-16777216,"text_color":-1}'::jsonb,
       'Flash Stallion'),
      (v_recipe, 'Midnight Stallion', 'rare', 300,
       '{"name":"Midnight","center_color":-14540253,"edge_color":-16777088,"pattern_color":-16777216,"text_color":-1}'::jsonb,
       'Flash Stallion'),
      (v_recipe, 'Golden Mane', 'epic', 200,
       '{"name":"Golden Mane","center_color":-10496,"edge_color":-29696,"pattern_color":-16777216,"text_color":-1}'::jsonb,
       'Flash Stallion'),
      (v_recipe, 'Aurora Stallion', 'legendary', 100,
       '{"name":"Aurora","center_color":-16711936,"edge_color":-16776961,"pattern_color":-16777216,"text_color":-1}'::jsonb,
       'Flash Stallion');
  end if;
  -- Existing upgraded pony copies (none expected yet) become craftable.
  update public.gift_ownership o
     set craft_chance_permille = 250,
         can_craft_at = coalesce(o.upgraded_at, o.created_at)
   where o.gift_id = v_source and o.status = 'owned'
     and o.serial_number is not null and not o.is_crafted;
end $$;
