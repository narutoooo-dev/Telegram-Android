-- v34: QR share theme (renumbered from staged v33 in final integration; SQL unchanged). + QR emoji presets.
-- Telegram Supabase ONLY (iupoiaczrjmuuiqawziy). Additive; no data
-- deletion. Apply after v28-v33 and BEFORE shipping the qr build for full effect: the
-- client degrades to a user_settings mirror pre-v34, but other
-- users/devices only see a QR theme once these columns exist, and
-- the emoji tab only loads once the pack below is seeded.
--
-- Why: messages.getShareThemeBackdrops/setShareTheme/getShareTheme
-- had no server storage and full user/chat never carried
-- share_theme, so the original QrShare decoration sheet could not
-- save colours/emoji/gift. And sticker_packs/sticker_items were
-- empty (0 rows live 2026-12-21): the emoji tab's presets are
-- Telegram-server document ids that do not exist on our server, so
-- it showed blank placeholders. The seeded pack reuses our own 12
-- gift animations (already in public storage, English catalog) as
-- the free custom-emoji presets; it also feeds the emoji-status /
-- reply-icon / avatar-icon lists wired by the themes stage.

alter table public.profiles
  add column if not exists share_theme jsonb;

alter table public.chats
  add column if not exists share_theme jsonb;

-- profiles uses column-level privileges (v21/v25/v28 pattern).
grant select (share_theme) on public.profiles to authenticated;
grant update (share_theme) on public.profiles to authenticated;

-- chats: existing RLS policies govern row access (owner/admin
-- update); column grants are table-wide there, nothing extra needed.

-- Our RestrictedEmoji set: the short_name the original QrEmojiPanel
-- asks for, filled with our documents instead of Telegram's.
insert into public.sticker_packs
  (slug, title, kind, short_name, is_active, is_official, description,
   published_at)
values
  ('flash_emoji', 'Flash Emoji', 'custom_emoji', 'RestrictedEmoji',
   true, true, 'Flash animated emoji', now())
on conflict (slug) do update
  set title = excluded.title,
      kind = excluded.kind,
      short_name = excluded.short_name,
      is_active = true,
      is_official = true,
      updated_at = now();

insert into public.sticker_items
  (pack_id, document_id, emoji, bucket, path, mime_type, width, height,
   size_bytes, is_custom_emoji, is_animated, sort_order)
select
  p.id,
  'flash-emoji-' || g.slug,
  case g.slug
    when 'lightning_heart' then '❤️'
    when 'red_rose' then '🌹'
    when 'celebration_cake' then '🎂'
    when 'golden_star' then '⭐'
    when 'flash_rocket' then '🚀'
    when 'royal_crown' then '👑'
    when 'blue_diamond' then '💎'
    when 'legendary_lightning' then '⚡'
    when 'moon_and_stars' then '🌙'
    when 'fire_dragon' then '🐉'
    when 'flash_galaxy' then '🌌'
    when 'emperor_crown' then '🏆'
    else '⚡'
  end,
  split_part(rest, '/', 1),
  substr(rest, length(split_part(rest, '/', 1)) + 2),
  'application/x-tgsticker',
  512, 512,
  coalesce(g.animation_size, 0),
  true, true,
  (row_number() over (order by g.stars_price, g.slug))::int
from public.sticker_packs p
join (
  select slug, stars_price, animation_size,
         regexp_replace(animation_url,
                        '^.*/storage/v1/object/public/', '') as rest
  from public.gifts_catalog
  where is_active
    and animation_url like '%/storage/v1/object/public/%'
) g on true
where p.slug = 'flash_emoji'
on conflict (pack_id, document_id) do update
  set emoji = excluded.emoji,
      bucket = excluded.bucket,
      path = excluded.path,
      mime_type = excluded.mime_type,
      size_bytes = excluded.size_bytes,
      is_custom_emoji = true,
      is_animated = true,
      sort_order = excluded.sort_order;

-- Verify after applying (expect: 2 share_theme columns, 1 pack,
-- 12 items while the catalog is the exact-12 English set):
--   select table_name from information_schema.columns
--    where table_schema = 'public' and column_name = 'share_theme';
--   select count(*) from public.sticker_items i
--     join public.sticker_packs p on p.id = i.pack_id
--    where p.slug = 'flash_emoji' and i.is_custom_emoji;
