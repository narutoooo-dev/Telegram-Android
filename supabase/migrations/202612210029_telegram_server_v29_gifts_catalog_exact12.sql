-- v29: gift catalog (renumbered from staged v28 in merge; SQL unchanged). is exactly the 12 Flash gifts.
-- Live check 2026-12-21 (Supabase iupoiaczrjmuuiqawziy): 13 active rows;
-- the 12 seeded gifts (v27) plus a pre-existing 'naruto' row (120 Stars,
-- supply 1008, minted 4, no animation). That extra row showed in the
-- original gift store as a 13th blank gift. Stop its sale only:
-- ownership rows / minted count are untouched, and Admin can re-publish
-- it later if Naruto wants it back.
update public.gifts_catalog
   set is_active = false, updated_at = now()
 where slug = 'naruto' and is_active;

-- Re-assert the exact 12 English names/prices/active state.
-- supply_minted is deliberately not touched.
update public.gifts_catalog g
   set name = v.name, stars_price = v.price,
       is_active = true, updated_at = now()
  from (values
    ('lightning_heart',    'Lightning Heart',     15),
    ('red_rose',           'Red Rose',            25),
    ('celebration_cake',   'Celebration Cake',    50),
    ('golden_star',        'Golden Star',         75),
    ('flash_rocket',       'Flash Rocket',       100),
    ('royal_crown',        'Royal Crown',        150),
    ('blue_diamond',       'Blue Diamond',       250),
    ('legendary_lightning','Legendary Lightning',500),
    ('moon_and_stars',     'Moon and Stars',     750),
    ('fire_dragon',        'Fire Dragon',       1000),
    ('flash_galaxy',       'Flash Galaxy',      2500),
    ('emperor_crown',      'Emperor Crown',     5000)
  ) as v(slug, name, price)
 where g.slug = v.slug;

-- Verify after applying (expect exactly these 12, in price order):
--   select slug, name, stars_price from public.gifts_catalog
--    where is_active order by stars_price;
