-- 202612260012: three original animated gifts (Naruto 2026-12-26,
-- spirit of his reference, redrawn originally from primitives — no
-- copied Telegram artwork):
--   golden_nail_bracelet    1500 Stars, supply 300, legendary
--   emerald_christmas_sack   500 Stars, supply 2000, epic
--   red_balloon_dog_float    750 Stars, supply 1000, epic
-- Serial #1 of each granted to @naruto (displayed, not pinned),
-- NONE on sale (is_active = false) until Naruto decides in Admin.
-- Artwork uploaded first to public content bucket gifts/<slug>.tgs
-- (application/x-tgsticker) + gifts/<slug>.png, HTTP 200 verified.
-- Idempotent: rerun never duplicates serial #1 or resets minted,
-- and never reactivates a gift Naruto has not put on sale.
-- Project: Telegram only (iupoiaczrjmuuiqawziy).

begin;

insert into public.gifts_catalog(
    slug, name, description, stars_price, supply_total, supply_minted,
    rarity, media_url, animation_url, animation_type, preview_url,
    animation_size, preview_size, convert_stars, upgrade_stars, is_active)
values
  ('golden_nail_bracelet', 'Golden Nail Bracelet',
   'An elegant golden nail bangle crowned with a sparkling diamond.',
   1500, 300, 0, 'legendary',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/golden_nail_bracelet.png',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/golden_nail_bracelet.tgs',
   'tgs',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/golden_nail_bracelet.png',
   1483, 10842, 1200, 750, false),
  ('emerald_christmas_sack', 'Emerald Christmas Sack',
   'A cosy green Christmas sack wrapped in colourful twinkling lights.',
   500, 2000, 0, 'epic',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/emerald_christmas_sack.png',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/emerald_christmas_sack.tgs',
   'tgs',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/emerald_christmas_sack.png',
   2159, 11799, 400, 250, false),
  ('red_balloon_dog_float', 'Red Balloon Dog Float',
   'A cheerful red balloon dog bobbing on a summer float.',
   750, 1000, 0, 'epic',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/red_balloon_dog_float.png',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/red_balloon_dog_float.tgs',
   'tgs',
   'https://iupoiaczrjmuuiqawziy.supabase.co/storage/v1/object/public/content/gifts/red_balloon_dog_float.png',
   1678, 9427, 600, 375, false)
on conflict (slug) do nothing;

-- Serial #1 of each to @naruto (collectible from birth: serial +
-- upgraded_at set, displayed on profile, not pinned).
do $$
declare
  v_naruto uuid;
  v_gift record;
  v_ownership uuid;
begin
  select id into v_naruto from public.profiles
   where username = 'naruto' and role = 'owner';
  if v_naruto is null then
    raise exception 'naruto_owner_not_found';
  end if;
  for v_gift in
    select id, slug from public.gifts_catalog
     where slug in ('golden_nail_bracelet', 'emerald_christmas_sack',
                    'red_balloon_dog_float')
     order by slug
  loop
    if exists (select 1 from public.gift_ownership
                where gift_id = v_gift.id and serial_number = 1) then
      continue;
    end if;
    insert into public.gift_ownership(gift_id, owner_id, serial_number,
        status, acquired_via, is_displayed, upgraded_at)
    values (v_gift.id, v_naruto, 1, 'owned', 'admin_grant', true, now())
    returning id into v_ownership;
    update public.gifts_catalog
       set supply_minted = (select count(*) from public.gift_ownership
                             where gift_id = v_gift.id)
     where id = v_gift.id;
    insert into public.admin_audit_log(actor_id, action, target_type,
        target_id, details)
    values (v_naruto, 'grant_gift_collectible', 'gift',
      v_gift.id::text,
      jsonb_build_object('slug', v_gift.slug, 'ownership', v_ownership,
                         'serial_number', 1,
                         'migration', '202612260012_three_gifts'));
  end loop;
end $$;

commit;
