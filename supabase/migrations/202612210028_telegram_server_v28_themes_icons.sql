-- v28: themes / colors / icons persistence.
-- Telegram Supabase ONLY (iupoiaczrjmuuiqawziy). Additive; no data
-- deletion. Apply BEFORE shipping the FlashThemes build: the staged
-- PROFILE_SELECT / PROFILE_SAFE_SELECT name the new profiles columns,
-- so profile reads fail until they exist. (Theme/color writes alone
-- would degrade to user_settings, and the other side / other devices
-- only see reply/profile icons, chat themes and chat wallpapers once
-- these columns exist.)

alter table public.profiles
  add column if not exists background_emoji_id text,
  add column if not exists profile_background_emoji_id text;

alter table public.chats
  add column if not exists background_emoji_id text,
  add column if not exists profile_background_emoji_id text,
  add column if not exists chat_theme_emoticon text,
  add column if not exists wallpaper jsonb;

-- profiles uses column-level privileges (v21/v25): grant the new
-- public columns the same way color_index etc. were granted.
grant select (background_emoji_id, profile_background_emoji_id)
  on public.profiles to authenticated;
grant update (background_emoji_id, profile_background_emoji_id,
              color_index, profile_color_index, emoji_status_document_id)
  on public.profiles to authenticated;

-- chats: existing RLS policies govern row access; column grants are
-- table-wide there, nothing extra needed. Verify after applying:
--   select column_name from information_schema.columns
--    where table_schema='public' and table_name in ('profiles','chats')
--      and column_name like '%background_emoji%'
--       or column_name in ('chat_theme_emoticon','wallpaper');
