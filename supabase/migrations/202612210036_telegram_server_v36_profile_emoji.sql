-- v36: profile/name style + emoji status picker (profile-emoji).
-- Telegram Supabase ONLY (iupoiaczrjmuuiqawziy). Additive; no data
-- deletion. Apply after v28-v35 (v35 business-settings already live
-- 2026-12-21, which added profiles.business + collectible_style;
-- the if-not-exists below keeps this idempotent) and BEFORE shipping the
-- profile-emoji build: FlashBridge.PROFILE_SELECT already names
-- business + collectible_style (final stage), emoji_status_until + pack flags are new in this stage and do
-- not exist live yet (verified 2026-12-21).
--
-- Why:
--  * collectible_style jsonb: snapshot of an applied owned
--    collectible ({name|profile|emoji_status: {...}}) written by
--    FlashThemes.mergeCollectibleStyle and read by
--    FlashBridge.peerColor/emojiStatusOf, so Apply Style survives
--    reopen and renders on a second account that cannot read the
--    owner's gift_ownership row.
--  * emoji_status_until: long-tap status timer expiry (epoch s).
--  * sticker_packs.text_color / channel_emoji_status / is_premium
--    and sticker_items.text_color / is_free: the original pickers
--    filter on these (Add Icons = text-colour sets only, channel
--    status = channel sets only, premium packs locked for
--    non-Premium). Without them the seeded pack was filtered out
--    and the emoji-status grid was blank under a lone blue star.
--  * Seed: flash_emoji becomes text-colour + channel-status; a
--    premium twin pack (same own gift animations, is_free=false)
--    gives the original premium catalog/lock something real.

alter table public.profiles
  add column if not exists business jsonb,
  add column if not exists collectible_style jsonb,
  add column if not exists emoji_status_until bigint;

alter table public.chats
  add column if not exists collectible_style jsonb,
  add column if not exists emoji_status_until bigint;

-- profiles uses column-level privileges (v21/v25/v28/v34 pattern).
grant select (business, collectible_style, emoji_status_until)
  on public.profiles to authenticated;
grant update (business, collectible_style, emoji_status_until)
  on public.profiles to authenticated;

alter table public.sticker_packs
  add column if not exists text_color boolean not null default false,
  add column if not exists channel_emoji_status boolean not null default false,
  add column if not exists is_premium boolean not null default false;

alter table public.sticker_items
  add column if not exists text_color boolean not null default false,
  add column if not exists is_free boolean not null default true;

-- Our free official pack: usable for reply/profile icons and for
-- user + channel emoji status.
update public.sticker_packs
   set text_color = true,
       channel_emoji_status = true,
       is_premium = false,
       updated_at = now()
 where slug = 'flash_emoji';

update public.sticker_items i
   set is_free = true
  from public.sticker_packs p
 where i.pack_id = p.id and p.slug = 'flash_emoji';

-- Premium twin pack (own animations only, no Telegram assets).
insert into public.sticker_packs
  (slug, title, kind, short_name, is_active, is_official, description,
   published_at, text_color, channel_emoji_status, is_premium)
values
  ('flash_emoji_premium', 'Flash Emoji Premium', 'custom_emoji',
   'FlashEmojiPremium', true, true, 'Flash premium animated emoji',
   now(), true, true, true)
on conflict (slug) do update
  set title = excluded.title,
      kind = excluded.kind,
      short_name = excluded.short_name,
      is_active = true,
      is_official = true,
      text_color = true,
      channel_emoji_status = true,
      is_premium = true,
      updated_at = now();

insert into public.sticker_items
  (pack_id, document_id, emoji, bucket, path, mime_type, width, height,
   size_bytes, is_custom_emoji, is_animated, sort_order, text_color,
   is_free)
select
  premium.id,
  'flash-emoji-premium-' || split_part(free.document_id, '-', 3),
  free.emoji, free.bucket, free.path, free.mime_type, free.width,
  free.height, free.size_bytes, true, free.is_animated,
  free.sort_order, false, false
from public.sticker_packs premium
join public.sticker_packs free_pack on free_pack.slug = 'flash_emoji'
join public.sticker_items free on free.pack_id = free_pack.id
where premium.slug = 'flash_emoji_premium'
on conflict (pack_id, document_id) do update
  set emoji = excluded.emoji,
      bucket = excluded.bucket,
      path = excluded.path,
      mime_type = excluded.mime_type,
      size_bytes = excluded.size_bytes,
      is_custom_emoji = true,
      is_animated = excluded.is_animated,
      sort_order = excluded.sort_order,
      is_free = false;

-- Verify after applying (expect: collectible_style on profiles+chats,
-- 2 packs, 12 free + 12 premium items while catalog is exact-12):
--   select table_name, column_name from information_schema.columns
--    where table_schema = 'public'
--      and column_name in ('collectible_style','emoji_status_until',
--                          'business','text_color','is_free');
--   select p.slug, p.text_color, p.is_premium, count(i.id) items,
--          bool_and(i.is_free) all_free
--     from public.sticker_packs p
--     left join public.sticker_items i on i.pack_id = p.id
--    group by p.slug, p.text_color, p.is_premium order by p.slug;
